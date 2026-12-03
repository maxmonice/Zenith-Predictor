package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zenith.research.extraction.BenchmarkGold.Dataset;
import com.zenith.research.extraction.ExtractionBenchmarkTest.Scripted;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;

import static com.zenith.research.extraction.ExtractionBenchmark.JSON;
import static com.zenith.research.extraction.ExtractionBenchmark.LINE;
import static com.zenith.research.extraction.ExtractionBenchmarkTest.CLOCK;
import static com.zenith.research.extraction.ExtractionBenchmarkTest.SYNTHETIC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Step 0 replay: a stored run (scripted model, synthetic set) is re-validated from its files alone. It must reproduce
 * every document and item, be byte-for-byte deterministic, leave the source run, prompts, schemas and gold files
 * untouched, never need a database or a model, and report every item whose decision differs.
 */
class ExtractionReplayTest {

    @TempDir Path tmp;

    /** Only the synthetic set exists here: any attempt to load the gold set (the database) fails the test. */
    static final Function<String, Dataset> NO_DATABASE = name -> {
        if (name.equals("synthetic")) return SYNTHETIC;
        throw new AssertionError("the replay asked for dataset " + name + "; only synthetic is available, no database");
    };

    /** Two repeats with every outcome: valid answers, invalid JSON, a failed call, a wrong shape and a rejected claim. */
    Path storedRun() throws Exception {
        Scripted model = new Scripted((d, chunk) -> switch (d.id()) {
            case "syn-01" -> "this is not json";
            case "syn-02" -> throw new IllegalStateException("ollama /api/chat HTTP 500");
            case "syn-03" -> "{\"unexpected\": true}";
            case "syn-04" -> "{\"claims\":[" + ExtractionChunkTest.claim("Invented", "This sentence is not in the document at all.")
                + "],\"sentiment\":[],\"ambiguous_coins\":[]}";
            default -> ExtractionBenchmarkTest.perfect(d, chunk);
        });
        return ExtractionBenchmark.run(SYNTHETIC, model, 2, CLOCK, tmp.resolve("runs"), "source-commit");
    }

    @Test
    void theReplayReproducesEveryDocumentItemAndMetricOfTheStoredRun() throws Exception {
        Path run = storedRun();

        ExtractionReplay.Outcome o = ExtractionReplay.replay(run, tmp.resolve("replays"), NO_DATABASE, "replay-commit");

        assertThat(o.reproduced()).as(o.summary()).isTrue();
        assertThat(o.documents()).isEqualTo(60);
        assertThat(o.discrepancies()).isZero();
        assertThat(o.changedItems()).isZero();
        assertThat(o.dir()).isEqualTo(tmp.resolve("replays").resolve(run.getFileName()).toAbsolutePath().normalize());
        JsonNode rep = JSON.readTree(o.dir().resolve("reproduction.json").toFile());
        assertThat(rep.get("documentsIdentical").asInt()).isEqualTo(60);
        assertThat(rep.at("/items/storedRejected").asInt()).isEqualTo(rep.at("/items/replayRejected").asInt()).isGreaterThan(0);
        assertThat(rep.at("/informational/scoreKeysDiffering").size()).isZero();
        assertThat(rep.at("/informational/rawFingerprintDiffers").asInt()).isZero();
        // Every stored call was served from the file: 30 documents x 2 repeats, the failed call included.
        int storedCalls = Files.readAllLines(run.resolve("results.jsonl")).stream().mapToInt(l -> read(l).get("calls").size()).sum();
        assertThat(rep.get("callsServed").asInt()).isEqualTo(storedCalls);

        // Metrics are those of the stored run, because the scored output is the same.
        JsonNode a = JSON.readTree(run.resolve("summary.json").toFile()), b = JSON.readTree(o.dir().resolve("summary.json").toFile());
        assertThat(b.get("ratios")).isEqualTo(a.get("ratios"));
        assertThat(b.get("counts")).isEqualTo(a.get("counts"));
        assertThat(b.get("rejectionReasons")).isEqualTo(a.get("rejectionReasons"));
        JsonNode m = b.get("manifest");
        assertThat(m.at("/replay/sourceRunId").asText()).isEqualTo(run.getFileName().toString());
        assertThat(m.at("/replay/sourceValidatorVersion").asText()).isEqualTo(ExtractionValidator.VERSION);
        assertThat(m.get("validatorVersion").asText()).isEqualTo(ExtractionValidator.VERSION);
        assertThat(m.at("/model/digest").asText()).isEqualTo("sha256:abc");

        // Per-item records: identifiers, chunk offsets, decisions, reasons and located evidence.
        List<JsonNode> items = Files.readAllLines(o.dir().resolve("items.jsonl")).stream().map(ExtractionReplayTest::read).toList();
        assertThat(items).hasSize(o.items());
        JsonNode invented = items.stream().filter(x -> x.get("doc").asText().equals("syn-04") && x.get("repeat").asInt() == 2).findFirst().orElseThrow();
        assertThat(invented.get("kind").asText()).isEqualTo("claim");
        assertThat(invented.at("/stored/status").asText()).isEqualTo("REJECTED");
        assertThat(invented.at("/replay/reason").asText()).contains("evidence not found");
        assertThat(invented.get("run").asText()).isEqualTo(run.getFileName().toString());
        assertThat(invented.get("model").asText()).isEqualTo("fake:4b");
        assertThat(invented.has("chunkStart") && invented.has("chunkEnd") && invented.has("prompt")).isTrue();
        assertThat(items.stream().filter(x -> x.get("kind").asText().equals("call")).map(x -> x.at("/replay/reason").asText()))
            .containsOnly("call failed: IllegalStateException: ollama /api/chat HTTP 500");
        assertThat(items.stream().filter(x -> x.get("doc").asText().equals("syn-01")).map(x -> x.at("/replay/reason").asText()))
            .containsOnly("not valid JSON");
        JsonNode kept = items.stream().filter(x -> x.at("/replay/kept").asBoolean() && x.get("kind").asText().equals("claim")).findFirst().orElseThrow();
        JsonNode ev = kept.at("/replay/evidence/0");
        assertThat(ev.get("field").asText()).isIn("TITLE", "TEXT");
        assertThat(ev.get("end").asInt()).isGreaterThan(ev.get("start").asInt());
    }

    @Test
    void theReplayIsDeterministicByteForByte() throws Exception {
        Path run = storedRun();
        Path a = ExtractionReplay.replay(run, tmp.resolve("one"), NO_DATABASE, "c").dir();
        Path b = ExtractionReplay.replay(run, tmp.resolve("two"), NO_DATABASE, "c").dir();
        assertThat(ExtractionReplay.hashes(a)).isEqualTo(ExtractionReplay.hashes(b)).containsKeys("manifest.json", "results.jsonl",
            "summary.json", "summary.md", "items.jsonl", "reproduction.json", "reproduction.md");
    }

    @Test
    void theReplayLeavesTheSourceRunPromptsSchemasAndGoldFilesUntouched() throws Exception {
        Path run = storedRun();
        Path prompts = Path.of("src/main/resources/prompts"), eval = Path.of("src/test/resources/eval"), gold = Path.of("../local-eval/gold");
        Map<String, String> runBefore = ExtractionReplay.hashes(run), promptsBefore = ExtractionReplay.hashes(prompts),
            evalBefore = ExtractionReplay.hashes(eval);
        Map<String, String> goldBefore = Files.isDirectory(gold) ? ExtractionReplay.hashes(gold) : Map.of();
        // Read-only source files: any write attempt would fail the replay.
        try (var files = Files.list(run)) {
            files.forEach(f -> assertThat(f.toFile().setWritable(false)).isTrue());
        }
        try {
            ExtractionReplay.Outcome o = ExtractionReplay.replay(run, tmp.resolve("replays"), NO_DATABASE, "c");
            assertThat(o.reproduced()).isTrue();
            assertThat(JSON.readTree(o.dir().resolve("reproduction.json").toFile()).get("sourceFilesUnchanged").asBoolean()).isTrue();
        } finally {
            try (var files = Files.list(run)) {
                files.map(Path::toFile).forEach(f -> f.setWritable(true));
            }
        }
        assertThat(ExtractionReplay.hashes(run)).isEqualTo(runBefore);
        try (var siblings = Files.list(run.getParent())) {
            assertThat(siblings.toList()).containsExactly(run); // nothing new in the runs folder
        }
        assertThat(ExtractionReplay.hashes(prompts)).isEqualTo(promptsBefore);
        assertThat(ExtractionReplay.hashes(eval)).isEqualTo(evalBefore);
        if (Files.isDirectory(gold)) assertThat(ExtractionReplay.hashes(gold)).isEqualTo(goldBefore);
    }

    @Test
    void aStoredDecisionTheValidatorWouldNotMakeIsReportedItemByItem() throws Exception {
        Path run = storedRun();
        // Tamper with a copy: the stored run claims syn-04's claim was rejected for another reason, and drops an accepted claim.
        Path copy = Files.createDirectories(tmp.resolve("tampered").resolve(run.getFileName()));
        Files.copy(run.resolve("manifest.json"), copy.resolve("manifest.json"));
        List<String> out = new ArrayList<>();
        String droppedFrom = null;
        for (String l : Files.readAllLines(run.resolve("results.jsonl"))) {
            ObjectNode n = (ObjectNode) read(l);
            if (n.get("id").asText().equals("syn-04") && n.get("repeat").asInt() == 1) {
                ((ObjectNode) n.withArray("rejected").get(0)).put("reason", "chunk 0: some other reason");
            }
            if (droppedFrom == null && n.get("repeat").asInt() == 1 && n.at("/accepted/claims").size() > 0) {
                ((ArrayNode) n.at("/accepted/claims")).remove(0);
                droppedFrom = n.get("id").asText();
            }
            out.add(LINE.writeValueAsString(n));
        }
        Files.write(copy.resolve("results.jsonl"), out, StandardCharsets.UTF_8);

        ExtractionReplay.Outcome o = ExtractionReplay.replay(copy, tmp.resolve("replays"), NO_DATABASE, "c");

        assertThat(o.reproduced()).isFalse();
        assertThat(o.discrepancies()).isEqualTo(2);
        assertThat(o.changedItems()).isEqualTo(1);
        JsonNode rep = JSON.readTree(o.dir().resolve("reproduction.json").toFile());
        JsonNode item = rep.get("changedItems").get(0);
        assertThat(item.get("doc").asText()).isEqualTo("syn-04");
        assertThat(item.at("/stored/reason").asText()).isEqualTo("some other reason");
        assertThat(item.at("/replay/reason").asText()).contains("evidence not found");
        String dropped = droppedFrom;
        JsonNode d = java.util.stream.StreamSupport.stream(rep.get("discrepancies").spliterator(), false)
            .filter(x -> x.get("id").asText().equals(dropped)).findFirst().orElseThrow();
        assertThat(d.get("fields").toString()).contains("accepted");
        assertThat(d.at("/acceptedOnlyReplay/claims").size()).isEqualTo(1);
        assertThat(Files.readString(o.dir().resolve("reproduction.md"))).contains("Reproduced: NO").contains("some other reason");
    }

    @Test
    void aRunStoredUnderValidatorTwoIsReportedItemByItemWhenS1AcceptsAnItemItRejected() throws Exception {
        SyntheticDataset.Doc target = SyntheticDataset.load().stream().filter(d -> d.perfectAnswer().withArray("claims").size() > 0).findFirst().orElseThrow();
        // The model wraps one claim's evidence in quotation marks: validator 3 repairs it (Q); validator 2 rejected it.
        Scripted model = new Scripted((d, chunk) -> {
            String answer = ExtractionBenchmarkTest.perfect(d, chunk);
            if (!d.id().equals(target.id())) return answer;
            ObjectNode a = (ObjectNode) LINE.readTree(answer);
            ObjectNode first = (ObjectNode) a.withArray("claims").get(0);
            first.put("evidence", "\"" + first.get("evidence").asText() + "\"");
            return a.toString();
        });
        Path v3run = ExtractionBenchmark.run(SYNTHETIC, model, 1, CLOCK, tmp.resolve("v3"), "c");
        // Make the stored run look like validator 2 made it: no 'match' keys, that claim rejected instead of accepted.
        Path v2run = Files.createDirectories(tmp.resolve("runs").resolve(v3run.getFileName()));
        Files.copy(v3run.resolve("manifest.json"), v2run.resolve("manifest.json"));
        List<String> out = new ArrayList<>();
        for (String l : Files.readAllLines(v3run.resolve("results.jsonl"))) {
            ObjectNode n = (ObjectNode) read(l);
            if (n.get("id").asText().equals(target.id())) {
                ((ArrayNode) n.at("/accepted/claims")).remove(0);
                ObjectNode rej = n.withArray("rejected").addObject();
                rej.put("kind", "claim").put("index", 0).put("reason", "chunk 0: evidence not found in the title or in the chunk the model was given");
                rej.putNull("item");
            }
            n.get("accepted").findParents("match").forEach(p -> ((ObjectNode) p).remove("match"));
            out.add(LINE.writeValueAsString(n));
        }
        Files.write(v2run.resolve("results.jsonl"), out, StandardCharsets.UTF_8);

        ExtractionReplay.Outcome o = ExtractionReplay.replay(v2run, tmp.resolve("replays"), NO_DATABASE, "c");

        JsonNode rep = JSON.readTree(o.dir().resolve("reproduction.json").toFile());
        assertThat(rep.get("evidenceRules").asText()).isEqualTo(ExtractionValidator.EVIDENCE_RULES);
        assertThat(rep.at("/transitions").toString()).isEqualTo("{\"REJECTED->PASSED\":1}");
        assertThat(rep.at("/newlyAcceptedEvidenceByRepair").toString()).isEqualTo("{\"NORMALIZED:U+Q\":1}");
        assertThat(rep.at("/items/storedAcceptedMissingFromReplay").asInt()).isZero(); // monotonic: nothing accepted before was lost
        assertThat(rep.at("/passedItemEvidenceByMatch/EXACT").asInt()).isGreaterThan(0);
        assertThat(rep.at("/passedItemEvidenceByMatch/NORMALIZED").asInt()).isEqualTo(1);
        assertThat(rep.get("changedItems")).hasSize(1);
        JsonNode item = rep.at("/changedItems/0");
        assertThat(item.get("doc").asText()).isEqualTo(target.id());
        JsonNode ev = item.at("/replay/evidence/0");
        assertThat(ev.get("match").asText()).isEqualTo("NORMALIZED:U+Q");
        assertThat(ev.get("modelText").asText()).startsWith("\"").endsWith("\""); // the model's own string, unchanged
        String source = ev.get("field").asText().equals("TITLE") ? target.title() : target.text();
        assertThat(source.substring(ev.get("start").asInt(), ev.get("end").asInt())).isEqualTo(ev.get("sourceText").asText())
            .isEqualTo(ev.get("modelText").asText().substring(1, ev.get("modelText").asText().length() - 1));
        // The replay's results.jsonl keeps the model's raw answer byte-for-byte.
        assertThat(Files.readAllLines(o.dir().resolve("results.jsonl")).stream().map(l -> read(l).get("calls").get(0).get("content")).toList())
            .isEqualTo(Files.readAllLines(v2run.resolve("results.jsonl")).stream().map(l -> read(l).get("calls").get(0).get("content")).toList());
    }

    @Test
    void theReplayRefusesToWriteIntoTheRunsFolderOrToUseADifferentDataset() throws Exception {
        Path run = storedRun();
        assertThatThrownBy(() -> ExtractionReplay.replay(run, run.getParent(), NO_DATABASE, "c")).hasMessageContaining("outside the runs folder");
        assertThatThrownBy(() -> ExtractionReplay.replay(run, run.resolve("replay"), NO_DATABASE, "c")).hasMessageContaining("outside the runs folder");
        Dataset other = new Dataset("synthetic", "synthetic-v2", "0".repeat(64), SYNTHETIC.cases(), List.of());
        assertThatThrownBy(() -> ExtractionReplay.replay(run, tmp.resolve("replays"), name -> other, "c"))
            .hasMessageContaining("would not reproduce");
        assertThat(new File(tmp.resolve("replays").toString())).doesNotExist();
    }

    private static JsonNode read(String l) {
        try {
            return LINE.readTree(l);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
