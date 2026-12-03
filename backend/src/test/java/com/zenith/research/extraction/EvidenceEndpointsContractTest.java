package com.zenith.research.extraction;

import com.zenith.TestcontainersConfig;
import com.zenith.llm.LlmClient;
import com.zenith.llm.LlmClient.ModelInfo;
import com.zenith.llm.LlmUnavailableException;
import com.zenith.research.ResearchAnalysis;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.hamcrest.Matchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A13: pins the JSON the frontend (frontend/src/api/extraction.ts) reads from the evidence endpoints. Fixture rows are
 * synthetic ('test-fixture'), inserted into this class's own disposable Testcontainers database.
 *
 * Known frontend/backend gap pinned here: GET /documents/{id} nests the document detail as {@code document: {id, ...}}
 * (JsonUnwrapped unwraps the DocumentDetail record, whose own field is {@code document}), so there is NO top-level
 * {@code id}, which DocumentExtractionResponse.id expects. Also, {@code extraction} is never null for an existing
 * document: an unextracted one gets state NOT_ELIGIBLE/PENDING with empty lists.
 */
@SpringBootTest(properties = {"zenith.admin.username=admin", "zenith.admin.password=integration-test-password"})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Import(TestcontainersConfig.class)
class EvidenceEndpointsContractTest {

    static final String TITLE = "Fixture: validator client goes live";
    static final String QUOTE = "went live on mainnet";

    @MockitoBean LlmClient llm;
    @Autowired JdbcClient db;
    @Autowired MockMvc mvc;

    long docWithRun, docPlain, run, coin;

    @BeforeEach
    void clean() {
        db.sql("update document set active_run_id = null, last_attempt_run_id = null").update();
        db.sql("truncate eval_label, coin_confirmation, claim_coin, claim, document_sentiment, extraction_run, document_coin, "
            + "document_sighting, document, event restart identity").update();
    }

    /** Synthetic rows only: source 'test-fixture', one plain document and one with an OK run, one claim, one sentiment row. */
    private void fixtures() {
        db.sql("insert into source (name, type, terms_status) values ('test-fixture', 'NEWS', 'PERMITTED') on conflict (name) do nothing").update();
        long src = db.sql("select id from source where name = 'test-fixture'").query(Long.class).single();
        long feed = db.sql("insert into feed (source_id, kind, url) values (?, 'RSS', 'https://test-fixture.invalid/' || md5(random()::text)) returning id")
            .param(src).query(Long.class).single();
        coin = db.sql("insert into coin (symbol, name) values ('FIX', 'Fixture Coin') returning id").query(Long.class).single();
        docWithRun = doc(src, feed, "https://test-fixture.invalid/a", TITLE, "The validator " + QUOTE + " on Tuesday.");
        docPlain = doc(src, feed, "https://test-fixture.invalid/b", "Fixture: plain document", "Nothing extracted here.");
        run = db.sql("""
            insert into extraction_run (document_id, attempt, status, model, model_digest, prompt_version, prompt_sha256, schema_version,
                validator_version, options, input_sha256, chunks, rejected_items, started_at, finished_at, total_ms)
            values (?, 1, 'OK', 'test-fixture-model', 'sha256:fixture', 'p-fixture', 'x', 's-fixture', 'v-fixture', '{}'::jsonb, 'x', 1,
                '[{"item":"x","reason":"no evidence"}]'::jsonb, now(), now(), 42) returning id""").param(docWithRun).query(Long.class).single();
        long claim = db.sql("""
            insert into claim (run_id, document_id, ordinal, text, claim_type, category, field, span_start, span_end, evidence_span,
                evidence_strength, model_confidence, chunk_index)
            values (?, ?, 0, 'The validator went live.', 'ANNOUNCEMENT', 'DEVELOPMENT', 'TEXT', 14, 34, ?, 'STRONG', 'HIGH', 0) returning id""")
            .params(run, docWithRun, QUOTE).query(Long.class).single();
        db.sql("insert into claim_coin (claim_id, coin_id) values (?, ?)").params(claim, coin).update();
        db.sql("""
            insert into document_sentiment (run_id, document_id, coin_id, article_tone, market_sentiment_reported, implication, chunk_index,
                tone_field, tone_start, tone_end, tone_evidence, tone_strength,
                implication_field, implication_start, implication_end, implication_evidence, implication_strength)
            values (?, ?, ?, 'POSITIVE', 'NONE_REPORTED', 'POSITIVE', 0, 'TEXT', 14, 34, ?, 'STRONG', 'TEXT', 14, 34, ?, 'SUPPORTED')""")
            .params(run, docWithRun, coin, QUOTE, QUOTE).update();
        db.sql("update document set active_run_id = ?, last_attempt_status = 'OK', last_attempt_at = now(), last_attempt_run_id = ? where id = ?")
            .params(run, run, docWithRun).update();
    }

    private long doc(long src, long feed, String url, String title, String text) {
        return db.sql("""
            insert into document (source_id, first_feed_id, url, canonical_url, canonical_url_hash, title, text, text_origin, published_at,
                published_at_basis, retrieved_at, content_hash, analysis_version)
            values (?, ?, ?, ?, encode(sha256(convert_to(?, 'UTF8')), 'hex'), ?, ?, 'FEED', now() - interval '1 hour', 'PROVIDER', now(), 'x', ?)
            returning id""").params(src, feed, url, url, url, title, text, ResearchAnalysis.VERSION).query(Long.class).single();
    }

    // ------------------------------------------------------------------ unauthenticated

    @Test
    void unauthenticatedIs401() throws Exception {
        for (String path : new String[]{"/api/research/extraction/status", "/api/research/claims", "/api/research/runs/1", "/api/research/documents/1"}) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
        }
    }

    // ------------------------------------------------------------------ empty tables

    @Test
    void statusEmptyShapeModelReachable() throws Exception {
        when(llm.model()).thenReturn(new ModelInfo("m:1", "sha256:d", "Q4", "0.1"));
        mvc.perform(get("/api/research/extraction/status").with(user("admin")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.provider").isString())
            .andExpect(jsonPath("$.modelReachable").value(true))
            .andExpect(jsonPath("$.model.name").value("m:1"))
            .andExpect(jsonPath("$.model.digest").value("sha256:d"))
            .andExpect(jsonPath("$.model.quantization").value("Q4"))
            .andExpect(jsonPath("$.model.runtimeVersion").value("0.1"))
            .andExpect(jsonPath("$.modelMessage").value(nullValue()))
            .andExpect(jsonPath("$.promptVersion").isString())
            .andExpect(jsonPath("$.schemaVersion").isString())
            .andExpect(jsonPath("$.validatorVersion").isString())
            .andExpect(jsonPath("$.queue.due").value(0))
            .andExpect(jsonPath("$.queue.states").isMap())
            .andExpect(jsonPath("$.queue.runs").value(0))
            .andExpect(jsonPath("$.queue.rejectedItems").value(0))
            .andExpect(jsonPath("$.queue.acceptedClaims").value(0))
            .andExpect(jsonPath("$.queue.runStatuses").isMap())
            .andExpect(jsonPath("$.queue.stale.activeRuns").value(0))
            .andExpect(jsonPath("$.queue.stale.byValidator").value(0))
            .andExpect(jsonPath("$.queue.stale.byPromptOrSchema").value(0))
            .andExpect(jsonPath("$.queue.stale.revalidatable").value(0));
    }

    @Test
    void statusModelUnreachable() throws Exception {
        when(llm.model()).thenThrow(new LlmUnavailableException("model not running"));
        mvc.perform(get("/api/research/extraction/status").with(user("admin")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.modelReachable").value(false))
            .andExpect(jsonPath("$.model").value(nullValue()))
            .andExpect(jsonPath("$.modelMessage").value("model not running"));
    }

    @Test
    void claimsEmptyIsEmptyArrayAndBadFiltersAre400() throws Exception {
        mvc.perform(get("/api/research/claims").with(user("admin"))).andExpect(status().isOk()).andExpect(jsonPath("$").isArray())
            .andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/research/claims").param("category", "NOPE").with(user("admin"))).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("Unknown category NOPE"));
        mvc.perform(get("/api/research/claims").param("type", "NOPE").with(user("admin"))).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("Unknown claim type NOPE"));
    }

    @Test
    void unknownRunAndDocumentAre404() throws Exception {
        mvc.perform(get("/api/research/runs/999999").with(user("admin"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/research/documents/999999").with(user("admin"))).andExpect(status().isNotFound());
    }

    // ------------------------------------------------------------------ document without extraction

    @Test
    void documentWithoutExtractionHasNotEligibleStateAndEmptyLists() throws Exception {
        fixtures();
        mvc.perform(get("/api/research/documents/" + docPlain).with(user("admin")))
            .andExpect(status().isOk())
            // GAP: frontend DocumentExtractionResponse.id expects a top-level id; the document is nested under `document`.
            .andExpect(jsonPath("$.id").doesNotExist())
            .andExpect(jsonPath("$.document.id").value(docPlain))
            .andExpect(jsonPath("$.text").isString())
            .andExpect(jsonPath("$.sightings").isArray())
            .andExpect(jsonPath("$.coins").isArray())
            .andExpect(jsonPath("$.analysisVersion").value(ResearchAnalysis.VERSION))
            // extraction is an object (never JSON null for an existing document), in the NOT_ELIGIBLE state (no coin link, not a regulator).
            .andExpect(jsonPath("$.extraction.state").value("NOT_ELIGIBLE"))
            .andExpect(jsonPath("$.extraction.activeRunId").value(nullValue()))
            .andExpect(jsonPath("$.extraction.activeRunStatus").value(nullValue()))
            .andExpect(jsonPath("$.extraction.activeRunRejected").value(nullValue()))
            .andExpect(jsonPath("$.extraction.lastAttemptStatus").value(nullValue()))
            .andExpect(jsonPath("$.extraction.lastAttemptAt").value(nullValue()))
            .andExpect(jsonPath("$.extraction.lastAttemptRunId").value(nullValue()))
            .andExpect(jsonPath("$.extraction.consecutiveFailures").value(0))
            .andExpect(jsonPath("$.extraction.nextAttemptAt").value(nullValue()))
            .andExpect(jsonPath("$.extraction.claims", hasSize(0)))
            .andExpect(jsonPath("$.extraction.sentiment", hasSize(0)))
            .andExpect(jsonPath("$.extraction.coinDecisions", hasSize(0)))
            .andExpect(jsonPath("$.extraction.runs", hasSize(0)));
    }

    // ------------------------------------------------------------------ populated

    @Test
    void populatedClaimEvidenceAndRunProvenance() throws Exception {
        fixtures();

        // claims list: every field of the frontend Claim type, with filters
        mvc.perform(get("/api/research/claims").param("coinId", "" + coin).param("category", "DEVELOPMENT").param("type", "ANNOUNCEMENT")
                .param("limit", "5").with(user("admin")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$", hasSize(1)))
            .andExpect(jsonPath("$[0].documentId").value(docWithRun))
            .andExpect(jsonPath("$[0].documentTitle").value(TITLE))
            .andExpect(jsonPath("$[0].documentUrl").value("https://test-fixture.invalid/a"))
            .andExpect(jsonPath("$[0].source").value("test-fixture"))
            .andExpect(jsonPath("$[0].sourceType").value("NEWS"))
            .andExpect(jsonPath("$[0].publishedAt").isString())
            .andExpect(jsonPath("$[0].eventId").value(nullValue()))
            .andExpect(jsonPath("$[0].eventSources").value(nullValue()))
            .andExpect(jsonPath("$[0].eventStatus").value(nullValue()))
            .andExpect(jsonPath("$[0].text").value("The validator went live."))
            .andExpect(jsonPath("$[0].type").value("ANNOUNCEMENT"))
            .andExpect(jsonPath("$[0].category").value("DEVELOPMENT"))
            .andExpect(jsonPath("$[0].attributedTo").value(nullValue()))
            .andExpect(jsonPath("$[0].timeReference").value(nullValue()))
            .andExpect(jsonPath("$[0].field").value("TEXT"))
            .andExpect(jsonPath("$[0].spanStart").value(14))
            .andExpect(jsonPath("$[0].spanEnd").value(34))
            .andExpect(jsonPath("$[0].evidence").value(QUOTE))
            .andExpect(jsonPath("$[0].evidenceStrength").value("STRONG"))
            .andExpect(jsonPath("$[0].chunkIndex").value(0))
            .andExpect(jsonPath("$[0].containsInstructionText").value(false))
            .andExpect(jsonPath("$[0].modelConfidence").value("HIGH"))
            .andExpect(jsonPath("$[0].coins[0]").value("FIX"))
            .andExpect(jsonPath("$[0].runId").value(run))
            .andExpect(jsonPath("$[0].runStatus").value("OK"))
            .andExpect(jsonPath("$[0].extractionState").value("COMPLETE"))
            .andExpect(jsonPath("$[0].model").value("test-fixture-model"))
            .andExpect(jsonPath("$[0].promptVersion").value("p-fixture"))
            .andExpect(jsonPath("$[0].schemaVersion").value("s-fixture"))
            .andExpect(jsonPath("$[0].validatorVersion").value("v-fixture"))
            .andExpect(jsonPath("$[0].verification").value("EXTRACTED_UNVERIFIED"));
        mvc.perform(get("/api/research/claims").param("category", "RISK").with(user("admin"))).andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/research/claims").param("type", "FACT").with(user("admin"))).andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/research/claims").param("coinId", "" + (coin + 1000)).with(user("admin"))).andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/research/claims").param("from", "2999-01-01").with(user("admin"))).andExpect(jsonPath("$", hasSize(0)));

        // document detail + extraction: claim -> evidence span, sentiment passages, run provenance
        mvc.perform(get("/api/research/documents/" + docWithRun).with(user("admin")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.document.id").value(docWithRun))
            .andExpect(jsonPath("$.extraction.state").value("COMPLETE"))
            .andExpect(jsonPath("$.extraction.activeRunId").value(run))
            .andExpect(jsonPath("$.extraction.activeRunStatus").value("OK"))
            .andExpect(jsonPath("$.extraction.activeRunRejected").value(1))
            .andExpect(jsonPath("$.extraction.lastAttemptStatus").value("OK"))
            .andExpect(jsonPath("$.extraction.lastAttemptRunId").value(run))
            .andExpect(jsonPath("$.extraction.consecutiveFailures").value(0))
            .andExpect(jsonPath("$.extraction.claims", hasSize(1)))
            .andExpect(jsonPath("$.extraction.claims[0].field").value("TEXT"))
            .andExpect(jsonPath("$.extraction.claims[0].spanStart").value(14))
            .andExpect(jsonPath("$.extraction.claims[0].spanEnd").value(34))
            .andExpect(jsonPath("$.extraction.claims[0].evidence").value(QUOTE))
            .andExpect(jsonPath("$.extraction.sentiment", hasSize(1)))
            .andExpect(jsonPath("$.extraction.sentiment[0].symbol").value("FIX"))
            .andExpect(jsonPath("$.extraction.sentiment[0].articleTone").value("POSITIVE"))
            .andExpect(jsonPath("$.extraction.sentiment[0].tone.field").value("TEXT"))
            .andExpect(jsonPath("$.extraction.sentiment[0].tone.start").value(14))
            .andExpect(jsonPath("$.extraction.sentiment[0].tone.end").value(34))
            .andExpect(jsonPath("$.extraction.sentiment[0].tone.text").value(QUOTE))
            .andExpect(jsonPath("$.extraction.sentiment[0].tone.strength").value("STRONG"))
            .andExpect(jsonPath("$.extraction.sentiment[0].marketSentimentReported").value("NONE_REPORTED"))
            .andExpect(jsonPath("$.extraction.sentiment[0].market").value(nullValue()))
            .andExpect(jsonPath("$.extraction.sentiment[0].implication").value("POSITIVE"))
            .andExpect(jsonPath("$.extraction.sentiment[0].implicationEvidence.strength").value("SUPPORTED"))
            .andExpect(jsonPath("$.extraction.sentiment[0].chunkIndex").value(0))
            .andExpect(jsonPath("$.extraction.sentiment[0].containsInstructionText").value(false))
            .andExpect(jsonPath("$.extraction.sentiment[0].legacySharedEvidence").value(nullValue()))
            .andExpect(jsonPath("$.extraction.coinDecisions", hasSize(0)))
            .andExpect(jsonPath("$.extraction.runs", hasSize(1)))
            .andExpect(jsonPath("$.extraction.runs[0].id").value(run))
            .andExpect(jsonPath("$.extraction.runs[0].attempt").value(1))
            .andExpect(jsonPath("$.extraction.runs[0].status").value("OK"))
            .andExpect(jsonPath("$.extraction.runs[0].model").value("test-fixture-model"))
            .andExpect(jsonPath("$.extraction.runs[0].modelDigest").value("sha256:fixture"))
            .andExpect(jsonPath("$.extraction.runs[0].promptVersion").value("p-fixture"))
            .andExpect(jsonPath("$.extraction.runs[0].chunks").value(1))
            .andExpect(jsonPath("$.extraction.runs[0].rejected").value(1))
            .andExpect(jsonPath("$.extraction.runs[0].totalMs").value(42))
            .andExpect(jsonPath("$.extraction.runs[0].finishedAt").isString())
            .andExpect(jsonPath("$.extraction.runs[0].active").value(true))
            .andExpect(jsonPath("$.extraction.runs[0].origin").value("MODEL"))
            .andExpect(jsonPath("$.extraction.runs[0].derivedFromRunId").value(nullValue()))
            .andExpect(jsonPath("$.extraction.runs[0].schemaVersion").value("s-fixture"))
            .andExpect(jsonPath("$.extraction.runs[0].validatorVersion").value("v-fixture"))
            .andExpect(jsonPath("$.extraction.claims[0].schemaVersion").value("s-fixture"))
            .andExpect(jsonPath("$.extraction.claims[0].validatorVersion").value("v-fixture"));

        // run detail: typed camelCase record
        mvc.perform(get("/api/research/runs/" + run).with(user("admin")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(run))
            .andExpect(jsonPath("$.documentId").value(docWithRun))
            .andExpect(jsonPath("$.attempt").value(1))
            .andExpect(jsonPath("$.status").value("OK"))
            .andExpect(jsonPath("$.model").value("test-fixture-model"))
            .andExpect(jsonPath("$.modelDigest").value("sha256:fixture"))
            .andExpect(jsonPath("$.promptVersion").value("p-fixture"))
            .andExpect(jsonPath("$.schemaVersion").value("s-fixture"))
            .andExpect(jsonPath("$.validatorVersion").value("v-fixture"))
            .andExpect(jsonPath("$.chunks").value(1))
            .andExpect(jsonPath("$.totalMs").value(42))
            .andExpect(jsonPath("$.startedAt").isString())
            .andExpect(jsonPath("$.finishedAt").isString())
            .andExpect(jsonPath("$.rejectedItems", hasSize(1)))
            .andExpect(jsonPath("$.rejectedItems[0].reason").value("no evidence"))
            .andExpect(jsonPath("$.chunkResults").isArray())
            .andExpect(jsonPath("$.origin").value("MODEL"))
            .andExpect(jsonPath("$.derivedFromRunId").value(nullValue()))
            .andExpect(jsonPath("$.candidates").value(nullValue()))
            .andExpect(jsonPath("$.document_id").doesNotExist());

        // status counts the fixture
        when(llm.model()).thenThrow(new LlmUnavailableException("x"));
        mvc.perform(get("/api/research/extraction/status").with(user("admin")))
            .andExpect(jsonPath("$.queue.runs").value(1))
            .andExpect(jsonPath("$.queue.rejectedItems").value(1))
            .andExpect(jsonPath("$.queue.acceptedClaims").value(1))
            .andExpect(jsonPath("$.queue.runStatuses.OK").value(1))
            .andExpect(jsonPath("$.queue.states.COMPLETE").value(1))
            .andExpect(jsonPath("$.queue.states.NOT_ELIGIBLE").value(1));
    }
}
