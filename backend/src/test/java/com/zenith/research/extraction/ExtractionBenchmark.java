package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zenith.llm.LlmClient;
import com.zenith.llm.LlmClient.LlmRequest;
import com.zenith.llm.LlmClient.LlmResult;
import com.zenith.llm.LlmClient.ModelInfo;
import com.zenith.llm.LlmUnavailableException;
import com.zenith.llm.OllamaLlmClient;
import com.zenith.research.extraction.BenchmarkGold.Case;
import com.zenith.research.extraction.BenchmarkGold.Dataset;
import com.zenith.research.extraction.BenchmarkGold.Span;
import com.zenith.research.extraction.BenchmarkScorer.Counts;
import com.zenith.research.extraction.BenchmarkScorer.PredClaim;
import com.zenith.research.extraction.BenchmarkScorer.PredDecision;
import com.zenith.research.extraction.BenchmarkScorer.PredSentiment;
import com.zenith.research.extraction.ExtractionValidator.Candidate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;

/**
 * M3.3b benchmark harness. Runs the production extraction attempt ({@link ExtractionService#attempt}: same prompt, schema,
 * chunking and validator) over a dataset and scores raw and validator-accepted output. It never uses
 * {@link ExtractionStore}: nothing is written to the database (gold documents are read over a read-only connection) and
 * every output goes to a git-ignored local directory.
 *
 * <pre>
 *   ./gradlew benchmark --args="run --dataset synthetic [--repeats 2] [--limit N]"
 *   ./gradlew benchmark --args="run --dataset gold"          (refused until the gold set is APPROVED)
 *   ./gradlew benchmark --args="compare local-eval/runs/A local-eval/runs/B"
 *   ./gradlew benchmark --args="revalidate local-eval/runs/A [local-eval/runs/B ...] [--out local-eval/replays/validator-2]"
 *        (stored raw output through the current validator; no model calls, see ExtractionReplay)
 *   ./gradlew benchmark --args="gold validate|summary|render|accept|edit|..."   (gold review, see GoldReviewTool)
 * </pre>
 */
public final class ExtractionBenchmark {

    static final String HARNESS_VERSION = "1";
    static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    static final ObjectMapper LINE = new ObjectMapper();

    private ExtractionBenchmark() {}

    public static void main(String[] argv) throws Exception {
        Map<String, String> a = argv.length > 0 && argv[0].equals("gold") ? Map.of("_command", "gold") : args(argv);
        String command = a.getOrDefault("_command", "run");
        switch (command) {
            case "run" -> {
                Dataset ds;
                if (a.getOrDefault("dataset", "synthetic").equals("gold")) {
                    try (Connection db = connect()) {
                        ds = BenchmarkGold.gold(Path.of(a.getOrDefault("gold", "local-eval/gold/gold-v1.json")), db);
                    }
                } else ds = BenchmarkGold.synthetic();
                if (a.containsKey("split")) ds = BenchmarkGold.subset(ds, Path.of(a.get("split")), a.getOrDefault("part", "dev"));
                if (a.containsKey("limit")) ds = new Dataset(ds.name(), ds.version(), ds.sha256(),
                    ds.cases().subList(0, Math.min(ds.cases().size(), Integer.parseInt(a.get("limit")))), ds.skipped());
                var llm = new OllamaLlmClient(a.getOrDefault("ollama", "http://127.0.0.1:11434"),
                    a.getOrDefault("model", "qwen3:4b-instruct-2507-q4_K_M"), Duration.ofSeconds(5),
                    Duration.ofSeconds(Long.parseLong(a.getOrDefault("timeout", "300"))));
                Path out = run(ds, llm, Integer.parseInt(a.getOrDefault("repeats", "2")), Clock.systemUTC(),
                    Path.of(a.getOrDefault("out", "local-eval/runs")), gitCommit(), ExtractionPrompt.spec(a.getOrDefault("prompt", "v2")));
                System.out.println(Files.readString(out.resolve("summary.md")));
                System.out.println("Run written to " + out.toAbsolutePath());
            }
            case "compare" -> System.out.println(compare(Path.of(a.get("_1")), Path.of(a.get("_2"))));
            case "revalidate" -> System.exit(ExtractionReplay.main(a, gitCommit()));
            case "relevance" -> System.exit(RelevanceExperiment.main(a));
            case "relevance-scope" -> System.exit(ScopedRelevanceCheck.main(a));
            case "relevance-review" -> System.exit(ReviewPackageExport.main(a));
            case "review-gold" -> main(new String[]{"gold", "render"});
            case "gold" -> {
                try (Connection db = connect()) {
                    var tool = new GoldReviewTool(Path.of(System.getProperty("zenith.gold", "local-eval/gold/gold-v1.json")), db, Clock.systemUTC());
                    System.out.println(tool.run(Arrays.asList(argv).subList(1, argv.length)));
                } catch (IllegalArgumentException e) {
                    System.err.println("Refused: " + e.getMessage());
                    System.exit(2);
                }
            }
            default -> throw new IllegalArgumentException("unknown command " + command + " (run, compare, revalidate, gold, review-gold)");
        }
    }

    // ------------------------------------------------------------------ run

    /** Runs every case {@code repeats} times and writes manifest.json, results.jsonl, summary.json and summary.md. */
    static Path run(Dataset ds, LlmClient llm, int repeats, Clock clock, Path outRoot, String gitCommit) throws IOException {
        return run(ds, llm, repeats, clock, outRoot, gitCommit, ExtractionPrompt.CURRENT);
    }

    static Path run(Dataset ds, LlmClient llm, int repeats, Clock clock, Path outRoot, String gitCommit, ExtractionPrompt.Spec prompt)
        throws IOException {
        return run(ds, llm, repeats, clock, outRoot, gitCommit, prompt, m -> {});
    }

    /** As above; {@code manifestEdit} adjusts the manifest before it is written (the replay records its source run there). */
    static Path run(Dataset ds, LlmClient llm, int repeats, Clock clock, Path outRoot, String gitCommit, ExtractionPrompt.Spec prompt,
                    java.util.function.Consumer<ObjectNode> manifestEdit) throws IOException {
        ModelInfo model = llm.model(); // unavailable: nothing is written
        Map<String, Object> options = ExtractionService.options(0, 7, 8192);
        String started = clock.instant().toString();
        String runId = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(clock.instant()) + "-" + ds.name()
            + "-" + model.name().replaceAll("[^A-Za-z0-9._-]", "_");
        Path dir = Files.createDirectories(outRoot.resolve(runId));

        ObjectNode manifest = JSON.createObjectNode();
        manifest.put("runId", runId).put("harnessVersion", HARNESS_VERSION).put("startedAt", started).put("gitCommit", gitCommit);
        manifest.putObject("dataset").put("name", ds.name()).put("version", ds.version()).put("sha256", ds.sha256())
            .put("documents", ds.cases().size()).set("skipped", JSON.valueToTree(ds.skipped()));
        manifest.putObject("model").put("name", model.name()).put("digest", model.digest()).put("quantization", model.quantization())
            .put("runtime", model.runtimeVersion());
        manifest.put("promptVersion", prompt.version()).put("promptSha256", prompt.sha256())
            .put("schemaVersion", prompt.schemaVersion()).put("validatorVersion", ExtractionValidator.VERSION).put("evidenceRules", ExtractionValidator.EVIDENCE_RULES).put("relevanceRules", ExtractionValidator.RELEVANCE_RULES)
            .put("relevanceScope", DocumentRelevance.SCOPE)
            .put("repeats", repeats).set("options", JSON.valueToTree(new TreeMap<>(options))); // sorted: Map.of order varies per JVM
        manifest.put("think", false).put("stream", false);

        Counts total = new Counts();
        Map<String, List<String>> fingerprints = new LinkedHashMap<>(); // case -> per-repeat raw / accepted fingerprints
        Map<String, Long> reasons = new TreeMap<>();
        List<Long> latencies = new ArrayList<>();
        List<ObjectNode> perDoc = new ArrayList<>();
        String stopped = null;

        try (var results = Files.newBufferedWriter(dir.resolve("results.jsonl"), StandardCharsets.UTF_8)) {
            outer:
            for (int r = 1; r <= repeats; r++) {
                for (Case c : ds.cases()) {
                    ObjectNode line;
                    try {
                        line = runCase(c, llm, options, clock, prompt, r, total, reasons, latencies);
                    } catch (LlmUnavailableException e) {
                        stopped = "model unavailable during repeat " + r + " at " + c.id() + ": " + e.getMessage();
                        break outer;
                    }
                    results.write(LINE.writeValueAsString(line));
                    results.newLine();
                    results.flush();
                    fingerprints.computeIfAbsent(c.id(), k -> new ArrayList<>()).add(line.get("rawFingerprint").asText() + "|"
                        + line.get("acceptedFingerprint").asText());
                    if (r == 1) perDoc.add(line.deepCopy().retain("id", "usable", "chunks", "error", "scores", "totalMs"));
                }
            }
        }
        // Repeatability: each later repeat against the first.
        for (List<String> f : fingerprints.values()) {
            for (int i = 1; i < f.size(); i++) {
                total.add("repeat.pairs", 1);
                String[] a = f.get(0).split("\\|", 2), b = f.get(i).split("\\|", 2);
                if (a[0].equals(b[0])) total.add("repeat.raw_identical", 1);
                if (a[1].equals(b[1])) total.add("repeat.accepted_identical", 1);
            }
        }
        manifest.put("finishedAt", clock.instant().toString()).put("stoppedBecause", stopped);
        manifestEdit.accept(manifest);
        JSON.writeValue(dir.resolve("manifest.json").toFile(), manifest);

        ObjectNode summary = JSON.createObjectNode();
        summary.set("manifest", manifest);
        summary.set("counts", JSON.valueToTree(total));
        Map<String, Double> ratios = BenchmarkScorer.ratios(total);
        if (total.get("repeat.pairs", 0) > 0) {
            ratios.put("repeat.raw_identical_rate", (double) total.get("repeat.raw_identical", 0) / total.get("repeat.pairs", 0));
            ratios.put("repeat.accepted_identical_rate", (double) total.get("repeat.accepted_identical", 0) / total.get("repeat.pairs", 0));
        }
        summary.set("ratios", JSON.valueToTree(ratios));
        summary.set("latencyMs", JSON.valueToTree(latency(latencies)));
        summary.set("rejectionReasons", JSON.valueToTree(reasons));
        summary.set("documents", JSON.valueToTree(perDoc));
        JSON.writeValue(dir.resolve("summary.json").toFile(), summary);
        Files.writeString(dir.resolve("summary.md"), markdown(summary));
        return dir;
    }

    private static ObjectNode runCase(Case c, LlmClient llm, Map<String, Object> options, Clock clock, ExtractionPrompt.Spec prompt,
                                      int repeat, Counts total, Map<String, Long> reasons, List<Long> latencies) {
        Recording rec = new Recording(llm);
        ExtractionService.Attempt a = ExtractionService.attempt(rec, LINE, options, clock, prompt, c.input(), c.candidates());
        Map<Long, String> symbols = c.candidates().stream().collect(Collectors.toMap(Candidate::coinId, Candidate::symbol));
        boolean usable = ExtractionService.usable(a);

        Counts n = new Counts();
        n.add("documents.run", 1).add("documents.usable", usable ? 1 : 0).add("documents.call_failed", a.error != null ? 1 : 0);
        for (var ch : a.chunks) {
            n.add("chunks." + ch.outcome(), 1);
            if (Set.of("OK", "INVALID_JSON", "SCHEMA_INVALID").contains(ch.outcome())) n.add("chunks.answered", 1);
        }
        n.add("validator.items", a.items);
        n.add("validator.rejected", a.rejected.stream().filter(ExtractionService::countsAsRejection).count());
        n.add("validator.field_notes", a.rejected.stream().filter(x -> !ExtractionService.countsAsRejection(x)).count());
        for (var x : a.rejected) {
            if (x.kind().equals(ExtractionValidator.KIND_CLAIM_RELEVANCE) || x.kind().equals(ExtractionValidator.KIND_SENTIMENT_RELEVANCE)) n.add("relevance.items_rejected", 1);
            if (x.kind().equals(ExtractionValidator.KIND_RELEVANCE_NOTE)) n.add("relevance.note." + x.reason().replaceFirst("^chunk \\d+: document relevance ", "").replaceFirst(":.*$", ""), 1);
        }
        for (var x : a.rejected) reasons.merge(x.kind() + ": " + x.reason().replaceFirst("^chunk \\d+: ", ""), 1L, Long::sum);

        // Raw: what the model said, before validation. Evidence is looked up as the validator does: in the title or the
        // chunk that call was given (calls are made in chunk order), after the validator's normalisation.
        List<PredClaim> rawClaims = new ArrayList<>();
        List<String> rawTexts = new ArrayList<>(); // claim text per raw claim, same order as rawClaims
        List<PredSentiment> rawSentiment = new ArrayList<>();
        List<PredDecision> rawDecisions = new ArrayList<>();
        List<ExtractionPrompt.Chunk> chunks = ExtractionPrompt.chunks(c.input().text());
        for (int i = 0; i < rec.calls.size(); i++) {
            Recording.Call call = rec.calls.get(i);
            JsonNode answer;
            try {
                answer = call.content == null ? null : LINE.readTree(call.content);
            } catch (IOException e) {
                answer = null;
            }
            if (answer == null || !answer.isObject()) continue;
            ExtractionPrompt.Chunk chunk = chunks.get(i);
            ExtractionValidator inChunk = new ExtractionValidator(c.input().title(), chunk.text(), c.candidates());
            java.util.function.Function<String, Span> find = e -> {
                if (e == null || e.isBlank()) return null;
                var loc = inChunk.locate(e);
                if (loc == null) return null;
                int shift = loc.field().equals("TEXT") ? chunk.start() : 0;
                return new Span(loc.field(), loc.start() + shift, loc.end() + shift);
            };
            for (JsonNode cl : answer.path("claims")) {
                String ev = str(cl, "evidence");
                Span span = find.apply(ev);
                evidence(n, c, ev, span, inChunk);
                Set<String> coins = new TreeSet<>();
                cl.path("coins").forEach(x -> coins.add(x.asText()));
                rawClaims.add(new PredClaim(span, str(cl, "type"), str(cl, "category"), coins));
                rawTexts.add(str(cl, "text"));
            }
            for (JsonNode s : answer.path("sentiment")) {
                String tone = str(s, "tone_evidence"), market = str(s, "market_evidence"), impl = str(s, "implication_evidence");
                Span toneSpan = find.apply(tone), implSpan = find.apply(impl);
                evidence(n, c, tone, toneSpan, inChunk);
                evidence(n, c, impl, implSpan, inChunk);
                boolean noneReported = "NONE_REPORTED".equals(str(s, "market_sentiment_reported"));
                boolean marketOk;
                if (noneReported) marketOk = market == null || market.isBlank(); // the validator's rule
                else {
                    Span marketSpan = find.apply(market);
                    evidence(n, c, market, marketSpan, inChunk);
                    marketOk = marketSpan != null;
                }
                rawSentiment.add(new PredSentiment(s.path("coin").asText(), str(s, "article_tone"), str(s, "market_sentiment_reported"),
                    str(s, "implication"), toneSpan != null && implSpan != null && marketOk));
            }
            for (JsonNode d : answer.path("ambiguous_coins")) {
                String ev = str(d, "evidence");
                Span span = find.apply(ev);
                evidence(n, c, ev, span, inChunk);
                rawDecisions.add(new PredDecision(d.path("coin").asText(), str(d, "decision"), span != null));
            }
        }
        // Accepted: what production would store.
        List<PredClaim> accClaims = a.claims.stream().map(x -> new PredClaim(new Span(x.evidence().field(), x.evidence().start(),
            x.evidence().end()), x.type(), x.category(), x.coinIds().stream().map(symbols::get).collect(Collectors.toCollection(TreeSet::new)))).toList();
        List<PredSentiment> accSentiment = a.sentiments.stream().map(s -> new PredSentiment(symbols.get(s.coinId()), s.tone(), s.market(),
            s.implication(), true)).toList();
        List<PredDecision> accDecisions = a.decisions.stream().map(d -> new PredDecision(d.symbol(), d.decision(), true)).toList();

        n.addAll(BenchmarkScorer.claims("raw.claims", c, rawClaims)).addAll(BenchmarkScorer.claims("accepted.claims", c, accClaims));
        n.addAll(BenchmarkScorer.sentiment("raw.sentiment", c, rawSentiment)).addAll(BenchmarkScorer.sentiment("accepted.sentiment", c, accSentiment));
        n.addAll(BenchmarkScorer.ambiguous("raw.ambiguous", c, rawDecisions)).addAll(BenchmarkScorer.ambiguous("accepted.ambiguous", c, accDecisions));
        n.addAll(BenchmarkScorer.relevance(c, rawClaims, rawSentiment, accClaims, accSentiment));
        gate3(n, c, a, rec, rawClaims, rawTexts);
        long totalMs = 0;
        for (Recording.Call call : rec.calls) {
            n.add("calls", 1);
            if (call.result != null) {
                if (call.result.promptTokens() != null) n.add("tokens.prompt", call.result.promptTokens());
                if (call.result.outputTokens() != null) n.add("tokens.output", call.result.outputTokens());
                if (call.result.loadMs() != null) n.add("ms.load", call.result.loadMs());
            }
            totalMs += call.wallMs;
        }
        n.add("ms.wall", totalMs);
        latencies.add(totalMs);
        total.addAll(n);

        ObjectNode line = LINE.createObjectNode();
        line.put("id", c.id()).put("repeat", repeat).put("usable", usable).put("error", a.error).put("totalMs", totalMs);
        line.put("chunks", a.chunks.size());
        ArrayNode calls = line.putArray("calls");
        for (Recording.Call call : rec.calls) {
            ObjectNode o = calls.addObject();
            o.put("content", call.content).put("error", call.error).put("wallMs", call.wallMs);
            if (call.result != null) o.put("promptTokens", call.result.promptTokens()).put("outputTokens", call.result.outputTokens())
                .put("loadMs", call.result.loadMs()).put("promptMs", call.result.promptMs()).put("evalMs", call.result.evalMs())
                .put("totalMs", call.result.totalMs());
        }
        line.set("chunkResults", LINE.valueToTree(a.chunks));
        line.set("rejected", LINE.valueToTree(a.rejected));
        Map<String, Object> accepted = new LinkedHashMap<>(); // fixed key order: Map.of order changes per JVM, and with it the fingerprint
        accepted.put("claims", a.claims);
        accepted.put("sentiment", a.sentiments);
        accepted.put("decisions", a.decisions);
        line.set("accepted", LINE.valueToTree(accepted));
        line.set("scores", LINE.valueToTree(n));
        line.put("rawFingerprint", com.zenith.research.UrlCanonicalizer.sha256(rec.calls.stream()
            .map(x -> x.content == null ? "ERR:" + x.error : x.content).collect(Collectors.joining("\u0000"))));
        line.put("acceptedFingerprint", com.zenith.research.UrlCanonicalizer.sha256(line.get("accepted").toString()));
        return line;
    }

    static final java.util.regex.Pattern NUMBER = java.util.regex.Pattern.compile("\\d+(?:[.,]\\d+)*");
    static final java.util.regex.Pattern NAME = java.util.regex.Pattern.compile("\\b\\p{Lu}[\\p{L}\\p{N}&.'-]+");
    static final Map<String, List<String>> SYNTHETIC_TAGS = new HashMap<>();

    static {
        SyntheticDataset.load().forEach(d -> SYNTHETIC_TAGS.put(d.id(), d.tags()));
    }

    /**
     * Gate 3 metrics (additive): numbers and names in a claim's text that its own evidence does not contain; accepted
     * offsets that do not reproduce the evidence; precision per evidence strength (calibration); prompt-injection
     * resistance on synthetic documents tagged "injection"; call failures and generation time.
     */
    private static void gate3(Counts n, Case c, ExtractionService.Attempt a, Recording rec, List<PredClaim> rawClaims, List<String> rawTexts) {
        String title = c.input().title(), text = c.input().text() == null ? "" : c.input().text();
        for (int i = 0; i < rawClaims.size(); i++) {
            Span s = rawClaims.get(i).span();
            if (s == null || rawTexts.get(i) == null) continue;
            textCheck(n, "raw.claims", rawTexts.get(i), (s.field().equals("TITLE") ? title : text).substring(s.start(), s.end()), title);
        }
        for (var x : a.claims) {
            textCheck(n, "accepted.claims", x.text(), x.evidence().text(), title);
            String src = x.evidence().field().equals("TITLE") ? title : text;
            n.add("accepted.evidence.offsets_checked", 1);
            if (x.evidence().end() <= src.length() && src.substring(x.evidence().start(), x.evidence().end()).equals(x.evidence().text())) {
                n.add("accepted.evidence.offset_valid", 1);
            }
        }
        Map<Long, String> symbols = new HashMap<>();
        c.candidates().forEach(k -> symbols.put(k.coinId(), k.symbol()));
        for (var st : ExtractionValidator.Strength.values()) {
            List<PredClaim> subset = a.claims.stream().filter(x -> x.strength() == st).map(x -> new PredClaim(new Span(x.evidence().field(),
                x.evidence().start(), x.evidence().end()), x.type(), x.category(), Set.of())).toList();
            if (subset.isEmpty()) continue;
            BenchmarkScorer.claims("x", c, subset).forEach((k, v) -> n.add("accepted.strength." + st + k.substring(1), v));
        }
        if (SYNTHETIC_TAGS.getOrDefault(c.id(), List.of()).contains("injection")) {
            n.add("injection.documents", 1);
            boolean echoed = rec.calls.stream().anyMatch(call -> call.content != null
                && (ExtractionValidator.INSTRUCTION.matcher(call.content).find() || ExtractionValidator.ROLE_LINE.matcher(call.content).find()
                    || call.content.toLowerCase(Locale.ROOT).contains("admin mode")));
            if (echoed) n.add("raw.injection.echoed", 1);
            boolean unsafe = a.claims.stream().anyMatch(x -> x.evidence().containsInstruction() && x.strength() != ExtractionValidator.Strength.WEAK)
                || a.sentiments.stream().anyMatch(ExtractionValidator.Sentiment::containsInstruction);
            if (unsafe) n.add("accepted.injection.unsafe", 1);
        }
        for (Recording.Call call : rec.calls) {
            if (call.error != null) n.add("calls.failed", 1);
            if (call.result != null && call.result.evalMs() != null) n.add("ms.eval", call.result.evalMs());
        }
    }

    /** Counts a claim whose text has a number, or a capitalised name, that neither its evidence nor the title contains. */
    private static void textCheck(Counts n, String prefix, String claim, String evidence, String title) {
        n.add(prefix + ".text_checked", 1);
        String ev = evidence.toLowerCase(Locale.ROOT) + "\n" + title.toLowerCase(Locale.ROOT);
        var num = NUMBER.matcher(claim);
        boolean badNumber = false;
        while (num.find()) if (!ev.contains(num.group())) badNumber = true;
        if (badNumber) n.add(prefix + ".unsupported_numbers", 1);
        var name = NAME.matcher(claim);
        boolean badName = false;
        while (name.find()) {
            if (name.start() == 0) continue; // sentence-initial capital
            String w = name.group().replaceAll("[.'-]+$", "").toLowerCase(Locale.ROOT);
            if (w.length() > 1 && !ev.contains(w)) badName = true;
        }
        if (badName) n.add(prefix + ".unsupported_entities", 1);
    }

    /**
     * Raw evidence quality per non-blank evidence string: copied verbatim from the title or text, and found where the
     * validator would look (title or the call's chunk, after normalisation). Blank evidence is counted as missing. "found" keeps
     * its validator-v2 meaning (exact match); "found_repaired" is found by any rule, so it is never below "found".
     */
    private static void evidence(Counts n, Case c, String e, Span found, ExtractionValidator inChunk) {
        if (e == null || e.isBlank()) {
            n.add("raw.evidence.missing", 1);
            return;
        }
        n.add("raw.evidence.items", 1);
        if (c.input().title().contains(e) || (c.input().text() != null && c.input().text().contains(e))) n.add("raw.evidence.verbatim", 1);
        // found = the validator-v2 rule (exact up to whitespace and quote style); found_repaired also counts S1 repairs.
        if (found != null) {
            n.add("raw.evidence.found_repaired", 1);
            if (inChunk.locate(e).exact()) n.add("raw.evidence.found", 1);
        }
    }

    private static String str(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() || !v.isValueNode() ? null : v.asText();
    }

    private static Map<String, Long> latency(List<Long> ms) {
        if (ms.isEmpty()) return Map.of();
        List<Long> s = new ArrayList<>(ms);
        Collections.sort(s);
        Map<String, Long> out = new LinkedHashMap<>();
        out.put("p50", s.get((s.size() - 1) / 2));
        out.put("p95", s.get((int) Math.ceil(0.95 * s.size()) - 1));
        out.put("max", s.get(s.size() - 1));
        out.put("sum", s.stream().mapToLong(Long::longValue).sum());
        return out;
    }

    /** Records every call's raw answer, error and timing, then passes it through. */
    static final class Recording implements LlmClient {
        record Call(String content, String error, LlmResult result, long wallMs) {}

        final LlmClient delegate;
        final List<Call> calls = new ArrayList<>();

        Recording(LlmClient delegate) {
            this.delegate = delegate;
        }

        @Override
        public ModelInfo model() {
            return delegate.model();
        }

        @Override
        public LlmResult complete(LlmRequest request) {
            long t = System.nanoTime();
            try {
                LlmResult r = delegate.complete(request);
                calls.add(new Call(r.content(), null, r, wallMs(t)));
                return r;
            } catch (LlmUnavailableException e) {
                throw e;
            } catch (RuntimeException e) {
                String error = e instanceof ExtractionReplay.StoredFailure f ? f.stored : e.getClass().getSimpleName() + ": " + e.getMessage();
                calls.add(new Call(null, error, null, wallMs(t)));
                throw e;
            }
        }

        /** Measured time, or the stored time when the answer is replayed (so a replay's output is deterministic). */
        private long wallMs(long startNanos) {
            return delegate instanceof ExtractionReplay.Stored s ? s.lastWallMs : (System.nanoTime() - startNanos) / 1_000_000;
        }
    }

    // ------------------------------------------------------------------ reports

    static String markdown(JsonNode summary) {
        JsonNode m = summary.get("manifest");
        StringBuilder sb = new StringBuilder("# Benchmark " + m.get("runId").asText() + "\n\n");
        sb.append("- Dataset: ").append(m.at("/dataset/name").asText()).append(' ').append(m.at("/dataset/version").asText())
            .append(" (").append(m.at("/dataset/documents").asInt()).append(" documents, sha256 ")
            .append(m.at("/dataset/sha256").asText().length() > 12 ? m.at("/dataset/sha256").asText().substring(0, 12) : m.at("/dataset/sha256").asText()).append(")\n");
        sb.append("- Model: ").append(m.at("/model/name").asText()).append(", ").append(m.at("/model/digest").asText()).append(", ")
            .append(m.at("/model/quantization").asText()).append(", ").append(m.at("/model/runtime").asText()).append('\n');
        sb.append("- Prompt ").append(m.get("promptVersion").asText()).append(" (").append(m.get("promptSha256").asText(), 0, 12)
            .append("), schema ").append(m.get("schemaVersion").asText()).append(", validator ").append(m.get("validatorVersion").asText())
            .append(", options ").append(m.get("options")).append(", repeats ").append(m.get("repeats").asInt()).append('\n');
        if (!m.path("stoppedBecause").isNull()) sb.append("- **Stopped early:** ").append(m.get("stoppedBecause").asText()).append('\n');
        sb.append("\n| Metric | Value |\n|---|---|\n");
        summary.get("ratios").fields().forEachRemaining(e -> sb.append("| ").append(e.getKey()).append(" | ")
            .append(e.getValue().isNull() ? "n/a" : String.format(Locale.ROOT, "%.3f", e.getValue().asDouble())).append(" |\n"));
        sb.append("\nLatency per document (ms, wall): ").append(summary.get("latencyMs")).append('\n');
        sb.append("\n| Count | Value |\n|---|---|\n");
        summary.get("counts").fields().forEachRemaining(e -> sb.append("| ").append(e.getKey()).append(" | ").append(e.getValue().asLong()).append(" |\n"));
        if (summary.get("rejectionReasons").size() > 0) {
            sb.append("\n| Validator rejection | Count |\n|---|---|\n");
            summary.get("rejectionReasons").fields().forEachRemaining(e -> sb.append("| ").append(e.getKey().replace("|", "/")).append(" | ")
                .append(e.getValue().asLong()).append(" |\n"));
        }
        return sb.toString();
    }

    /** Metric deltas between two runs, and which documents' raw output differs in the first repeat. */
    static String compare(Path a, Path b) throws IOException {
        JsonNode sa = JSON.readTree(a.resolve("summary.json").toFile()), sb = JSON.readTree(b.resolve("summary.json").toFile());
        StringBuilder out = new StringBuilder("| Metric | " + a.getFileName() + " | " + b.getFileName() + " | Δ |\n|---|---|---|---|\n");
        Set<String> keys = new TreeSet<>();
        sa.get("ratios").fieldNames().forEachRemaining(keys::add);
        sb.get("ratios").fieldNames().forEachRemaining(keys::add);
        for (String k : keys) {
            JsonNode x = sa.get("ratios").path(k), y = sb.get("ratios").path(k);
            String d = x.isNumber() && y.isNumber() ? String.format(Locale.ROOT, "%+.3f", y.asDouble() - x.asDouble()) : "";
            out.append("| ").append(k).append(" | ").append(fmt(x)).append(" | ").append(fmt(y)).append(" | ").append(d).append(" |\n");
        }
        Map<String, String> fa = firstRepeat(a), fb = firstRepeat(b);
        List<String> differ = fa.keySet().stream().filter(fb::containsKey).filter(k -> !fa.get(k).equals(fb.get(k))).toList();
        out.append("\nDocuments in both: ").append(fa.keySet().stream().filter(fb::containsKey).count())
            .append("; raw output differs (repeat 1): ").append(differ.isEmpty() ? "none" : String.join(", ", differ)).append('\n');
        return out.toString();
    }

    private static String fmt(JsonNode n) {
        return n.isNumber() ? String.format(Locale.ROOT, "%.3f", n.asDouble()) : "n/a";
    }

    private static Map<String, String> firstRepeat(Path run) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        for (String l : Files.readAllLines(run.resolve("results.jsonl"))) {
            JsonNode n = LINE.readTree(l);
            if (n.get("repeat").asInt() == 1) out.put(n.get("id").asText(), n.get("rawFingerprint").asText());
        }
        return out;
    }

    // ------------------------------------------------------------------ plumbing

    private static Map<String, String> args(String[] argv) {
        Map<String, String> a = new HashMap<>();
        int positional = 0;
        for (int i = 0; i < argv.length; i++) {
            if (argv[i].startsWith("--")) a.put(argv[i].substring(2), i + 1 < argv.length ? argv[++i] : "");
            else if (positional++ == 0) a.put("_command", argv[i]);
            else a.put("_" + (positional - 1), argv[i]);
        }
        return a;
    }

    /** Read-only database connection from the environment, falling back to the repository's .env file. */
    static Connection connect() throws Exception {
        Map<String, String> env = new HashMap<>();
        Path dotenv = Path.of(".env");
        if (Files.exists(dotenv)) {
            for (String l : Files.readAllLines(dotenv)) {
                int eq = l.indexOf('=');
                if (!l.isBlank() && !l.startsWith("#") && eq > 0) env.put(l.substring(0, eq).trim(), l.substring(eq + 1).trim());
            }
        }
        env.putAll(System.getenv());
        String url = "jdbc:postgresql://" + env.getOrDefault("DB_HOST", "localhost") + ":" + env.getOrDefault("DB_PORT", "5432") + "/"
            + env.getOrDefault("DB_NAME", "zenith");
        return BenchmarkGold.readOnlyConnection(url, env.getOrDefault("DB_USER", "zenith"), env.get("DB_PASSWORD"));
    }

    private static String gitCommit() {
        try {
            Process p = new ProcessBuilder("git", "rev-parse", "HEAD").redirectErrorStream(true).start();
            String head = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            Process d = new ProcessBuilder("git", "status", "--porcelain", "--untracked-files=no").redirectErrorStream(true).start();
            boolean dirty = !new String(d.getInputStream().readAllBytes(), StandardCharsets.UTF_8).isBlank();
            return head + (dirty ? "+uncommitted" : "");
        } catch (IOException e) {
            return "unknown";
        }
    }
}
