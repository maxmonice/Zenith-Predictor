package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.zenith.research.extraction.BenchmarkGold.Case;
import com.zenith.research.extraction.BenchmarkGold.Dataset;
import com.zenith.research.extraction.BenchmarkGold.ExpSentiment;
import com.zenith.research.extraction.BenchmarkScorer.Counts;
import com.zenith.research.extraction.BenchmarkScorer.PredSentiment;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.*;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Validates local-eval gold-v2 against gold-v1 through the real loader, and checks that the scorer still reproduces the stored
 * gold-v1 sentiment scores. It needs a DISPOSABLE copy of the database: set GOLD_VALIDATION_DB_PORT (and DB_PASSWORD) to a
 * throwaway Postgres loaded from a dump; it is skipped otherwise and refuses the default port 5432. Read-only.
 */
class GoldVersionsValidationTest {

    static final Path EVAL = Path.of("../local-eval");
    /** The decision record of gold-v2 (local-eval/s2-synthetic/gold-v2-decision-record.md), as data. */
    static final Set<String> REMOVED = Set.of("22", "29", "31", "40", "92", "93");
    static final Set<String> OPTIONAL = Set.of("38", "50", "95");
    static final Set<String> REQUIRED = Set.of("25", "26", "27", "30", "34", "45", "91");
    /** Runs whose stored per-document scores are reproduced: gold runs of both prompts and both models. */
    static final List<String> RUNS = List.of("replays/validator-4/20261130-090854-gold-qwen3.5_4b",
        "replays/validator-4/20261130-100322-gold-qwen3_4b-instruct-2507-q4_K_M", "replays-gate3/20261129-184819-gold-qwen3.5_4b",
        "replays-gate3/20261129-163325-gold-qwen3_4b-instruct-2507-q4_K_M");

    static Dataset load(String file) throws Exception {
        String port = System.getenv("GOLD_VALIDATION_DB_PORT");
        assumeTrue(port != null && !port.equals("5432"), "set GOLD_VALIDATION_DB_PORT to a disposable database (not 5432)");
        Path path = EVAL.resolve("gold").resolve(file);
        assumeTrue(Files.exists(path), path + " is not available");
        String url = "jdbc:postgresql://localhost:" + port + "/" + System.getenv().getOrDefault("DB_NAME", "zenith");
        try (Connection db = BenchmarkGold.readOnlyConnection(url, System.getenv().getOrDefault("DB_USER", "zenith"), System.getenv("DB_PASSWORD"))) {
            return BenchmarkGold.gold(path, db);
        }
    }

    static Map<String, Case> byId(Dataset d) {
        return d.cases().stream().collect(Collectors.toMap(Case::id, c -> c, (a, b) -> { throw new IllegalStateException("duplicate document " + a.id()); },
            LinkedHashMap::new));
    }

    @Test
    void gold2DiffersFromGold1ExactlyAsTheDecisionRecordSays() throws Exception {
        Dataset v1 = load("gold-v1.json"), v2 = load("gold-v2.json");
        assertThat(v1.skipped()).isEqualTo(v2.skipped());
        Map<String, Case> a = byId(v1), b = byId(v2);
        assertThat(b.keySet()).containsExactlyElementsOf(a.keySet());
        for (String id : a.keySet()) {
            Case x = a.get(id), y = b.get(id);
            assertThat(y.claims()).as("claims of " + id).isEqualTo(x.claims());
            assertThat(y.ambiguous()).isEqualTo(x.ambiguous());
            assertThat(y.input().sha256()).isEqualTo(x.input().sha256());
            Map<String, ExpSentiment> s1 = x.sentiment().stream().collect(Collectors.toMap(ExpSentiment::coin, s -> s));
            Map<String, ExpSentiment> s2 = y.sentiment().stream().collect(Collectors.toMap(ExpSentiment::coin, s -> s));
            assertThat(s2.size()).as("no duplicate coin rows in " + id).isEqualTo(y.sentiment().size());
            if (REMOVED.contains(id)) {
                assertThat(s1.keySet()).as("v1 coins of " + id).contains("BTC");
                assertThat(s2).as("v2 sentiment of removed " + id).doesNotContainKey("BTC");
            } else if (OPTIONAL.contains(id)) {
                assertThat(s2.get("BTC").optional()).as("optional " + id).isTrue();
                assertThat(s1.get("BTC").optional()).isFalse();
                assertThat(s2.get("BTC")).isEqualTo(new ExpSentiment("BTC", true, s1.get("BTC").tone(), s1.get("BTC").market(), s1.get("BTC").implication()));
            } else {
                assertThat(s2).as("unchanged sentiment of " + id).isEqualTo(s1);
            }
        }
        long required = b.values().stream().flatMap(c -> c.sentiment().stream().filter(s -> !s.optional()).map(s -> c.id())).count();
        assertThat(required).isEqualTo(REQUIRED.size());
        assertThat(a.values().stream().flatMap(c -> c.sentiment().stream()).filter(s -> !s.optional()).count()).isEqualTo(16);
        for (String id : REQUIRED) assertThat(b.get(id).sentiment().stream().filter(s -> !s.optional()).count()).isEqualTo(1);
    }

    @Test
    void scorerReproducesStoredGold1ScoresExactlyAndWritesGold2Rescoring() throws Exception {
        Dataset v1 = load("gold-v1.json"), v2 = load("gold-v2.json");
        Map<String, Case> c1 = byId(v1), c2 = byId(v2);
        StringBuilder tsv = new StringBuilder("run\tgold\texpected\temitted\tfully_correct\ttone_ok\tmarket_ok\timplication_ok\tcompared\trows_emitted\tunexpected_rows\n");
        for (String run : RUNS) {
            Counts total1 = new Counts(), total2 = new Counts();
            for (String line : Files.readAllLines(EVAL.resolve(run).resolve("results.jsonl"))) {
                JsonNode n = BenchmarkGold.JSON.readTree(line.replace("StoredFailure: ", ""));
                if (n.path("repeat").asInt() != 1) continue;
                String id = n.get("id").asText();
                Case g1 = c1.get(id);
                Map<Long, String> symbols = g1.candidates().stream().collect(Collectors.toMap(k -> k.coinId(), k -> k.symbol()));
                List<PredSentiment> preds = new ArrayList<>();
                for (JsonNode s : n.path("accepted").path("sentiment"))
                    preds.add(new PredSentiment(symbols.get(s.get("coinId").asLong()), s.path("tone").asText(null), s.path("market").asText(null),
                        s.path("implication").asText(null), true));
                Counts mine = BenchmarkScorer.sentiment("accepted.sentiment", g1, preds);
                Map<String, Long> stored = new TreeMap<>();
                n.path("scores").fields().forEachRemaining(e -> { if (e.getKey().startsWith("accepted.sentiment.")) stored.put(e.getKey(), e.getValue().asLong()); });
                Set<String> keys = new TreeSet<>(stored.keySet());
                keys.addAll(mine.keySet());
                for (String k : keys)
                    assertThat(mine.getOrDefault(k, 0L)).as(run + " doc " + id + " " + k).isEqualTo(stored.getOrDefault(k, 0L));
                total1.addAll(mine);
                total2.addAll(BenchmarkScorer.sentiment("accepted.sentiment", c2.get(id), preds));
            }
            for (var e : Map.of("gold-v1", total1, "gold-v2", total2).entrySet().stream().sorted(Map.Entry.comparingByKey()).toList()) {
                Counts t = e.getValue();
                String p = "accepted.sentiment.";
                tsv.append(run).append('\t').append(e.getKey());
                for (String k : List.of("expected", "emitted", "fully_correct", "tone_ok", "market_ok", "implication_ok", "compared", "rows_emitted", "unexpected_rows"))
                    tsv.append('\t').append(t.get(p + k, 0));
                tsv.append('\n');
            }
        }
        Path out = EVAL.resolve("gold-v2-eval/java-rescore.tsv");
        if (Files.isDirectory(out.getParent())) Files.writeString(out, tsv.toString());
    }
}
