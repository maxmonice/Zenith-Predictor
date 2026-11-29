package com.zenith.research.extraction;

import com.zenith.TestcontainersConfig;
import com.zenith.llm.LlmClient;
import com.zenith.llm.LlmClient.LlmRequest;
import com.zenith.llm.LlmClient.LlmResult;
import com.zenith.llm.LlmClient.ModelInfo;
import com.zenith.research.ResearchAnalysis;
import com.zenith.research.extraction.ExtractionPrompt.Chunk;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Multi-chunk extraction (M3.3a.1, audit findings 3 and 4): evidence is resolved in the chunk the model saw and converted
 * to document offsets; overlap duplicates collapse deterministically while distinct facts stay apart; chunk processing is
 * all-or-nothing with per-chunk diagnostics. Synthetic text only.
 */
@SpringBootTest(properties = {"zenith.admin.username=admin", "zenith.admin.password=integration-test-password"})
@Testcontainers(disabledWithoutDocker = true)
@Import(TestcontainersConfig.class)
class ExtractionChunkTest {

    static final ModelInfo MODEL = new ModelInfo("fake-model:4b", "sha256:feedface", "Q4_K_M", "0.0-test");
    static final String REPEATED = "Bitcoin rose 5% today.";
    static final String TWO_FACTS = "Fees fell 3% while volume rose 7%.";
    static final Pattern PART = Pattern.compile("Document part (\\d+) of (\\d+)");

    @MockitoBean LlmClient llm;
    @Autowired ExtractionService extraction;
    @Autowired ExtractionStore store;
    @Autowired JdbcClient db;

    String text;
    List<Chunk> chunks;
    long doc;
    /** Answer per chunk (0-based); a missing entry answers with nothing. */
    final Map<Integer, Function<Integer, String>> answers = new HashMap<>();

    @BeforeEach
    void reset() {
        db.sql("update document set active_run_id = null, last_attempt_run_id = null").update();
        db.sql("truncate eval_label, coin_confirmation, claim_coin, claim, document_sentiment, extraction_run, document_coin, "
            + "document_sighting, document, event, job_run restart identity").update();
        text = buildText();
        chunks = ExtractionPrompt.chunks(text);
        doc = db.sql("""
            insert into document (source_id, first_feed_id, url, canonical_url, canonical_url_hash, title, text, text_origin,
                published_at, published_at_basis, retrieved_at, content_hash, analysis_version)
            select s.id, f.id, 'https://example.test/long', 'https://example.test/long',
                   encode(sha256(convert_to('https://example.test/long', 'UTF8')), 'hex'), 'Bitcoin weekly notes', :text, 'FEED', now(),
                   'PROVIDER', now(), 'x', :av
            from source s join feed f on f.source_id = s.id where s.name = 'CryptoSlate' returning id""")
            .param("text", text).param("av", ResearchAnalysis.VERSION).query(Long.class).single();
        long btc = db.sql("select id from coin where symbol = 'BTC' and name = 'Bitcoin'").query(Long.class).optional()
            .orElseGet(() -> db.sql("insert into coin (symbol, name) values ('BTC', 'Bitcoin') returning id").query(Long.class).single());
        db.sql("insert into document_coin (document_id, coin_id, status, method, in_title, field, span_start, evidence_span) "
            + "values (?, ?, 'LINKED', 'NAME', true, 'TITLE', 0, 'Bitcoin')").params(doc, btc).update();
        answers.clear();
        when(llm.model()).thenReturn(MODEL);
        when(llm.complete(any())).thenAnswer(inv -> {
            LlmRequest r = inv.getArgument(0);
            Matcher m = PART.matcher(r.user());
            m.find();
            int chunk = Integer.parseInt(m.group(1)) - 1;
            String content = answers.getOrDefault(chunk, c -> answer()).apply(chunk);
            return new LlmResult(content, MODEL, 10, 10, 1L, 1L, 1L, 3L);
        });
    }

    /**
     * Two chunks: the repeated sentence once near the start (chunk 0 only) and once near the end (chunk 1 only); the
     * two-fact sentence inside the overlap region (seen by both chunks).
     */
    private static String buildText() {
        StringBuilder sb = new StringBuilder(REPEATED + " ");
        int n = 0;
        while (sb.length() < ExtractionPrompt.CHUNK_CHARS - 150) sb.append("Filler sentence number ").append(n++).append(" says nothing new. ");
        sb.append(TWO_FACTS).append(" ");
        while (sb.length() < ExtractionPrompt.CHUNK_CHARS + 2000) sb.append("Later sentence number ").append(n++).append(" says nothing new. ");
        sb.append(REPEATED).append(" The end.");
        return sb.toString();
    }

    static String claim(String text, String evidence) {
        return "{\"text\":\"" + text + "\",\"type\":\"FACT\",\"category\":\"MARKET_MOVE\",\"coins\":[\"BTC\"],\"attributed_to\":null,"
            + "\"time_reference\":null,\"evidence\":\"" + evidence + "\",\"model_confidence\":\"HIGH\"}";
    }

    static String answer(String... claims) {
        return "{\"claims\":[" + String.join(",", claims) + "],\"sentiment\":[],\"ambiguous_coins\":[]}";
    }

    private List<String> storedClaims() {
        return db.sql("""
            select c.text || '|' || c.chunk_index || '|' || c.span_start || '|' || (substr(d.text, c.span_start + 1, c.span_end - c.span_start) = c.evidence_span)
            from claim c join document d on d.id = c.document_id order by c.ordinal""").query(String.class).list();
    }

    @Test
    void theFixtureHasTwoChunksWithTheTwoFactSentenceInsideTheOverlap() {
        assertThat(chunks).hasSize(2);
        int at = text.indexOf(TWO_FACTS);
        assertThat(at).isGreaterThanOrEqualTo(chunks.get(1).start());
        assertThat(at + TWO_FACTS.length()).isLessThanOrEqualTo(chunks.get(0).end());
        assertThat(text.indexOf(REPEATED)).isLessThan(chunks.get(1).start());
        assertThat(text.lastIndexOf(REPEATED)).isGreaterThanOrEqualTo(chunks.get(0).end());
        assertThat(chunks.get(1).text()).isEqualTo(text.substring(chunks.get(1).start(), chunks.get(1).end()));
    }

    @Test
    void identicalClaimsFromOverlappingChunksAreStoredOnceWithTheFirstChunksOffsets() {
        answers.put(0, c -> answer(claim("Fees fell 3%", TWO_FACTS)));
        answers.put(1, c -> answer(claim("Fees fell 3%", TWO_FACTS)));

        extraction.process(10);

        assertThat(storedClaims()).containsExactly("Fees fell 3%|0|" + text.indexOf(TWO_FACTS) + "|true");
    }

    @Test
    void distinctFactsFromTheSameSentenceAtTheBoundaryStaySeparate() {
        answers.put(0, c -> answer(claim("Fees fell 3%", TWO_FACTS)));
        answers.put(1, c -> answer(claim("Volume rose 7%", TWO_FACTS), claim("Fees fell 3%", TWO_FACTS)));

        extraction.process(10);

        int at = text.indexOf(TWO_FACTS);
        assertThat(storedClaims()).containsExactly("Fees fell 3%|0|" + at + "|true", "Volume rose 7%|1|" + at + "|true");
    }

    @Test
    void aRepeatedSentenceResolvesToTheOccurrenceInTheChunkThatQuotedIt() {
        answers.put(0, c -> answer(claim("Bitcoin rose 5% today", REPEATED)));
        answers.put(1, c -> answer(claim("Bitcoin rose 5% today", REPEATED)));

        extraction.process(10);

        // Same wording and type, but two different passages of the document: two claims, each at its own offset.
        assertThat(storedClaims()).containsExactly("Bitcoin rose 5% today|0|" + text.indexOf(REPEATED) + "|true",
            "Bitcoin rose 5% today|1|" + text.lastIndexOf(REPEATED) + "|true");
    }

    @Test
    void evidenceFromAnotherChunkIsRejectedEvenThoughItExistsInTheDocument() {
        String early = "Filler sentence number 3 says nothing new.";
        answers.put(1, c -> answer(claim("Filler sentence number 3 says nothing new", early)));

        extraction.process(10);

        assertThat(storedClaims()).isEmpty();
        assertThat(db.sql("select rejected_items->0->>'reason' from extraction_run where attempt = 1").query(String.class).single())
            .isEqualTo("chunk 1: evidence not found in the title or in the chunk the model was given");
    }

    @Test
    void aFailedChunkFailsTheWholeAttemptKeepsNothingAndRecordsEachChunk() {
        answers.put(0, c -> answer(claim("Fees fell 3%", TWO_FACTS)));
        answers.put(1, c -> { throw new IllegalStateException("model crashed"); });

        var report = extraction.process(10);

        assertThat(report.outcomes()).singleElement().satisfies(o -> assertThat(o.outcome()).isEqualTo("FAILED"));
        assertThat(storedClaims()).isEmpty();
        assertThat(db.sql("""
            select string_agg(x->>'chunk' || ':' || (x->>'outcome'), ',' order by (x->>'chunk')::int)
            from extraction_run r, jsonb_array_elements(r.chunk_results) x""").query(String.class).single())
            .isEqualTo("0:OK,1:CALL_FAILED");
        assertThat(store.extraction(doc, ResearchAnalysis.VERSION).orElseThrow().state()).isEqualTo("FAILED");
    }

    @Test
    void anUnusableFirstChunkSkipsTheRestAndIsRetriedOnceDeterministically() {
        answers.put(0, c -> "not json");

        extraction.process(10);

        assertThat(db.sql("select string_agg(attempt || ':' || status || ':' || (chunk_results->1->>'outcome'), ',' order by id) from extraction_run")
            .query(String.class).single()).isEqualTo("1:INVALID:NOT_ATTEMPTED,2:FAILED:NOT_ATTEMPTED");
    }

    @Test
    void aFailedReExtractionKeepsThePreviousResultVisible() {
        answers.put(0, c -> answer(claim("Fees fell 3%", TWO_FACTS)));
        extraction.process(10);
        answers.put(1, c -> { throw new IllegalStateException("model crashed"); });

        var report = extraction.extract(doc);

        assertThat(report.outcomes()).singleElement().satisfies(o -> assertThat(o.outcome() + "/" + o.promoted()).isEqualTo("FAILED/false"));
        var e = store.extraction(doc, ResearchAnalysis.VERSION).orElseThrow();
        assertThat(e.state()).isEqualTo("COMPLETE");
        assertThat(e.lastAttemptStatus()).isEqualTo("FAILED");
        assertThat(e.claims()).extracting(ExtractionStore.ClaimView::text).containsExactly("Fees fell 3%");
    }
}
