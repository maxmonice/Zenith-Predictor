package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zenith.TestcontainersConfig;
import com.zenith.llm.LlmClient;
import com.zenith.research.ResearchAnalysis;
import com.zenith.research.extraction.ExtractionPrompt.DocumentInput;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The gold path of the M3.3b harness against a real database: read-only connection, approval gate, quarantine and stale
 * annotations, and a benchmark run that leaves every production table unchanged.
 */
@SpringBootTest(properties = {"zenith.admin.username=admin", "zenith.admin.password=integration-test-password"})
@Testcontainers(disabledWithoutDocker = true)
@Import(TestcontainersConfig.class)
class ExtractionBenchmarkGoldTest {

    static final String TEXT = "Alpha shipped version two on Monday. Beta reported record volume.";

    @Autowired JdbcClient db;
    @Autowired PostgreSQLContainer<?> postgres;
    @TempDir Path tmp;

    long doc, quarantined;
    java.util.List<String[]> terms;

    @BeforeEach
    void reset() {
        terms = db.sql("select name, terms_status from source").query((rs, i) -> new String[]{rs.getString(1), rs.getString(2)}).list();
        db.sql("update document set active_run_id = null, last_attempt_run_id = null").update();
        db.sql("truncate eval_label, coin_confirmation, claim_coin, claim, document_sentiment, extraction_run, document_coin, "
            + "document_sighting, document, event restart identity").update();
        db.sql("update source set terms_status = 'PERMITTED' where name = 'CryptoSlate'").update();
        doc = document("CryptoSlate", "https://example.test/gold");
        long btc = db.sql("select id from coin where symbol = 'BTC' and name = 'Bitcoin'").query(Long.class).optional()
            .orElseGet(() -> db.sql("insert into coin (symbol, name) values ('BTC', 'Bitcoin') returning id").query(Long.class).single());
        db.sql("insert into document_coin (document_id, coin_id, status, method, in_title, field, span_start, evidence_span) "
            + "values (?, ?, 'LINKED', 'NAME', true, 'TITLE', 0, 'Bitcoin')").params(doc, btc).update();
        String other = db.sql("select name from source where name <> 'CryptoSlate' and exists (select 1 from feed f where f.source_id = source.id) "
            + "order by id limit 1").query(String.class).single();
        quarantined = document(other, "https://example.test/quarantined");
        db.sql("update source set terms_status = 'PROHIBITED' where name = ?").param(other).update();
    }

    /** The Spring context (and its database) is shared with other test classes: put the terms back. */
    @org.junit.jupiter.api.AfterEach
    void restoreTerms() {
        terms.forEach(t -> db.sql("update source set terms_status = ? where name = ?").params(t[1], t[0]).update());
    }

    private long document(String source, String url) {
        return db.sql("""
            insert into document (source_id, first_feed_id, url, canonical_url, canonical_url_hash, title, text, text_origin,
                published_at, published_at_basis, retrieved_at, content_hash, analysis_version)
            select s.id, f.id, :url, :url, encode(sha256(convert_to(:url, 'UTF8')), 'hex'), 'Bitcoin notes', :text, 'FEED', now(),
                   'PROVIDER', now(), 'x', :av
            from source s join feed f on f.source_id = s.id where s.name = :source limit 1 returning id""")
            .param("url", url).param("text", TEXT).param("source", source).param("av", ResearchAnalysis.VERSION).query(Long.class).single();
    }

    private Connection readOnly() throws SQLException {
        return BenchmarkGold.readOnlyConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    /** A one-document gold file in the gold-v1 format. */
    private Path gold(String status, String docReview, String claimReview, long id, String inputSha) throws Exception {
        ObjectNode root = BenchmarkGold.JSON.createObjectNode().put("version", "gold-test").put("status", status);
        ObjectNode d = root.putArray("documents").addObject().put("id", id).put("inputSha256", inputSha).put("exhaustive", true)
            .put("selection", "test").put("review", docReview);
        d.putNull("reviewNotes");
        ObjectNode c = d.putArray("claims").addObject().put("id", id + "-c1").put("text", "Alpha shipped version two")
            .put("priority", "CORE").put("review", claimReview);
        c.putObject("evidence").put("field", "TEXT").put("start", 0).put("end", 36);
        c.putArray("types").add("ANNOUNCEMENT").add("FACT");
        c.putArray("categories").add("DEVELOPMENT");
        c.putArray("coins");
        c.putArray("coinsOptional").add("BTC");
        ArrayNode s = d.putArray("sentiment");
        ObjectNode row = s.addObject().put("id", id + "-s1").put("coin", "BTC").put("optional", false).put("review", claimReview);
        row.putArray("tone").add("POSITIVE");
        row.putArray("market").add("NONE_REPORTED");
        row.putArray("implication").add("POSITIVE");
        row.putObject("toneEvidence").put("field", "TEXT").put("start", 0).put("end", 36);
        row.putNull("marketEvidence");
        row.putObject("implicationEvidence").put("field", "TEXT").put("start", 0).put("end", 36);
        d.putArray("ambiguous");
        Path p = tmp.resolve("gold-" + status + "-" + id + ".json");
        BenchmarkGold.JSON.writeValue(p.toFile(), root);
        return p;
    }

    private String sha(long id) throws SQLException {
        try (Connection c = readOnly()) {
            return BenchmarkGold.input(c, id).map(DocumentInput::sha256).orElse("none");
        }
    }

    @Test
    void theBenchmarkConnectionCannotWrite() throws Exception {
        try (Connection c = readOnly(); var s = c.createStatement()) {
            assertThatThrownBy(() -> s.execute("update document set title = 'changed'")).hasMessageContaining("read-only");
            assertThatThrownBy(() -> s.execute("insert into extraction_run (document_id) values (1)")).hasMessageContaining("read-only");
        }
        assertThat(db.sql("select count(*) from document where title = 'changed'").query(Long.class).single()).isZero();
    }

    @Test
    void aGoldSetThatIsNotApprovedIsRefused() throws Exception {
        Path draft = gold("DRAFT_AWAITING_REVIEW", "PROPOSED", "PROPOSED", doc, sha(doc));
        try (Connection c = readOnly()) {
            assertThatThrownBy(() -> BenchmarkGold.gold(draft, c)).hasMessageContaining("must be reviewed and set to APPROVED");
        }
    }

    @Test
    void quarantinedStaleAndUnreviewedDocumentsAreSkippedAndUncertainItemsRefused() throws Exception {
        try (Connection c = readOnly()) {
            assertThat(BenchmarkGold.gold(gold("APPROVED", "ACCEPTED", "PROPOSED", quarantined, "whatever"), c).skipped())
                .singleElement().asString().contains("quarantined");
            assertThat(BenchmarkGold.gold(gold("APPROVED", "ACCEPTED", "PROPOSED", doc, "stale"), c).skipped())
                .singleElement().asString().contains("changed since it was annotated");
            assertThat(BenchmarkGold.gold(gold("APPROVED", "PROPOSED", "PROPOSED", doc, sha(doc)), c).cases()).isEmpty();
            Path uncertain = gold("APPROVED", "ACCEPTED", "UNCERTAIN", doc, sha(doc));
            assertThatThrownBy(() -> BenchmarkGold.gold(uncertain, c)).hasMessageContaining("UNCERTAIN");
            Path proposed = gold("APPROVED", "ACCEPTED", "PROPOSED", doc, sha(doc));
            assertThatThrownBy(() -> BenchmarkGold.gold(proposed, c)).hasMessageContaining("is still PROPOSED");
            var ds = BenchmarkGold.gold(gold("APPROVED", "ACCEPTED", "ACCEPTED", doc, sha(doc)), c);
            assertThat(ds.cases()).singleElement().satisfies(k -> {
                assertThat(k.candidates()).extracting(ExtractionValidator.Candidate::symbol).containsExactly("BTC");
                assertThat(k.claims()).singleElement().satisfies(x -> assertThat(x.coinsOptional()).containsExactly("BTC"));
            });
        }
    }

    @Test
    void rejectedItemsAreNotExpectedAndRelevanceIsLoaded() throws Exception {
        Path g = gold("APPROVED", "ACCEPTED", "REJECTED", doc, sha(doc));
        var root = (com.fasterxml.jackson.databind.node.ObjectNode) BenchmarkGold.JSON.readTree(g.toFile());
        ((com.fasterxml.jackson.databind.node.ObjectNode) root.get("documents").get(0)).put("relevance", "NONE");
        BenchmarkGold.JSON.writeValue(g.toFile(), root);
        try (Connection c = readOnly()) {
            var k = BenchmarkGold.gold(g, c).cases().get(0);
            assertThat(k.claims()).isEmpty();
            assertThat(k.sentiment()).isEmpty();
            assertThat(k.relevance()).isEqualTo("NONE");
            assertThat(k.segment()).isEqualTo("none");
        }
    }

    @Test
    void aGoldBenchmarkRunLeavesEveryProductionTableUnchanged() throws Exception {
        String snapshot = """
            select (select count(*) from extraction_run) || '|' || (select count(*) from claim) || '|' || (select count(*) from document_sentiment)
                || '|' || (select count(*) from coin_confirmation) || '|' || (select count(*) from job_run) || '|'
                || (select md5(string_agg(id || ':' || title || ':' || coalesce(active_run_id::text, '-') || ':'
                    || coalesce(last_attempt_status, '-') || ':' || extraction_attempts, ',' order by id)) from document)
                || '|' || (select md5(string_agg(document_id || ':' || status || ':' || method, ',' order by document_id)) from document_coin)""";
        String before = db.sql(snapshot).query(String.class).single();
        LlmClient model = new LlmClient() {
            public ModelInfo model() { return ExtractionBenchmarkTest.MODEL; }
            public LlmResult complete(LlmRequest r) {
                return new LlmResult("{\"claims\":[" + ExtractionChunkTest.claim("Alpha shipped version two", "Alpha shipped version two on Monday.")
                    + "],\"sentiment\":[],\"ambiguous_coins\":[]}", ExtractionBenchmarkTest.MODEL, 1, 1, 0L, 1L, 1L, 2L);
            }
        };
        BenchmarkGold.Dataset ds;
        try (Connection c = readOnly()) {
            ds = BenchmarkGold.gold(gold("APPROVED", "ACCEPTED", "ACCEPTED", doc, sha(doc)), c);
        }

        Path run = ExtractionBenchmark.run(ds, model, 2, Clock.fixed(Instant.parse("2026-11-29T09:00:00Z"), ZoneOffset.UTC), tmp.resolve("runs"), "x");

        assertThat(db.sql(snapshot).query(String.class).single()).isEqualTo(before);
        var r = ExtractionBenchmark.JSON.readTree(run.resolve("summary.json").toFile()).get("ratios");
        assertThat(r.get("accepted.claims.recall_core").asDouble()).isEqualTo(1.0);
        assertThat(r.get("accepted.claims.coin_accuracy").asDouble()).isEqualTo(1.0);
        assertThat(r.get("accepted.sentiment.emitted_coverage").asDouble()).isZero(); // the model gave none
    }
}
