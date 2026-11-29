package com.zenith.research.extraction;

import com.zenith.TestcontainersConfig;
import com.zenith.research.ResearchAnalysis;
import com.zenith.research.extraction.ExtractionStore.ChunkResult;
import com.zenith.research.extraction.ExtractionStore.RunRecord;
import com.zenith.research.extraction.ExtractionValidator.Claim;
import com.zenith.research.extraction.ExtractionValidator.Evidence;
import com.zenith.research.extraction.ExtractionValidator.Strength;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

/**
 * Run lifecycle (M3.3a.1, audit finding 2): a failed or partial attempt never replaces an earlier successful active run,
 * the latest attempt is reported separately, promotion is transactional and guarded by the database.
 */
@SpringBootTest(properties = {"zenith.admin.username=admin", "zenith.admin.password=integration-test-password"})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Import(TestcontainersConfig.class)
class ExtractionLifecycleTest {

    static final String TEXT = "Alpha shipped version two. Beta reported record volume. Gamma paused deposits.";

    @MockitoSpyBean ExtractionStore store;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcClient db;
    @Autowired MockMvc mvc;

    long doc, other;
    Instant now = Instant.parse("2026-11-29T06:00:00Z");

    @BeforeEach
    void reset() {
        db.sql("update document set active_run_id = null, last_attempt_run_id = null").update();
        db.sql("truncate eval_label, coin_confirmation, claim_coin, claim, document_sentiment, extraction_run, document_coin, "
            + "document_sighting, document, event restart identity").update();
        doc = document("https://example.test/lifecycle", "Lifecycle story");
        other = document("https://example.test/other", "Other story");
        // Eligibility needs a candidate coin: a plain matcher link, as M3.2 would write it.
        long coin = db.sql("select id from coin where symbol = 'BTC' and name = 'Bitcoin'").query(Long.class).optional()
            .orElseGet(() -> db.sql("insert into coin (symbol, name) values ('BTC', 'Bitcoin') returning id").query(Long.class).single());
        db.sql("insert into document_coin (document_id, coin_id, status, method, in_title, field, span_start, evidence_span) "
            + "values (?, ?, 'LINKED', 'NAME', false, 'TEXT', 0, 'Alpha')").params(doc, coin).update();
    }

    private long document(String url, String title) {
        return db.sql("""
            insert into document (source_id, first_feed_id, url, canonical_url, canonical_url_hash, title, text, text_origin,
                published_at, published_at_basis, retrieved_at, content_hash, analysis_version)
            select s.id, f.id, :url, :url, encode(sha256(convert_to(:url, 'UTF8')), 'hex'), :title, :text, 'FEED', now(), 'PROVIDER', now(),
                   'x', :av
            from source s join feed f on f.source_id = s.id where s.name = 'CryptoSlate' returning id""")
            .param("url", url).param("title", title).param("text", TEXT).param("av", ResearchAnalysis.VERSION).query(Long.class).single();
    }

    private static Claim claim(String sentence) {
        int start = TEXT.indexOf(sentence);
        return new Claim(sentence, "FACT", "DEVELOPMENT", null, null, new Evidence("TEXT", start, start + sentence.length(), sentence, 0, false),
            Strength.SUPPORTED, "HIGH", Set.of());
    }

    private RunRecord run(long documentId, String status, List<Claim> claims) {
        return new RunRecord(documentId, 1, status, "fake", "sha256:x", "Q4", "0", Map.of("temperature", 0), "in", 1,
            List.of(new ChunkResult(0, 0, TEXT.length(), status.equals("FAILED") ? "CALL_FAILED" : "OK", claims.size(), 0, null)),
            1, 1, 1L, 1L, 1L, 3L, List.of(), List.of(), List.of(), status.equals("FAILED") ? "boom" : null, now, now, claims, List.of());
    }

    private ExtractionStore.Saved save(RunRecord r, Instant next) {
        return tx.execute(s -> store.save(r, next));
    }

    private ExtractionStore.Extraction extraction(long id) {
        return store.extraction(id, ResearchAnalysis.VERSION).orElseThrow();
    }

    private List<String> activeClaims(long id) {
        return extraction(id).claims().stream().map(ExtractionStore.ClaimView::text).toList();
    }

    @Test
    void successThenFailedReExtractionKeepsTheSuccessfulRunAndReportsTheFailureSeparately() throws Exception {
        var ok = save(run(doc, "OK", List.of(claim("Alpha shipped version two."))), null);
        var failed = save(run(doc, "FAILED", List.of()), now.plusSeconds(900));

        assertThat(ok.promoted()).isTrue();
        assertThat(failed.promoted()).isFalse();
        var e = extraction(doc);
        assertThat(e.state()).isEqualTo("COMPLETE");
        assertThat(e.activeRunId()).isEqualTo(ok.runId());
        assertThat(e.lastAttemptStatus()).isEqualTo("FAILED");
        assertThat(e.lastAttemptRunId()).isEqualTo(failed.runId());
        assertThat(activeClaims(doc)).containsExactly("Alpha shipped version two.");
        mvc.perform(get("/api/research/documents/" + doc).with(user("admin")))
            .andExpect(jsonPath("$.extraction.state").value("COMPLETE"))
            .andExpect(jsonPath("$.extraction.lastAttemptStatus").value("FAILED"))
            .andExpect(jsonPath("$.extraction.claims[0].text").value("Alpha shipped version two."))
            .andExpect(jsonPath("$.extraction.claims[0].runStatus").value("OK"));
        mvc.perform(get("/api/research/claims").param("from", "2000-01-01").with(user("admin")))
            .andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].text").value("Alpha shipped version two."));
    }

    @Test
    void successThenPartialReExtractionNeverReplacesTheSuccessfulRun() {
        var ok = save(run(doc, "OK", List.of(claim("Alpha shipped version two."))), null);
        var partial = save(run(doc, "PARTIAL", List.of(claim("Beta reported record volume."))), null);

        assertThat(partial.promoted()).isFalse();
        var e = extraction(doc);
        assertThat(e.state()).isEqualTo("COMPLETE");
        assertThat(e.activeRunId()).isEqualTo(ok.runId());
        assertThat(e.lastAttemptStatus()).isEqualTo("PARTIAL");
        assertThat(activeClaims(doc)).containsExactly("Alpha shipped version two.");
        // The partial run's claims are stored (history) but not read.
        assertThat(db.sql("select count(*) from claim where run_id = ?").param(partial.runId()).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void aFailedFirstExtractionLeavesNoResultAndIsDueAfterBackoff() {
        var failed = save(run(doc, "FAILED", List.of()), now.plusSeconds(900));

        var e = extraction(doc);
        assertThat(e.state()).isEqualTo("FAILED");
        assertThat(e.activeRunId()).isNull();
        assertThat(e.lastAttemptRunId()).isEqualTo(failed.runId());
        assertThat(e.consecutiveFailures()).isEqualTo(1);
        assertThat(e.claims()).isEmpty();
        assertThat(store.due(ResearchAnalysis.VERSION, now, 10)).doesNotContain(doc);
        assertThat(store.due(ResearchAnalysis.VERSION, now.plusSeconds(901), 10)).contains(doc);
    }

    @Test
    void aSuccessfulReExtractionReplacesAnOlderSuccessfulRunAndKeepsItsHistory() {
        var first = save(run(doc, "OK", List.of(claim("Alpha shipped version two."))), null);
        var second = save(run(doc, "OK", List.of(claim("Gamma paused deposits."))), null);

        assertThat(second.promoted()).isTrue();
        assertThat(extraction(doc).activeRunId()).isEqualTo(second.runId());
        assertThat(activeClaims(doc)).containsExactly("Gamma paused deposits.");
        assertThat(db.sql("select count(*) from claim where run_id = ?").param(first.runId()).query(Long.class).single()).isEqualTo(1);
        assertThat(store.due(ResearchAnalysis.VERSION, now.plusSeconds(99999), 10)).doesNotContain(doc); // has a result: only on request
    }

    @Test
    void aPartialRunIsActiveOnlyWithoutAnEarlierSuccessAndIsNeverPresentedAsComplete() throws Exception {
        var partial = save(run(doc, "PARTIAL", List.of(claim("Beta reported record volume."))), null);

        assertThat(partial.promoted()).isTrue();
        assertThat(extraction(doc).state()).isEqualTo("PARTIAL");
        mvc.perform(get("/api/research/claims").param("from", "2000-01-01").with(user("admin")))
            .andExpect(jsonPath("$[0].runStatus").value("PARTIAL"))
            .andExpect(jsonPath("$[0].extractionState").value("PARTIAL"));
        // A later partial may replace a partial; a later success replaces it.
        assertThat(save(run(doc, "PARTIAL", List.of(claim("Gamma paused deposits."))), null).promoted()).isTrue();
        assertThat(save(run(doc, "OK", List.of(claim("Alpha shipped version two."))), null).promoted()).isTrue();
        assertThat(extraction(doc).state()).isEqualTo("COMPLETE");
    }

    @Test
    void aFailureDuringPromotionRollsTheWholeAttemptBack() {
        var ok = save(run(doc, "OK", List.of(claim("Alpha shipped version two."))), null);
        long runsBefore = db.sql("select count(*) from extraction_run").query(Long.class).single();
        doThrow(new IllegalStateException("disk full")).when(store).promote(anyLong(), anyLong());

        assertThatThrownBy(() -> save(run(doc, "OK", List.of(claim("Gamma paused deposits."))), null)).hasMessage("disk full");

        assertThat(db.sql("select count(*) from extraction_run").query(Long.class).single()).isEqualTo(runsBefore);
        assertThat(db.sql("select count(*) from claim").query(Long.class).single()).isEqualTo(1);
        var e = extraction(doc);
        assertThat(e.activeRunId()).isEqualTo(ok.runId());
        assertThat(e.lastAttemptRunId()).isEqualTo(ok.runId()); // the failed attempt left no trace
        assertThat(activeClaims(doc)).containsExactly("Alpha shipped version two.");
    }

    @Test
    void theDatabaseRefusesAnActiveRunOfAnotherDocumentOrAnUnusableRun() {
        var otherRun = save(run(other, "OK", List.of()), null);
        var failed = save(run(doc, "FAILED", List.of()), null);

        assertThatThrownBy(() -> db.sql("update document set active_run_id = ? where id = ?").params(otherRun.runId(), doc).update())
            .hasMessageContaining("is not a usable run of document");
        assertThatThrownBy(() -> db.sql("update document set active_run_id = ? where id = ?").params(failed.runId(), doc).update())
            .hasMessageContaining("is not a usable run of document");
        assertThatThrownBy(() -> db.sql("update document set last_attempt_run_id = ? where id = ?").params(otherRun.runId(), doc).update())
            .hasMessageContaining("does not belong to document");
    }
}
