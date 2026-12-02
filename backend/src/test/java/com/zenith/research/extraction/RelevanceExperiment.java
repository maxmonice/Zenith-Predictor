package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zenith.research.extraction.BenchmarkGold.Case;
import com.zenith.research.extraction.BenchmarkGold.Dataset;
import com.zenith.research.extraction.DocumentRelevance.Link;
import com.zenith.research.extraction.DocumentRelevance.Result;
import com.zenith.research.extraction.DocumentRelevance.Tier;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.zenith.research.extraction.ExtractionBenchmark.JSON;
import static com.zenith.research.extraction.ExtractionBenchmark.LINE;

/**
 * M3.3b S3 experiment: evaluates {@link DocumentRelevance} on the approved gold documents and replays it over the stored
 * v3 runs as re-validated with S1 (local-eval/replays/validator-3). Read-only: the database is read over the harness's
 * read-only connection, run and gold files are only read, no model is called. Output goes to {@code --out}
 * (default local-eval/s3-relevance): assessments.json, sensitivity.json, affected-items.jsonl, replay-summary.json.
 *
 * <pre>./gradlew benchmark --args="relevance [--out dir] [--replays dir] [--gold file]"</pre>
 */
final class RelevanceExperiment {

    private RelevanceExperiment() {}

    static int main(Map<String, String> a) throws Exception {
        Path out = Files.createDirectories(Path.of(a.getOrDefault("out", "local-eval/s3-relevance")));
        Path replays = Path.of(a.getOrDefault("replays", "local-eval/replays/validator-3"));
        Path goldFile = Path.of(a.getOrDefault("gold", "local-eval/gold/gold-v1.json"));
        Dataset gold;
        Map<String, List<Link>> goldLinks = new HashMap<>();
        try (Connection db = ExtractionBenchmark.connect()) { // read-only
            gold = BenchmarkGold.gold(goldFile, db);
            for (Case c : gold.cases()) goldLinks.put(c.id(), links(db, Long.parseLong(c.id())));
        }
        Dataset synthetic = BenchmarkGold.synthetic();

        // ---- 1. the gold documents
        ArrayNode assessments = JSON.createArrayNode();
        Map<String, Result> byGoldDoc = new HashMap<>();
        for (Case c : gold.cases()) {
            Result r = DocumentRelevance.assess(c.input().title(), c.input().text(), goldLinks.get(c.id()), false);
            byGoldDoc.put(c.id(), r);
            ObjectNode o = assessments.addObject();
            o.put("doc", c.id()).put("goldRelevance", c.relevance()).put("exhaustive", c.exhaustive()).put("source", c.input().source())
                .put("sourceType", c.input().sourceType()).put("title", c.input().title()).put("textChars", c.input().text() == null ? 0 : c.input().text().length());
            ArrayNode ls = o.putArray("links");
            goldLinks.get(c.id()).forEach(l -> ls.addObject().put("symbol", l.symbol()).put("status", l.status()).put("method", l.method()).put("inTitle", l.inTitle()));
            o.put("tier", r.tier().name()).put("strongOccurrences", r.strongOccurrences());
            o.set("reasons", JSON.valueToTree(r.reasons()));
            o.set("strongTerms", JSON.valueToTree(r.strongTerms()));
            o.set("weakTerms", JSON.valueToTree(new TreeSet<>(r.weakTerms())));
            o.put("sufficientContent", Extractability.sufficientContent(c.input().text()));
            // Variants: what each ingredient alone would decide (to answer "can concepts replace coin links?").
            boolean anyLinked = goldLinks.get(c.id()).stream().anyMatch(Link::linked);
            o.put("tierLinkOnly", anyLinked ? "CRYPTO" : "NONE");
            o.put("tierLexiconOnly", DocumentRelevance.assess(c.input().title(), c.input().text(), List.of(), false).tier().name());
            for (int k : new int[]{1, 3}) o.put("tierThreshold" + k, withThreshold(r, k, false).name());
        }
        JSON.writeValue(out.resolve("assessments.json").toFile(), assessments);

        // What-if (NOT adopted, not tuned): any compound ending in "coin(s)" (memecoin, altcoin, dogecoin ...) counted as a strong term.
        Pattern coinCompounds = Pattern.compile("(?<![\\p{L}\\p{N}])\\p{L}{2,}coins?(?![\\p{L}\\p{N}])", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        Pattern strongPlus = Pattern.compile("(?:" + DocumentRelevance.STRONG.pattern() + ")|(?:" + coinCompounds.pattern() + ")", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        ArrayNode synAssess = JSON.createArrayNode();
        ArrayNode whatIf = JSON.createArrayNode();
        for (Case c : synthetic.cases()) {
            List<Link> ls = syntheticLinks(c);
            Result r = DocumentRelevance.assess(c.input().title(), c.input().text(), ls, false);
            ObjectNode o = synAssess.addObject();
            o.put("doc", c.id()).put("title", c.input().title()).put("tier", r.tier().name()).put("textChars", c.input().text().length());
            o.set("reasons", JSON.valueToTree(r.reasons()));
            o.set("links", JSON.valueToTree(ls.stream().map(l -> l.symbol() + ":" + l.status()).toList()));
            o.set("strongTerms", JSON.valueToTree(r.strongTerms()));
            o.set("weakTerms", JSON.valueToTree(new TreeSet<>(r.weakTerms())));
        }
        for (var docs : List.of(gold.cases(), synthetic.cases())) {
            for (Case c : docs) {
                boolean g = docs == gold.cases();
                List<Link> ls = g ? goldLinks.get(c.id()) : syntheticLinks(c);
                Tier base = DocumentRelevance.assess(c.input().title(), c.input().text(), ls, false).tier();
                Result alt = DocumentRelevance.assess(c.input().title(), c.input().text(), ls, false, strongPlus, DocumentRelevance.WEAK);
                if (alt.tier() != base) whatIf.addObject().put("doc", c.id()).put("dataset", g ? "gold" : "synthetic").put("goldRelevance", c.relevance()).put("from", base.name()).put("to", alt.tier().name())
                    .put("terms", String.join(",", alt.strongTerms()));
            }
        }
        JSON.writeValue(out.resolve("synthetic-assessments.json").toFile(), synAssess);
        JSON.writeValue(out.resolve("whatif-coin-compounds.json").toFile(), whatIf);

        // ---- 1c. every document in the database (read-only; unlabelled, an out-of-sample look at how the tiers fall)
        ArrayNode all = JSON.createArrayNode();
        Set<String> goldIds = new HashSet<>();
        gold.cases().forEach(c -> goldIds.add(c.id()));
        try (Connection db = ExtractionBenchmark.connect();
             PreparedStatement p = db.prepareStatement("select d.id, s.type, s.name, d.title, d.text from research_document d join source s on s.id = d.source_id order by d.id");
             ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                long id = rs.getLong(1);
                List<Link> ls = links(db, id);
                Result r = DocumentRelevance.assess(rs.getString(4), rs.getString(5), ls, false);
                ObjectNode o = all.addObject();
                o.put("doc", id).put("inGold", goldIds.contains(String.valueOf(id))).put("sourceType", rs.getString(2)).put("source", rs.getString(3))
                    .put("title", rs.getString(4)).put("textChars", rs.getString(5) == null ? 0 : rs.getString(5).length()).put("tier", r.tier().name());
                o.put("hasLinkedCoin", ls.stream().anyMatch(Link::linked)).put("candidateRows", ls.size());
                o.set("reasons", JSON.valueToTree(r.reasons()));
                o.set("strongTerms", JSON.valueToTree(new TreeSet<>(r.strongTerms())));
                o.set("weakTerms", JSON.valueToTree(new TreeSet<>(r.weakTerms())));
            }
        }
        JSON.writeValue(out.resolve("all-documents.json").toFile(), all);

        // ---- 2. leave-one-term-out sensitivity (reported, never used to choose terms)
        ArrayNode sens = JSON.createArrayNode();
        for (Case c : gold.cases()) {
            Result base = byGoldDoc.get(c.id());
            Set<String> terms = new TreeSet<>(base.strongTerms());
            terms.addAll(base.weakTerms());
            for (String term : terms) {
                String t2 = c.input().title() == null ? "" : c.input().title().replaceAll("(?i)(?<![\\p{L}\\p{N}])" + Pattern.quote(term) + "(?![\\p{L}\\p{N}])", " ");
                String x2 = c.input().text() == null ? "" : c.input().text().replaceAll("(?i)(?<![\\p{L}\\p{N}])" + Pattern.quote(term) + "(?![\\p{L}\\p{N}])", " ");
                Tier t = DocumentRelevance.assess(t2, x2, goldLinks.get(c.id()), false).tier();
                if (t != base.tier()) sens.addObject().put("doc", c.id()).put("goldRelevance", c.relevance()).put("term", term).put("from", base.tier().name()).put("to", t.name());
            }
        }
        JSON.writeValue(out.resolve("sensitivity.json").toFile(), sens);

        // ---- 3. replay over the stored v3 outputs (S1 validator)
        Map<String, Case> goldById = new HashMap<>(), synById = new HashMap<>();
        gold.cases().forEach(c -> goldById.put(c.id(), c));
        synthetic.cases().forEach(c -> synById.put(c.id(), c));
        ArrayNode summaries = JSON.createArrayNode();
        try (var w = Files.newBufferedWriter(out.resolve("affected-items.jsonl"), StandardCharsets.UTF_8);
             Stream<Path> runs = Files.list(replays)) {
            for (Path run : runs.filter(Files::isDirectory).sorted().toList()) {
                JsonNode manifest = JSON.readTree(run.resolve("manifest.json").toFile());
                boolean syn = manifest.at("/dataset/name").asText().equals("synthetic");
                Map<String, Case> cases = syn ? synById : goldById;
                ObjectNode s = summaries.addObject();
                s.put("run", run.getFileName().toString()).put("model", manifest.at("/model/name").asText())
                    .put("dataset", manifest.at("/dataset/name").asText()).put("prompt", manifest.get("promptVersion").asText())
                    .put("promptSha256", manifest.get("promptSha256").asText().substring(0, 6));
                Map<String, Long> n = new TreeMap<>();
                Set<String> docsRejecting = new TreeSet<>(), docsFlagged = new TreeSet<>(), docsTier = new TreeSet<>();
                for (String l : Files.readAllLines(run.resolve("results.jsonl"), StandardCharsets.UTF_8)) {
                    if (l.isBlank()) continue;
                    JsonNode line = LINE.readTree(l);
                    Case c = cases.get(line.get("id").asText());
                    JsonNode acc = line.get("accepted");
                    boolean confirmed = false;
                    for (JsonNode d : acc.get("decisions")) confirmed |= d.get("decision").asText().equals("CONFIRM");
                    List<Link> ls = syn ? syntheticLinks(c) : goldLinks.get(c.id());
                    Result r = DocumentRelevance.assess(c.input().title(), c.input().text(), ls, confirmed);
                    int items = acc.get("claims").size() + acc.get("sentiment").size();
                    n.merge("lines", 1L, Long::sum);
                    n.merge("lines." + r.tier(), 1L, Long::sum);
                    if (r.tier() == Tier.NONE && items > 0) { docsRejecting.add(c.id() + "#" + line.get("repeat").asInt()); }
                    if (r.tier() == Tier.BORDERLINE && items > 0) docsFlagged.add(c.id() + "#" + line.get("repeat").asInt());
                    if (r.tier() == Tier.NONE) docsTier.add(c.id());
                    String action = r.tier() == Tier.NONE ? "REJECT_UNDER_S3" : r.tier() == Tier.BORDERLINE ? "KEEP_FLAGGED_BORDERLINE" : null;
                    if (action == null || items == 0) continue;
                    Map<Long, String> symbols = new HashMap<>();
                    c.candidates().forEach(k -> symbols.put(k.coinId(), k.symbol()));
                    int i = 0;
                    for (JsonNode cl : acc.get("claims")) write(w, run, manifest, c, line, r, action, "claim", i++, cl.get("text").asText(), cl.path("type").asText(),
                        cl.path("category").asText(), cl.get("evidence"), cl.path("strength").asText(), n);
                    i = 0;
                    for (JsonNode st : acc.get("sentiment")) write(w, run, manifest, c, line, r, action, "sentiment", i++, "coin " + symbols.get(st.get("coinId").asLong()),
                        st.path("tone").asText() + "/" + st.path("market").asText() + "/" + st.path("implication").asText(), "", st.get("toneEvidence"), st.path("toneStrength").asText(), n);
                }
                s.set("counts", JSON.valueToTree(n));
                s.set("documentRepeatsWithItemsRemovedUnderS3", JSON.valueToTree(docsRejecting));
                s.set("documentRepeatsWithItemsKeptFlagged", JSON.valueToTree(docsFlagged));
            }
        }
        JSON.writeValue(out.resolve("replay-summary.json").toFile(), summaries);
        System.out.println("Relevance experiment written to " + out.toAbsolutePath() + " (" + gold.cases().size() + " gold documents, " + summaries.size() + " runs)");
        return 0;
    }

    private static void write(java.io.Writer w, Path run, JsonNode manifest, Case c, JsonNode line, Result r, String action, String kind, int index,
                              String text, String type, String category, JsonNode ev, String strength, Map<String, Long> n) throws IOException {
        ObjectNode o = LINE.createObjectNode();
        o.put("run", run.getFileName().toString()).put("model", manifest.at("/model/name").asText()).put("prompt", manifest.get("promptVersion").asText())
            .put("doc", c.id()).put("repeat", line.get("repeat").asInt()).put("goldRelevance", c.relevance()).put("tier", r.tier().name())
            .put("tierReasons", String.join("; ", r.reasons())).put("action", action).put("kind", kind).put("index", index).put("text", text)
            .put("type", type).put("category", category).put("strength", strength);
        if (ev != null && !ev.isNull()) o.put("evidenceField", ev.path("field").asText()).put("evidenceStart", ev.path("start").asInt()).put("evidenceEnd", ev.path("end").asInt());
        // The item's fate: on a gold NONE document every accepted item is a false positive; on any other it is legitimate output.
        String verdict = action.equals("REJECT_UNDER_S3")
            ? (c.relevance().equals("NONE") ? "removes a false positive" : "LOSES output of a " + c.relevance() + " document")
            : "kept, labelled borderline";
        o.put("verdict", verdict);
        n.merge(action + "." + kind + ".goldRelevance=" + c.relevance(), 1L, Long::sum);
        w.write(LINE.writeValueAsString(o));
        w.write("\n");
    }

    /** Tier under another repetition threshold k (from the stored reasons; for the sensitivity table only). */
    private static Tier withThreshold(Result r, int k, boolean confirmed) {
        boolean decisive = r.reasons().contains("official feed link") || r.reasons().contains("strong term in title") || r.reasons().contains("linked coin in title");
        if (decisive || r.strongOccurrences() >= k) return Tier.CRYPTO;
        if (r.strongOccurrences() >= 1 || !r.weakTerms().isEmpty() || confirmed) return Tier.BORDERLINE;
        return Tier.NONE;
    }

    /** Synthetic documents carry no link method: linked candidates are treated as text matches (in the title when the symbol or name is). */
    private static List<Link> syntheticLinks(Case c) {
        List<Link> out = new ArrayList<>();
        for (var k : c.candidates()) {
            String t = c.input().title().toLowerCase(Locale.ROOT);
            boolean inTitle = t.contains(k.symbol().toLowerCase(Locale.ROOT)) || (k.name() != null && t.contains(k.name().toLowerCase(Locale.ROOT)));
            out.add(new Link(k.symbol(), k.linked() ? "LINKED" : "AMBIGUOUS", "NAME", inTitle));
        }
        return out;
    }

    static List<Link> links(Connection db, long id) throws Exception {
        List<Link> out = new ArrayList<>();
        try (PreparedStatement p = db.prepareStatement("""
            select k.symbol, c.status, c.method, c.in_title from document_coin c join coin k on k.id = c.coin_id
            where c.document_id = ? order by k.symbol""")) {
            p.setLong(1, id);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) out.add(new Link(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBoolean(4)));
            }
        }
        return out;
    }
}
