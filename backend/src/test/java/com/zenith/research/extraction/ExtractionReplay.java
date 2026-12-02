package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zenith.llm.LlmClient;
import com.zenith.llm.LlmUnavailableException;
import com.zenith.research.extraction.BenchmarkGold.Case;
import com.zenith.research.extraction.BenchmarkGold.Dataset;
import com.zenith.research.extraction.ExtractionValidator.Evidence;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.zenith.research.extraction.ExtractionBenchmark.JSON;
import static com.zenith.research.extraction.ExtractionBenchmark.LINE;

/**
 * M3.3b step 0: offline re-validation of a stored benchmark run. The raw answers recorded in the run's results.jsonl are
 * fed back, call by call, through the unchanged extraction path ({@link ExtractionService#attempt}: chunking, validator,
 * merge) and scored by the unchanged harness ({@link ExtractionBenchmark#run}). The only model is {@link Stored}, which
 * replays stored calls in order: no model, no network. Gold text and candidates come from the database over the harness's
 * read-only connection. The source run folder and the gold file are only read.
 *
 * <p>Output goes to {@code <out>/<source run id>/} (never inside the runs folder): the usual run files (manifest with a
 * {@code replay} block, results.jsonl, summary.json, summary.md), plus items.jsonl (each raw item's stored and replayed
 * decision), reproduction.json and reproduction.md. A run is reproduced when every document's calls, chunk outcomes,
 * rejections, accepted items, usability and error equal the stored ones, no item's decision changes, and the source
 * files are byte-identical afterwards. Everything written is deterministic for the same inputs.
 */
final class ExtractionReplay {

    static final String VERSION = "1";
    /** Per-document fields that must be identical for a run to count as reproduced. */
    static final List<String> GATE = List.of("usable", "error", "chunks", "chunkResults", "rejected", "accepted");
    static final Pattern CHUNK = Pattern.compile("^chunk (\\d+): ");

    record Outcome(Path dir, boolean reproduced, int documents, int discrepancies, int items, int changedItems, String summary) {}

    private ExtractionReplay() {}

    /** {@code revalidate <run>... [--out dir] [--gold file]}; returns the exit code (0 reproduced, 3 not). */
    static int main(Map<String, String> a, String gitCommit) throws IOException {
        List<Path> runs = new ArrayList<>();
        for (int i = 1; a.containsKey("_" + i); i++) runs.add(Path.of(a.get("_" + i)));
        if (runs.isEmpty()) throw new IllegalArgumentException("revalidate needs at least one run folder");
        Path out = Path.of(a.getOrDefault("out", "local-eval/replays/validator-" + ExtractionValidator.VERSION));
        Path goldFile = Path.of(a.getOrDefault("gold", "local-eval/gold/gold-v1.json"));
        Map<String, Dataset> cache = new HashMap<>();
        Function<String, Dataset> datasets = name -> cache.computeIfAbsent(name.startsWith("gold") ? "gold" : name, n -> load(n, goldFile));
        boolean all = true;
        for (Path run : runs) {
            Outcome o = replay(run, out, datasets, gitCommit);
            System.out.println(o.summary());
            all &= o.reproduced();
        }
        return all ? 0 : 3;
    }

    private static Dataset load(String name, Path goldFile) {
        try {
            if (name.equals("synthetic")) return BenchmarkGold.synthetic();
            if (!name.equals("gold")) throw new IllegalArgumentException("unknown dataset " + name);
            try (Connection db = ExtractionBenchmark.connect()) { // read-only connection
                return BenchmarkGold.gold(goldFile, db);
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("cannot load dataset " + name + ": " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------ replay

    static Outcome replay(Path runDir, Path outRoot, Function<String, Dataset> datasets, String gitCommit) throws IOException {
        Path source = runDir.toAbsolutePath().normalize();
        Path out = outRoot.toAbsolutePath().normalize();
        if (out.startsWith(source.getParent()) || source.startsWith(out)) {
            throw new IllegalArgumentException("output " + out + " must be outside the runs folder " + source.getParent());
        }
        Map<String, String> before = hashes(source);
        JsonNode manifest = JSON.readTree(source.resolve("manifest.json").toFile());
        List<JsonNode> stored = lines(source.resolve("results.jsonl"), false);
        if (stored.isEmpty()) throw new IllegalStateException(source + " has no results");

        String dsName = manifest.at("/dataset/name").asText();
        Dataset full = datasets.apply(dsName);
        if (!full.sha256().equals(manifest.at("/dataset/sha256").asText())) {
            throw new IllegalStateException("dataset " + dsName + " is " + full.sha256() + " now but the run used "
                + manifest.at("/dataset/sha256").asText() + "; a replay would not reproduce it");
        }
        Map<String, Case> byId = new HashMap<>();
        full.cases().forEach(c -> byId.put(c.id(), c));
        List<Case> order = new ArrayList<>();
        int repeats = 0;
        for (JsonNode n : stored) {
            repeats = Math.max(repeats, n.get("repeat").asInt());
            if (n.get("repeat").asInt() != 1) continue;
            Case c = byId.get(n.get("id").asText());
            if (c == null) throw new IllegalStateException("document " + n.get("id").asText() + " of the run is not in the dataset now "
                + "(missing, quarantined or changed since annotation: " + full.skipped() + ")");
            order.add(c);
        }
        List<String> skipped = new ArrayList<>();
        manifest.at("/dataset/skipped").forEach(x -> skipped.add(x.asText()));
        Dataset ds = new Dataset(dsName, full.version(), full.sha256(), order, skipped);

        JsonNode m = manifest.get("model");
        Stored llm = new Stored(new LlmClient.ModelInfo(m.get("name").asText(), m.get("digest").asText(), m.get("quantization").asText(),
            m.get("runtime").asText()), stored);
        Clock clock = Clock.fixed(Instant.parse(manifest.get("startedAt").asText()), ZoneOffset.UTC);
        Path dir = ExtractionBenchmark.run(ds, llm, repeats, clock, out, gitCommit, ExtractionPrompt.CURRENT, rm -> {
            // The prompt is never sent anywhere; record the one that produced the stored answers.
            rm.put("promptVersion", manifest.get("promptVersion").asText()).put("promptSha256", manifest.get("promptSha256").asText())
                .put("schemaVersion", manifest.get("schemaVersion").asText());
            ObjectNode r = rm.putObject("replay");
            r.put("replayVersion", VERSION).put("mode", "stored raw model output through the current validator; no model calls")
                .put("sourceRunId", manifest.get("runId").asText()).put("sourceDir", source.getFileName().toString())
                .put("sourceHarnessVersion", manifest.get("harnessVersion").asText())
                .put("sourceValidatorVersion", manifest.get("validatorVersion").asText())
                .put("sourceGitCommit", manifest.path("gitCommit").asText()).put("sourceStoppedBecause", manifest.path("stoppedBecause").asText(null));
            r.set("sourceFilesSha256", JSON.valueToTree(before));
        });
        return compare(source, manifest, stored, dir, byId, before, llm);
    }

    /** A model that answers from a stored run, call by call in file order. It calls nothing. */
    static final class Stored implements LlmClient {
        private final ModelInfo model;
        private final Iterator<JsonNode> calls;
        long lastWallMs;
        int served;

        Stored(ModelInfo model, List<JsonNode> lines) {
            this.model = model;
            List<JsonNode> all = new ArrayList<>();
            lines.forEach(l -> l.get("calls").forEach(all::add));
            this.calls = all.iterator();
        }

        @Override
        public ModelInfo model() {
            return model;
        }

        @Override
        public LlmResult complete(LlmRequest request) {
            if (!calls.hasNext()) throw new LlmUnavailableException("the stored run has no further answers");
            JsonNode c = calls.next();
            served++;
            lastWallMs = c.path("wallMs").asLong();
            if (c.hasNonNull("error")) throw new StoredFailure(c.get("error").asText());
            return new LlmResult(c.path("content").isNull() ? null : c.path("content").asText(), model, integer(c, "promptTokens"),
                integer(c, "outputTokens"), number(c, "loadMs"), number(c, "promptMs"), number(c, "evalMs"), number(c, "totalMs"));
        }

        private static Integer integer(JsonNode c, String f) {
            return c.hasNonNull(f) ? c.get(f).asInt() : null;
        }

        private static Long number(JsonNode c, String f) {
            return c.hasNonNull(f) ? c.get(f).asLong() : null;
        }
    }

    /** A stored failed call, thrown again; the harness records its original message unchanged. */
    static final class StoredFailure extends RuntimeException {
        final String stored;

        StoredFailure(String stored) {
            super(stored);
            this.stored = stored;
        }
    }

    // ------------------------------------------------------------------ comparison

    private static Outcome compare(Path source, JsonNode manifest, List<JsonNode> stored, Path dir, Map<String, Case> byId,
                                   Map<String, String> before, Stored llm) throws IOException {
        List<JsonNode> replayed = lines(dir.resolve("results.jsonl"), true);
        String runId = manifest.get("runId").asText();
        ArrayNode discrepancies = JSON.createArrayNode();
        ArrayNode changed = JSON.createArrayNode();
        Map<String, Long> scoreKeys = new TreeMap<>();
        int rawFp = 0, accFp = 0, items = 0, storedRejected = 0, replayRejected = 0, kept = 0, storedAcceptedMissing = 0, usableChanged = 0;
        Map<String, Long> transitions = new TreeMap<>(), matches = new TreeMap<>(), newlyAcceptedBy = new TreeMap<>();

        try (var w = Files.newBufferedWriter(dir.resolve("items.jsonl"), StandardCharsets.UTF_8)) {
            for (int i = 0; i < Math.max(stored.size(), replayed.size()); i++) {
                if (i >= stored.size() || i >= replayed.size()) {
                    JsonNode only = i < stored.size() ? stored.get(i) : replayed.get(i);
                    discrepancies.addObject().put("id", only.get("id").asText()).put("repeat", only.get("repeat").asInt())
                        .put("problem", i < stored.size() ? "stored document not replayed" : "replayed document not in the stored run");
                    continue;
                }
                JsonNode s = stored.get(i), r = replayed.get(i);
                String id = s.get("id").asText();
                int repeat = s.get("repeat").asInt();
                List<String> fields = new ArrayList<>();
                if (!id.equals(r.get("id").asText()) || repeat != r.get("repeat").asInt()) fields.add("id/repeat");
                for (String f : GATE) {
                    // 'match' (exact vs repaired) exists only in replays made with validator 3+; stored runs have no such key.
                    JsonNode replayedField = f.equals("accepted") ? comparable(s, r.get(f)) : r.get(f);
                    if (!Objects.equals(s.get(f), replayedField)) fields.add(f);
                }
                if (!sameCalls(s.get("calls"), r.get("calls"))) fields.add("calls");
                if (!fields.isEmpty()) {
                    ObjectNode d = discrepancies.addObject().put("id", id).put("repeat", repeat);
                    d.set("fields", JSON.valueToTree(fields));
                    if (fields.contains("accepted")) {
                        d.set("acceptedOnlyStored", onlyIn(s.get("accepted"), comparable(s, r.get("accepted"))));
                        d.set("acceptedOnlyReplay", onlyIn(comparable(s, r.get("accepted")), s.get("accepted")));
                    }
                }
                if (s.get("usable").asBoolean() != r.get("usable").asBoolean()) usableChanged++;
                storedAcceptedMissing += countOnlyIn(s.get("accepted"), comparable(s, r.get("accepted")));
                if (!s.get("rawFingerprint").equals(r.get("rawFingerprint"))) rawFp++;
                if (!s.get("acceptedFingerprint").equals(r.get("acceptedFingerprint"))) accFp++;
                s.path("scores").fieldNames().forEachRemaining(k -> { if (!Objects.equals(s.get("scores").get(k), r.get("scores").get(k))) scoreKeys.merge(k, 1L, Long::sum); });
                r.path("scores").fieldNames().forEachRemaining(k -> { if (!s.get("scores").has(k)) scoreKeys.merge(k, 1L, Long::sum); });

                for (ObjectNode item : items(runId, manifest, byId.get(id), s, r)) {
                    items++;
                    if (item.at("/stored/status").asText().equals("REJECTED")) storedRejected++;
                    if (item.at("/replay/status").asText().equals("REJECTED")) replayRejected++;
                    if (item.at("/replay/kept").asBoolean()) kept++;
                    if (item.get("changed").asBoolean()) {
                        changed.add(item);
                        transitions.merge(item.get("transition").asText(), 1L, Long::sum);
                        if (item.get("transition").asText().equals("REJECTED->PASSED")) {
                            for (JsonNode ev : item.at("/replay/evidence")) newlyAcceptedBy.merge(ev.get("match").asText(), 1L, Long::sum);
                        }
                    }
                    if (item.at("/replay/status").asText().equals("PASSED")) {
                        for (JsonNode ev : item.at("/replay/evidence")) {
                            matches.merge(ev.get("match").asText().startsWith("NORMALIZED") ? "NORMALIZED" : "EXACT", 1L, Long::sum);
                        }
                    }
                    w.write(LINE.writeValueAsString(item));
                    w.newLine();
                }
            }
        }
        boolean sourceUnchanged = before.equals(hashes(source));
        boolean reproduced = discrepancies.isEmpty() && changed.isEmpty() && sourceUnchanged;

        ObjectNode rep = JSON.createObjectNode();
        rep.put("replayVersion", VERSION).put("evidenceRules", ExtractionValidator.EVIDENCE_RULES).put("relevanceRules", ExtractionValidator.RELEVANCE_RULES)
            .put("relevanceScope", DocumentRelevance.SCOPE).put("sourceRunId", runId).put("sourceDir", source.getFileName().toString())
            .put("model", manifest.at("/model/name").asText()).put("modelDigest", manifest.at("/model/digest").asText())
            .put("promptVersion", manifest.get("promptVersion").asText()).put("promptSha256", manifest.get("promptSha256").asText())
            .put("dataset", manifest.at("/dataset/name").asText()).put("datasetSha256", manifest.at("/dataset/sha256").asText())
            .put("sourceValidatorVersion", manifest.get("validatorVersion").asText()).put("validatorVersion", ExtractionValidator.VERSION)
            .put("reproduced", reproduced).put("documentsStored", stored.size()).put("documentsReplayed", replayed.size())
            .put("documentsIdentical", replayed.size() - discrepancies.size()).put("callsServed", llm.served)
            .put("sourceFilesUnchanged", sourceUnchanged);
        rep.putObject("items").put("total", items).put("storedRejected", storedRejected).put("replayRejected", replayRejected)
            .put("replayKept", kept).put("changed", changed.size()).put("storedAcceptedMissingFromReplay", storedAcceptedMissing)
            .put("documentsUsableChanged", usableChanged);
        rep.set("transitions", JSON.valueToTree(transitions));
        rep.set("passedItemEvidenceByMatch", JSON.valueToTree(matches));
        rep.set("newlyAcceptedEvidenceByRepair", JSON.valueToTree(newlyAcceptedBy));
        rep.putObject("informational").put("rawFingerprintDiffers", rawFp).put("acceptedFingerprintDiffers", accFp)
            .put("note", "acceptedFingerprint hashed a Map.of whose key order varies per JVM; accepted content is compared directly")
            .set("scoreKeysDiffering", JSON.valueToTree(scoreKeys));
        rep.set("discrepancies", discrepancies);
        rep.set("changedItems", changed);
        JSON.writeValue(dir.resolve("reproduction.json").toFile(), rep);

        String summary = markdown(rep);
        Files.writeString(dir.resolve("reproduction.md"), summary);
        return new Outcome(dir, reproduced, stored.size(), discrepancies.size(), items, changed.size(), summary);
    }

    private static boolean sameCalls(JsonNode a, JsonNode b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!Objects.equals(a.get(i).get("content"), b.get(i).get("content")) || !Objects.equals(a.get(i).get("error"), b.get(i).get("error"))) return false;
        }
        return true;
    }

    /**
     * The replayed accepted block as comparable with the stored line: runs stored before validator 3 have no evidence
     * 'match' key, so it is dropped from the replay; a run stored with it is compared in full (exact vs repaired included).
     */
    private static JsonNode comparable(JsonNode storedLine, JsonNode replayedAccepted) {
        if (!storedLine.get("accepted").findParents("match").isEmpty()) return replayedAccepted;
        JsonNode copy = replayedAccepted.deepCopy();
        copy.findParents("match").forEach(p -> ((ObjectNode) p).remove("match"));
        return copy;
    }

    private static int countOnlyIn(JsonNode a, JsonNode b) {
        int n = 0;
        for (JsonNode list : onlyIn(a, b)) n += list.size();
        return n;
    }

    /** Accepted entries (per list) present in {@code a} but not in {@code b}. */
    private static ObjectNode onlyIn(JsonNode a, JsonNode b) {
        ObjectNode out = JSON.createObjectNode();
        for (String list : List.of("claims", "sentiment", "decisions")) {
            ArrayNode diff = out.putArray(list);
            Set<JsonNode> other = new HashSet<>();
            b.path(list).forEach(other::add);
            a.path(list).forEach(x -> { if (!other.contains(x)) diff.add(x); });
        }
        return out;
    }

    /**
     * One record per raw item of every answered call: its stored and replayed decision (from each side's rejection list),
     * and for the replay the evidence the validator located and whether the merged attempt kept it.
     */
    private static List<ObjectNode> items(String runId, JsonNode manifest, Case c, JsonNode s, JsonNode r) {
        List<ObjectNode> out = new ArrayList<>();
        Map<String, List<JsonNode>> storedRej = byItem(s.get("rejected")), replayRej = byItem(r.get("rejected"));
        ExtractionValidator validator = new ExtractionValidator(c.input().title(), c.input().text(), c.candidates(), c.input().sourceType());
        List<ExtractionPrompt.Chunk> chunks = ExtractionPrompt.chunks(c.input().text());
        boolean usable = r.get("usable").asBoolean();
        Set<String> claimKeys = new HashSet<>();
        Set<Long> sentimentCoins = new HashSet<>(), decisionCoins = new HashSet<>();
        JsonNode calls = r.get("calls");
        for (int i = 0; i < calls.size(); i++) {
            ExtractionPrompt.Chunk chunk = chunks.get(i);
            JsonNode call = calls.get(i);
            JsonNode answer = null;
            try {
                if (!call.path("content").isNull() && call.has("content")) answer = LINE.readTree(call.get("content").asText());
            } catch (IOException e) {
                answer = null;
            }
            ExtractionValidator.Result res = answer == null ? null : validator.validate(answer, chunk.ref());
            if (res == null || !res.schemaValid()) { // the whole answer is one item: failed call, invalid JSON or wrong shape
                ObjectNode item = base(runId, manifest, c.id(), s.get("repeat").asInt(), chunk, call.hasNonNull("error") ? "call" : "answer", 0, null);
                status(item.putObject("stored"), storedRej.get("answer|" + i + "|0"), call);
                status(item.putObject("replay"), replayRej.get("answer|" + i + "|0"), call).put("kept", false);
                out.add(finish(item));
                continue;
            }
            Iterator<ExtractionValidator.Claim> claims = res.claims().iterator();
            Iterator<ExtractionValidator.Sentiment> sentiments = res.sentiments().iterator();
            Iterator<ExtractionValidator.Decision> decisions = res.decisions().iterator();
            for (String kind : List.of("ambiguous_coin", "claim", "sentiment")) {
                JsonNode raw = answer.get(switch (kind) { case "claim" -> "claims"; case "sentiment" -> "sentiment"; default -> "ambiguous_coins"; });
                for (int j = 0; j < raw.size(); j++) {
                    ObjectNode item = base(runId, manifest, c.id(), s.get("repeat").asInt(), chunk, kind, j, raw.get(j).path("coin").asText(null));
                    status(item.putObject("stored"), storedRej.get(kind + "|" + i + "|" + j), null);
                    ObjectNode rp = status(item.putObject("replay"), replayRej.get(kind + "|" + i + "|" + j), null);
                    boolean passed = rp.get("status").asText().equals("PASSED");
                    boolean keep = false;
                    ArrayNode ev = rp.putArray("evidence");
                    if (passed && kind.equals("claim")) {
                        var x = claims.next();
                        evidence(ev, "evidence", x.evidence(), x.strength(), raw.get(j).path("evidence").asText(null));
                        keep = claimKeys.add(x.key());
                    } else if (passed && kind.equals("sentiment")) {
                        var x = sentiments.next();
                        evidence(ev, "tone", x.toneEvidence(), x.toneStrength(), raw.get(j).path("tone_evidence").asText(null));
                        evidence(ev, "market", x.marketEvidence(), x.marketStrength(), raw.get(j).path("market_evidence").asText(null));
                        evidence(ev, "implication", x.implicationEvidence(), x.implicationStrength(), raw.get(j).path("implication_evidence").asText(null));
                        keep = sentimentCoins.add(x.coinId());
                    } else if (passed) {
                        var x = decisions.next();
                        evidence(ev, "evidence", x.evidence(), null, raw.get(j).path("evidence").asText(null));
                        keep = decisionCoins.add(x.coinId());
                    }
                    rp.put("kept", usable && keep);
                    out.add(finish(item));
                }
            }
        }
        return out;
    }

    private static ObjectNode base(String runId, JsonNode manifest, String doc, int repeat, ExtractionPrompt.Chunk chunk, String kind, int index,
                                   String coin) {
        ObjectNode o = LINE.createObjectNode();
        o.put("run", runId).put("model", manifest.at("/model/name").asText()).put("modelDigest", manifest.at("/model/digest").asText())
            .put("prompt", manifest.get("promptVersion").asText()).put("doc", doc).put("repeat", repeat).put("chunk", chunk.index())
            .put("chunkStart", chunk.start()).put("chunkEnd", chunk.end()).put("kind", kind).put("index", index).put("coin", coin);
        return o;
    }

    /** REJECTED with its reason, or PASSED; field-level notes (dropped coin, removed name or time) are listed either way. */
    private static ObjectNode status(ObjectNode o, List<JsonNode> rejections, JsonNode failedCall) {
        String reason = null;
        List<String> notes = new ArrayList<>();
        for (JsonNode x : rejections == null ? List.<JsonNode>of() : rejections) {
            String text = CHUNK.matcher(x.get("reason").asText()).replaceFirst("");
            if (x.get("kind").asText().equals("claim_coin") || x.get("kind").asText().equals("claim_field")) notes.add(text);
            else if (reason == null) reason = text;
        }
        if (failedCall != null && failedCall.hasNonNull("error")) reason = "call failed: " + failedCall.get("error").asText();
        o.put("status", reason != null ? "REJECTED" : "PASSED").put("reason", reason);
        o.set("notes", JSON.valueToTree(notes));
        return o;
    }

    private static ObjectNode finish(ObjectNode item) {
        JsonNode a = item.get("stored"), b = item.get("replay");
        item.put("transition", a.get("status").asText() + "->" + b.get("status").asText());
        item.put("changed", !a.get("status").equals(b.get("status")) || !a.get("reason").equals(b.get("reason")) || !a.get("notes").equals(b.get("notes")));
        return item;
    }

    /**
     * The located passage: original-document field and offsets, how it matched ("EXACT" or the S1 repairs), and, for a
     * repaired match only, the model's own string next to the source passage so each repair can be reviewed.
     */
    private static void evidence(ArrayNode out, String role, Evidence e, ExtractionValidator.Strength strength, String modelText) {
        if (e == null) return;
        ObjectNode o = out.addObject();
        o.put("role", role).put("field", e.field()).put("start", e.start()).put("end", e.end()).put("match", e.match())
            .put("strength", strength == null ? null : strength.name()).put("containsInstruction", e.containsInstruction());
        if (!e.exact()) o.put("modelText", modelText).put("sourceText", e.text());
    }

    /** Rejections keyed by base kind | chunk | item index (claim_coin and claim_field belong to their claim). */
    private static Map<String, List<JsonNode>> byItem(JsonNode rejected) {
        Map<String, List<JsonNode>> out = new HashMap<>();
        for (JsonNode x : rejected) {
            Matcher m = CHUNK.matcher(x.get("reason").asText());
            String chunk = m.find() ? m.group(1) : "0";
            String kind = x.get("kind").asText().startsWith("claim") ? "claim" : x.get("kind").asText().startsWith("sentiment") ? "sentiment" : x.get("kind").asText();
            out.computeIfAbsent(kind + "|" + chunk + "|" + x.get("index").asInt(), k -> new ArrayList<>()).add(x);
        }
        return out;
    }

    // ------------------------------------------------------------------ plumbing

    private static String markdown(JsonNode rep) {
        StringBuilder sb = new StringBuilder("# Replay of " + rep.get("sourceRunId").asText() + "\n\n");
        sb.append("- Model ").append(rep.get("model").asText()).append(" (").append(rep.get("modelDigest").asText()).append("), prompt ")
            .append(rep.get("promptVersion").asText()).append(" (").append(rep.get("promptSha256").asText(), 0, 12).append("), dataset ")
            .append(rep.get("dataset").asText()).append('\n');
        sb.append("- Validator: stored run ").append(rep.get("sourceValidatorVersion").asText()).append(", replay ")
            .append(rep.get("validatorVersion").asText()).append("; no model calls (").append(rep.get("callsServed").asInt())
            .append(" stored answers served)\n");
        sb.append("- **Reproduced: ").append(rep.get("reproduced").asBoolean() ? "YES" : "NO").append("**. Documents identical ")
            .append(rep.get("documentsIdentical").asInt()).append(" of ").append(rep.get("documentsStored").asInt())
            .append("; source files unchanged: ").append(rep.get("sourceFilesUnchanged").asBoolean()).append('\n');
        JsonNode it = rep.get("items");
        sb.append("- Items ").append(it.get("total").asInt()).append(": rejected stored ").append(it.get("storedRejected").asInt())
            .append(", replay ").append(it.get("replayRejected").asInt()).append("; kept ").append(it.get("replayKept").asInt())
            .append("; changed ").append(it.get("changed").asInt()).append('\n');
        sb.append("- Evidence rules ").append(rep.get("evidenceRules").asText()).append("; changed items by transition ")
            .append(rep.get("transitions")).append("; newly accepted evidence by repair ").append(rep.get("newlyAcceptedEvidenceByRepair"))
            .append("; evidence of passed items by match ").append(rep.get("passedItemEvidenceByMatch"))
            .append("; stored accepted items missing from replay ").append(it.get("storedAcceptedMissingFromReplay").asInt())
            .append("; documents whose usability changed ").append(it.get("documentsUsableChanged").asInt()).append('\n');
        JsonNode inf = rep.get("informational");
        sb.append("- Informational: raw fingerprint differs on ").append(inf.get("rawFingerprintDiffers").asInt())
            .append(", accepted fingerprint (key order) on ").append(inf.get("acceptedFingerprintDiffers").asInt())
            .append("; score keys differing: ").append(inf.get("scoreKeysDiffering").size() == 0 ? "none" : inf.get("scoreKeysDiffering").toString()).append('\n');
        if (!rep.get("discrepancies").isEmpty()) {
            sb.append("\n| Document | Repeat | Differs in |\n|---|---|---|\n");
            rep.get("discrepancies").forEach(d -> sb.append("| ").append(d.get("id").asText()).append(" | ").append(d.get("repeat").asInt())
                .append(" | ").append(d.has("fields") ? d.get("fields").toString() : d.get("problem").asText()).append(" |\n"));
        }
        if (!rep.get("changedItems").isEmpty()) {
            sb.append("\n| Document | Repeat | Chunk | Item | Stored | Replay |\n|---|---|---|---|---|---|\n");
            rep.get("changedItems").forEach(x -> sb.append("| ").append(x.get("doc").asText()).append(" | ").append(x.get("repeat").asInt())
                .append(" | ").append(x.get("chunk").asInt()).append(" | ").append(x.get("kind").asText()).append(' ').append(x.get("index").asInt())
                .append(" | ").append(decision(x.get("stored"))).append(" | ").append(decision(x.get("replay"))).append(" |\n"));
        }
        return sb.toString();
    }

    private static String decision(JsonNode d) {
        return (d.get("status").asText() + (d.get("reason").isNull() ? "" : ": " + d.get("reason").asText())).replace("|", "/");
    }

    private static List<JsonNode> lines(Path file, boolean replay) throws IOException {
        List<JsonNode> out = new ArrayList<>();
        for (String l : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (l.isBlank()) continue;
            // A replayed failed call reaches ExtractionService under this exception's name; the stored run had the original name.
            out.add(LINE.readTree(replay ? l.replace(StoredFailure.class.getSimpleName() + ": ", "") : l));
        }
        return out;
    }

    /** SHA-256 of every regular file directly in {@code dir}, by name. */
    static Map<String, String> hashes(Path dir) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (var files = Files.list(dir)) {
            for (Path f : files.filter(Files::isRegularFile).sorted().toList()) out.put(f.getFileName().toString(), sha256(f));
        }
        return out;
    }

    static String sha256(Path file) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
