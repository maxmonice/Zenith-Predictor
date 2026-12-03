package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zenith.research.extraction.ExtractionPrompt.DocumentInput;
import com.zenith.research.extraction.ExtractionValidator.Candidate;
import com.zenith.research.extraction.ExtractionValidator.Evidence;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

/**
 * SQL for extraction runs and their results (M3.3a.1). Every read joins {@code research_document}, so quarantined content
 * never leaves the database through extraction; every write re-checks that view in the same transaction.
 *
 * <p><b>Run lifecycle.</b> Each attempt is stored as its own run and recorded as the document's latest attempt
 * ({@code last_attempt_*}). Separately, a usable run may be promoted to the document's active run, the one reads use:
 * an OK run always; a PARTIAL run only when the document has no OK active run; INVALID and FAILED runs never. So a failed
 * or partial re-extraction never replaces an earlier successful result, and its claims never disappear. Promotion is
 * written in the same transaction as the run, and a database trigger (V14) refuses an active run of another document or
 * an unusable one.
 */
@Repository
public class ExtractionStore {

    /** Who may be extracted (design decision E3), as a SQL condition on {@code d} (research_document) and {@code s} (source). */
    static final String ELIGIBLE = """
        (d.analysis_version >= :av and d.text_origin = 'FEED' and d.duplicate_of is null
         and (s.type = 'REGULATOR' or exists (select 1 from document_coin c where c.document_id = d.id)))""";

    /** The externally visible extraction state (needs {@code ar}, the active run, left-joined, and {@code :av}). */
    static final String STATE = """
        case when ar.status = 'OK' then 'COMPLETE'
             when ar.status = 'PARTIAL' then 'PARTIAL'
             when d.last_attempt_status in ('FAILED', 'INVALID') then 'FAILED'
             when""" + ELIGIBLE + """
         then 'PENDING'
             else 'NOT_ELIGIBLE' end""";

    private final JdbcClient db;
    private final ObjectMapper json;

    public ExtractionStore(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    /**
     * Documents due for extraction: eligible, with no active run, and never attempted or failed with the retry time
     * passed. A document that already has a result is re-extracted only on request.
     */
    public List<Long> due(int analysisVersion, Instant now, int limit) {
        return db.sql("select d.id from research_document d join source s on s.id = d.source_id where " + ELIGIBLE + """
              and d.active_run_id is null
              and (d.last_attempt_status is null
                   or (d.last_attempt_status in ('FAILED', 'INVALID') and coalesce(d.next_extraction_at, '-infinity') <= :now))
            order by coalesce(d.published_at, d.retrieved_at) desc, d.id desc limit :limit""")
            .param("av", analysisVersion).param("now", ts(now)).param("limit", limit).query(Long.class).list();
    }

    public long dueCount(int analysisVersion, Instant now) {
        return due(analysisVersion, now, Integer.MAX_VALUE).size();
    }

    public Optional<DocumentInput> input(long documentId) {
        return db.sql("""
            select s.name, s.type, d.published_at, d.title, d.text from research_document d join source s on s.id = d.source_id
            where d.id = ?""").param(documentId)
            .query((rs, i) -> new DocumentInput(rs.getString(1), rs.getString(2),
                Optional.ofNullable(rs.getObject(3, OffsetDateTime.class)).map(OffsetDateTime::toInstant).orElse(null),
                rs.getString(4), rs.getString(5))).optional();
    }

    public List<Candidate> candidates(long documentId) {
        return db.sql("""
            select c.coin_id, k.symbol, k.name, c.status = 'LINKED', c.evidence_span
            from document_coin c join coin k on k.id = c.coin_id where c.document_id = ? order by k.symbol""")
            .param(documentId)
            .query((rs, i) -> new Candidate(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBoolean(4), rs.getString(5))).list();
    }

    /** One chunk of an attempt: its place in the text and what happened. */
    public record ChunkResult(int chunk, int start, int end, String outcome, int items, int rejected, String error) {}

    /**
     * Everything a run records, results included. {@code origin} is MODEL (the model produced {@code rawOutput} in this run)
     * or REVALIDATION (rawOutput was copied from {@code derivedFromRunId} and re-validated; no model was called). The prompt
     * and schema fields describe what the MODEL was asked, so a revalidated run carries its source's, never the current ones.
     */
    public record RunRecord(long documentId, int attempt, String status, String model, String modelDigest, String quantization,
                            String runtimeVersion, Map<String, Object> options, String inputSha256, int chunks,
                            List<ChunkResult> chunkResults, Integer promptTokens, Integer outputTokens, Long loadMs, Long promptMs,
                            Long evalMs, Long totalMs, List<Object> rawOutput, List<ExtractionValidator.Rejection> rejected,
                            List<ExtractionValidator.Decision> decisions, String error, Instant startedAt, Instant finishedAt,
                            List<ExtractionValidator.Claim> claims, List<ExtractionValidator.Sentiment> sentiments,
                            String promptVersion, String promptSha256, String schemaVersion, String origin, Long derivedFromRunId,
                            List<Candidate> candidates) {

        /** A model run under the current prompt and schema: the normal case. */
        public RunRecord(long documentId, int attempt, String status, String model, String modelDigest, String quantization,
                         String runtimeVersion, Map<String, Object> options, String inputSha256, int chunks,
                         List<ChunkResult> chunkResults, Integer promptTokens, Integer outputTokens, Long loadMs, Long promptMs,
                         Long evalMs, Long totalMs, List<Object> rawOutput, List<ExtractionValidator.Rejection> rejected,
                         List<ExtractionValidator.Decision> decisions, String error, Instant startedAt, Instant finishedAt,
                         List<ExtractionValidator.Claim> claims, List<ExtractionValidator.Sentiment> sentiments) {
            this(documentId, attempt, status, model, modelDigest, quantization, runtimeVersion, options, inputSha256, chunks, chunkResults,
                promptTokens, outputTokens, loadMs, promptMs, evalMs, totalMs, rawOutput, rejected, decisions, error, startedAt, finishedAt,
                claims, sentiments, ExtractionPrompt.VERSION, ExtractionPrompt.SHA256, ExtractionPrompt.SCHEMA_VERSION, "MODEL", null, null);
        }

        /** The model run production writes: current prompt and schema, plus the candidates the validator was given (so it can be re-validated). */
        public RunRecord(long documentId, int attempt, String status, String model, String modelDigest, String quantization,
                         String runtimeVersion, Map<String, Object> options, String inputSha256, int chunks,
                         List<ChunkResult> chunkResults, Integer promptTokens, Integer outputTokens, Long loadMs, Long promptMs,
                         Long evalMs, Long totalMs, List<Object> rawOutput, List<ExtractionValidator.Rejection> rejected,
                         List<ExtractionValidator.Decision> decisions, String error, Instant startedAt, Instant finishedAt,
                         List<ExtractionValidator.Claim> claims, List<ExtractionValidator.Sentiment> sentiments, List<Candidate> candidates) {
            this(documentId, attempt, status, model, modelDigest, quantization, runtimeVersion, options, inputSha256, chunks, chunkResults,
                promptTokens, outputTokens, loadMs, promptMs, evalMs, totalMs, rawOutput, rejected, decisions, error, startedAt, finishedAt,
                claims, sentiments, ExtractionPrompt.VERSION, ExtractionPrompt.SHA256, ExtractionPrompt.SCHEMA_VERSION, "MODEL", null, candidates);
        }

        boolean usable() {
            return status.equals("OK") || status.equals("PARTIAL");
        }
    }

    /** {@code runId} null when the document was no longer readable (quarantined) and nothing was written. */
    public record Saved(Long runId, boolean promoted) {}

    /**
     * Stores one attempt and its results, records it as the latest attempt, and promotes it when the lifecycle rules
     * allow. Must run in a transaction: if anything fails, nothing of the attempt is kept and the active run is unchanged.
     *
     * @param nextAttemptAt when a FAILED attempt may be retried (null otherwise)
     */
    public Saved save(RunRecord r, Instant nextAttemptAt) {
        boolean readable = db.sql("select exists (select 1 from research_document where id = ?)").param(r.documentId())
            .query(Boolean.class).single();
        if (!readable) return new Saved(null, false);
        long runId = db.sql("""
            insert into extraction_run (document_id, attempt, status, model, model_digest, quantization, runtime_version, prompt_version,
                prompt_sha256, schema_version, validator_version, options, input_sha256, chunks, chunk_results, prompt_tokens, output_tokens,
                load_ms, prompt_ms, eval_ms, total_ms, raw_output, rejected_items, ambiguous_decisions, error, started_at, finished_at,
                origin, derived_from_run_id, candidates)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?, ?, ?, ?, ?::jsonb) returning id""")
            .params(r.documentId(), r.attempt(), r.status(), r.model(), r.modelDigest(), r.quantization(), r.runtimeVersion(),
                r.promptVersion(), r.promptSha256(), r.schemaVersion(), ExtractionValidator.fingerprint(),
                write(r.options()), r.inputSha256(), r.chunks(), write(r.chunkResults()), r.promptTokens(), r.outputTokens(), r.loadMs(),
                r.promptMs(), r.evalMs(), r.totalMs(), r.rawOutput() == null ? null : write(r.rawOutput()), write(r.rejected()),
                write(r.decisions()), r.error(), ts(r.startedAt()), ts(r.finishedAt()), r.origin(), r.derivedFromRunId(),
                r.candidates() == null ? null : write(r.candidates()))
            .query(Long.class).single();
        if (r.usable()) {
            saveResults(runId, r);
        }
        // last_attempt_* and the backoff describe MODEL attempts. A re-validation calls no model, so it leaves them as they are
        // (otherwise it would erase the record of a later failed attempt and its retry time).
        if (!"REVALIDATION".equals(r.origin())) {
            db.sql("update document set last_attempt_status = ?, last_attempt_at = ?, last_attempt_run_id = ? where id = ?")
                .params(r.status(), ts(r.finishedAt()), runId, r.documentId()).update();
            if (r.status().equals("FAILED")) {
                db.sql("update document set extraction_attempts = extraction_attempts + 1, next_extraction_at = ? where id = ?")
                    .params(ts(nextAttemptAt), r.documentId()).update();
            } else if (r.usable()) {
                db.sql("update document set extraction_attempts = 0, next_extraction_at = null where id = ?").param(r.documentId()).update();
            }
        }
        boolean promote = false;
        if (r.usable()) {
            String activeStatus = db.sql("""
                select r.status from document d join extraction_run r on r.id = d.active_run_id where d.id = ?""")
                .param(r.documentId()).query(String.class).optional().orElse(null);
            promote = r.status().equals("OK") || !"OK".equals(activeStatus);
            if (promote) promote(r.documentId(), runId);
        }
        return new Saved(runId, promote);
    }

    /** Makes {@code runId} the document's active run. Called only inside {@link #save}'s transaction. */
    public void promote(long documentId, long runId) {
        db.sql("update document set active_run_id = ? where id = ?").params(runId, documentId).update();
    }

    private void saveResults(long runId, RunRecord r) {
        int ordinal = 0;
        for (var c : r.claims()) {
            long claimId = db.sql("""
                insert into claim (run_id, document_id, ordinal, text, claim_type, category, attributed_to, time_reference, field,
                    span_start, span_end, evidence_span, evidence_strength, model_confidence, chunk_index, contains_instruction_text)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) returning id""")
                .params(runId, r.documentId(), ordinal++, c.text(), c.type(), c.category(), c.attributedTo(), c.timeReference(),
                    c.evidence().field(), c.evidence().start(), c.evidence().end(), c.evidence().text(), c.strength().name(),
                    c.modelConfidence(), c.evidence().chunkIndex(), c.evidence().containsInstruction())
                .query(Long.class).single();
            for (long coinId : c.coinIds()) {
                db.sql("insert into claim_coin (claim_id, coin_id) values (?, ?)").params(claimId, coinId).update();
            }
        }
        for (var s : r.sentiments()) {
            Evidence t = s.toneEvidence(), m = s.marketEvidence(), i = s.implicationEvidence();
            db.sql("""
                insert into document_sentiment (run_id, document_id, coin_id, article_tone, market_sentiment_reported, implication,
                    chunk_index, contains_instruction_text,
                    tone_field, tone_start, tone_end, tone_evidence, tone_strength,
                    market_field, market_start, market_end, market_evidence, market_strength,
                    implication_field, implication_start, implication_end, implication_evidence, implication_strength)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(runId, r.documentId(), s.coinId(), s.tone(), s.market(), s.implication(), s.chunkIndex(), s.containsInstruction(),
                    t.field(), t.start(), t.end(), t.text(), s.toneStrength().name(),
                    m == null ? null : m.field(), m == null ? null : m.start(), m == null ? null : m.end(), m == null ? null : m.text(),
                    m == null ? null : s.marketStrength().name(),
                    i.field(), i.start(), i.end(), i.text(), s.implicationStrength().name())
                .update();
        }
        for (var d : r.decisions()) {
            Evidence e = d.evidence();
            db.sql("""
                insert into coin_confirmation (document_id, coin_id, run_id, decision, field, span_start, span_end, evidence_span,
                    chunk_index, contains_instruction_text, created_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(r.documentId(), d.coinId(), runId, d.decision(), e.field(), e.start(), e.end(), e.text(), e.chunkIndex(),
                    e.containsInstruction(), ts(r.finishedAt()))
                .update();
        }
    }

    /** Consecutive failed attempts since the last usable one (drives backoff). */
    public int consecutiveFailures(long documentId) {
        return db.sql("select extraction_attempts from document where id = ?").param(documentId).query(Integer.class).single();
    }

    /**
     * Reverses an AI coin decision without deleting it: it stays as history, no longer effective. Returns false when it
     * does not exist or was already reversed. The matcher's own {@code document_coin} row is never touched.
     */
    public boolean revertConfirmation(long confirmationId, String reason, Instant at) {
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("a reason is required");
        return db.sql("update coin_confirmation set reverted_at = ?, reverted_reason = ? where id = ? and reverted_at is null")
            .params(ts(at), reason.strip(), confirmationId).update() == 1;
    }

    // ------------------------------------------------------------------ reads (all behind research_document)

    /** A passage of the original document: field, offsets into it, text, and the strength computed by code. */
    public record Passage(String field, int start, int end, String text, String strength) {}

    public record ClaimView(long id, long documentId, String documentTitle, String documentUrl, String source, String sourceType,
                            OffsetDateTime publishedAt, Long eventId, Integer eventSources, String eventStatus, String text, String type,
                            String category, String attributedTo, String timeReference, String field, int spanStart, int spanEnd,
                            String evidence, String evidenceStrength, Integer chunkIndex, boolean containsInstructionText,
                            String modelConfidence, List<String> coins, long runId, String runStatus, String extractionState,
                            String model, String promptVersion, String verification, String schemaVersion,
                            String validatorVersion) {}

    private static final String CLAIM_SELECT = """
        select c.id, d.id, d.title, d.url, s.name, s.type, d.published_at, d.event_id, e.independent_origin_count, e.status,
               c.text, c.claim_type, c.category, c.attributed_to, c.time_reference, c.field, c.span_start, c.span_end,
               c.evidence_span, c.evidence_strength, c.chunk_index, c.contains_instruction_text, c.model_confidence,
               coalesce((select array_agg(k.symbol order by k.symbol) from claim_coin cc join coin k on k.id = cc.coin_id
                         where cc.claim_id = c.id), '{}'),
               ar.id, ar.status, case ar.status when 'OK' then 'COMPLETE' else ar.status end, ar.model, ar.prompt_version,
               ar.schema_version, ar.validator_version
        from claim c
        join research_document d on d.id = c.document_id and d.active_run_id = c.run_id
        join extraction_run ar on ar.id = d.active_run_id
        join source s on s.id = d.source_id
        left join event e on e.id = d.event_id""";

    private static ClaimView claimView(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ClaimView(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
            rs.getObject(7, OffsetDateTime.class), (Long) rs.getObject(8), (Integer) rs.getObject(9), rs.getString(10), rs.getString(11),
            rs.getString(12), rs.getString(13), rs.getString(14), rs.getString(15), rs.getString(16), rs.getInt(17), rs.getInt(18),
            rs.getString(19), rs.getString(20), (Integer) rs.getObject(21), rs.getBoolean(22), rs.getString(23),
            Arrays.asList((String[]) rs.getArray(24).getArray()), rs.getLong(25), rs.getString(26), rs.getString(27), rs.getString(28),
            rs.getString(29), "EXTRACTED_UNVERIFIED", rs.getString(30), rs.getString(31));
    }

    /** Claims from each document's active run, newest documents first. */
    public List<ClaimView> claims(Long coinId, String category, String type, Instant from, int limit) {
        StringBuilder sql = new StringBuilder(CLAIM_SELECT + " where coalesce(d.published_at, d.retrieved_at) >= :from");
        Map<String, Object> p = new HashMap<>();
        p.put("from", ts(from));
        if (coinId != null) { sql.append(" and exists (select 1 from claim_coin cc where cc.claim_id = c.id and cc.coin_id = :coin)"); p.put("coin", coinId); }
        if (category != null) { sql.append(" and c.category = :category"); p.put("category", category); }
        if (type != null) { sql.append(" and c.claim_type = :type"); p.put("type", type); }
        sql.append(" order by coalesce(d.published_at, d.retrieved_at) desc, d.id desc, c.ordinal limit :limit");
        p.put("limit", limit);
        return db.sql(sql.toString()).params(p).query((rs, i) -> claimView(rs)).list();
    }

    /**
     * Each dimension with its own passage. {@code market} is null when nothing was reported. Validator-v1 rows had one
     * passage for all three: it is returned as {@code legacySharedEvidence} and never copied into a dimension.
     */
    public record SentimentView(String symbol, String articleTone, Passage tone, String marketSentimentReported, Passage market,
                                String implication, Passage implicationEvidence, Integer chunkIndex, boolean containsInstructionText,
                                Passage legacySharedEvidence) {}

    public record CoinDecisionView(long id, String symbol, String decision, Passage evidence, int chunkIndex, boolean containsInstructionText,
                                   long runId, OffsetDateTime createdAt, OffsetDateTime revertedAt, String revertedReason, boolean effective) {}

    public record RunSummary(long id, int attempt, String status, String model, String modelDigest, String promptVersion,
                             int chunks, int rejected, Long totalMs, OffsetDateTime finishedAt, boolean active, String origin,
                             Long derivedFromRunId, String schemaVersion, String validatorVersion) {}

    /**
     * @param state COMPLETE (active run OK, possibly with individual items rejected: see {@code activeRunRejected}),
     *              PARTIAL (active run PARTIAL), FAILED (no active result; last attempt failed), PENDING (eligible, not yet
     *              extracted) or NOT_ELIGIBLE. The latest attempt is reported separately: a COMPLETE extraction can have a
     *              failed later attempt.
     */
    public record Extraction(String state, Long activeRunId, String activeRunStatus, Integer activeRunRejected, String lastAttemptStatus,
                             OffsetDateTime lastAttemptAt, Long lastAttemptRunId, int consecutiveFailures, OffsetDateTime nextAttemptAt,
                             List<ClaimView> claims, List<SentimentView> sentiment, List<CoinDecisionView> coinDecisions,
                             List<RunSummary> runs) {}

    public Optional<Extraction> extraction(long documentId, int analysisVersion) {
        return db.sql("select " + STATE + """
            , d.active_run_id, ar.status, case when ar.id is null then null else jsonb_array_length(ar.rejected_items) end,
              d.last_attempt_status, d.last_attempt_at, d.last_attempt_run_id, d.extraction_attempts, d.next_extraction_at
            from research_document d join source s on s.id = d.source_id left join extraction_run ar on ar.id = d.active_run_id
            where d.id = :id""").param("av", analysisVersion).param("id", documentId)
            .query((rs, i) -> new Object[]{rs.getString(1), rs.getObject(2), rs.getString(3), rs.getObject(4), rs.getString(5),
                rs.getObject(6, OffsetDateTime.class), rs.getObject(7), rs.getInt(8), rs.getObject(9, OffsetDateTime.class)})
            .optional()
            .map(row -> {
                Long active = row[1] == null ? null : ((Number) row[1]).longValue();
                List<ClaimView> claims = db.sql(CLAIM_SELECT + " where d.id = ? order by c.ordinal").param(documentId)
                    .query((rs, i) -> claimView(rs)).list();
                List<SentimentView> sentiment = db.sql("""
                    select k.symbol, s.article_tone, s.tone_field, s.tone_start, s.tone_end, s.tone_evidence, s.tone_strength,
                           s.market_sentiment_reported, s.market_field, s.market_start, s.market_end, s.market_evidence, s.market_strength,
                           s.implication, s.implication_field, s.implication_start, s.implication_end, s.implication_evidence,
                           s.implication_strength, s.chunk_index, s.contains_instruction_text,
                           s.field, s.span_start, s.evidence_span, s.evidence_strength
                    from document_sentiment s join coin k on k.id = s.coin_id
                    join research_document d on d.id = s.document_id and d.active_run_id = s.run_id
                    where s.document_id = ? order by k.symbol""").param(documentId)
                    .query((rs, i) -> new SentimentView(rs.getString(1), rs.getString(2), passage(rs, 3), rs.getString(8), passage(rs, 9),
                        rs.getString(14), passage(rs, 15), (Integer) rs.getObject(20), rs.getBoolean(21),
                        rs.getString(24) == null ? null : new Passage(rs.getString(22), rs.getInt(23),
                            rs.getInt(23) + rs.getString(24).length(), rs.getString(24), rs.getString(25)))).list();
                List<CoinDecisionView> decisions = db.sql("""
                    select cc.id, k.symbol, cc.decision, cc.field, cc.span_start, cc.span_end, cc.evidence_span, cc.chunk_index,
                           cc.contains_instruction_text, cc.run_id, cc.created_at, cc.reverted_at, cc.reverted_reason,
                           cc.run_id = d.active_run_id and cc.reverted_at is null
                    from coin_confirmation cc join coin k on k.id = cc.coin_id join research_document d on d.id = cc.document_id
                    where cc.document_id = ? order by cc.id desc""").param(documentId)
                    .query((rs, i) -> new CoinDecisionView(rs.getLong(1), rs.getString(2), rs.getString(3),
                        new Passage(rs.getString(4), rs.getInt(5), rs.getInt(6), rs.getString(7), null), rs.getInt(8), rs.getBoolean(9),
                        rs.getLong(10), rs.getObject(11, OffsetDateTime.class), rs.getObject(12, OffsetDateTime.class), rs.getString(13),
                        rs.getBoolean(14))).list();
                List<RunSummary> runs = db.sql("""
                    select r.id, r.attempt, r.status, r.model, r.model_digest, r.prompt_version, r.chunks, jsonb_array_length(r.rejected_items),
                           r.total_ms, r.finished_at, r.origin, r.derived_from_run_id, r.schema_version, r.validator_version
                    from extraction_run r join research_document d on d.id = r.document_id where r.document_id = ? order by r.id desc""")
                    .param(documentId)
                    .query((rs, i) -> new RunSummary(rs.getLong(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getString(6), rs.getInt(7), rs.getInt(8), (Long) rs.getObject(9), rs.getObject(10, OffsetDateTime.class),
                        Objects.equals(rs.getLong(1), active), rs.getString(11), (Long) rs.getObject(12), rs.getString(13), rs.getString(14))).list();
                return new Extraction((String) row[0], active, (String) row[2], row[3] == null ? null : ((Number) row[3]).intValue(),
                    (String) row[4], (OffsetDateTime) row[5], row[6] == null ? null : ((Number) row[6]).longValue(), (Integer) row[7],
                    (OffsetDateTime) row[8], claims, sentiment, decisions, runs);
            });
    }

    /** A passage from five columns starting at {@code col} (field, start, end, text, strength); null when the text is null. */
    private static Passage passage(java.sql.ResultSet rs, int col) throws java.sql.SQLException {
        String text = rs.getString(col + 3);
        return text == null ? null : new Passage(rs.getString(col), rs.getInt(col + 1), rs.getInt(col + 2), text, rs.getString(col + 4));
    }

    /**
     * One run in full. The JSON columns are parsed values ({@code Object}): {@code options}, {@code chunkResults}, {@code rawOutput},
     * {@code rejectedItems}, {@code ambiguousDecisions} and {@code candidates} (null on runs written before V15). Nullable:
     * model, modelDigest, quantization, runtimeVersion, token and timing counters, error, derivedFromRunId, candidates.
     */
    public record RunDetail(long id, long documentId, int attempt, String status, String origin, Long derivedFromRunId, String model,
                            String modelDigest, String quantization, String runtimeVersion, String promptVersion, String promptSha256,
                            String schemaVersion, String validatorVersion, String inputSha256, int chunks, Integer promptTokens,
                            Integer outputTokens, Long loadMs, Long promptMs, Long evalMs, Long totalMs, OffsetDateTime startedAt,
                            OffsetDateTime finishedAt, String error, Object options, Object chunkResults, Object rawOutput,
                            Object rejectedItems, Object ambiguousDecisions, Object candidates) {}

    /** One run in full (chunk results, raw output and rejections included), if its document is readable. */
    public Optional<RunDetail> run(long runId) {
        return db.sql("""
            select r.id, r.document_id, r.attempt, r.status, r.origin, r.derived_from_run_id, r.model, r.model_digest, r.quantization,
                   r.runtime_version, r.prompt_version, r.prompt_sha256, r.schema_version, r.validator_version, r.input_sha256, r.chunks,
                   r.prompt_tokens, r.output_tokens, r.load_ms, r.prompt_ms, r.eval_ms, r.total_ms, r.started_at, r.finished_at, r.error,
                   r.options::text, r.chunk_results::text, r.raw_output::text, r.rejected_items::text, r.ambiguous_decisions::text,
                   r.candidates::text
            from extraction_run r join research_document d on d.id = r.document_id where r.id = ?""")
            .param(runId).query((rs, i) -> new RunDetail(rs.getLong(1), rs.getLong(2), rs.getInt(3), rs.getString(4), rs.getString(5),
                (Long) rs.getObject(6), rs.getString(7), rs.getString(8), rs.getString(9), rs.getString(10), rs.getString(11),
                rs.getString(12), rs.getString(13), rs.getString(14), rs.getString(15), rs.getInt(16), (Integer) rs.getObject(17),
                (Integer) rs.getObject(18), (Long) rs.getObject(19), (Long) rs.getObject(20), (Long) rs.getObject(21),
                (Long) rs.getObject(22), rs.getObject(23, OffsetDateTime.class), rs.getObject(24, OffsetDateTime.class),
                rs.getString(25), json(rs.getString(26)), json(rs.getString(27)), json(rs.getString(28)), json(rs.getString(29)),
                json(rs.getString(30)), json(rs.getString(31)))).optional();
    }

    private Object json(String s) {
        return s == null ? null : read(s);
    }

    /**
     * Active runs whose rules differ from the current ones. {@code byValidator}: validator, evidence or relevance rules changed (can be
     * re-validated without a model). {@code byPromptOrSchema}: the model was asked something else (needs a new extraction, never
     * automatic). {@code revalidatable}: stale by validator, status OK, with the stored model answers.
     */
    public record Stale(long activeRuns, long byValidator, long byPromptOrSchema, long revalidatable) {}

    public record Status(long due, Map<String, Long> states, long runs, long rejectedItems, long acceptedClaims, Map<String, Long> runStatuses,
                         Stale stale) {}

    public Status status(int analysisVersion, Instant now) {
        Map<String, Long> runStatuses = new TreeMap<>();
        db.sql("select r.status, count(*) from extraction_run r join research_document d on d.id = r.document_id group by r.status")
            .query(rs -> { runStatuses.put(rs.getString(1), rs.getLong(2)); });
        Map<String, Long> states = new TreeMap<>();
        db.sql("select state, count(*) from (select " + STATE + """
             as state from research_document d join source s on s.id = d.source_id left join extraction_run ar on ar.id = d.active_run_id) x
            group by state""").param("av", analysisVersion)
            .query(rs -> { states.put(rs.getString(1), rs.getLong(2)); });
        return new Status(dueCount(analysisVersion, now), states, runStatuses.values().stream().mapToLong(Long::longValue).sum(),
            db.sql("select coalesce(sum(jsonb_array_length(r.rejected_items)), 0) from extraction_run r join research_document d on d.id = r.document_id")
                .query(Long.class).single(),
            db.sql("select count(*) from claim c join research_document d on d.id = c.document_id and d.active_run_id = c.run_id")
                .query(Long.class).single(),
            runStatuses, stale());
    }

    /** Staleness of the active runs against the current validator fingerprint, prompt and schema. */
    public Stale stale() {
        String fp = ExtractionValidator.fingerprint();
        return db.sql("""
            select count(*),
                   count(*) filter (where r.validator_version <> :fp),
                   count(*) filter (where r.prompt_sha256 <> :sha or r.schema_version <> :schema),
                   count(*) filter (where r.validator_version <> :fp and r.status = 'OK' and r.raw_output is not null and r.candidates is not null)
            from research_document d join extraction_run r on r.id = d.active_run_id""")
            .param("fp", fp).param("sha", ExtractionPrompt.SHA256).param("schema", ExtractionPrompt.SCHEMA_VERSION)
            .query((rs, i) -> new Stale(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4))).single();
    }

    // ------------------------------------------------------------------ re-validation (docs/M3.3B_REEXTRACTION.md)

    /** A document's active run with what re-validating it needs: the model's stored answers and how they were produced. */
    public record SourceRun(long runId, long documentId, int attempt, String status, String origin, String validatorVersion, String model,
                            String modelDigest, String quantization, String runtimeVersion, String promptVersion, String promptSha256,
                            String schemaVersion, Map<String, Object> options, String inputSha256, int chunks,
                            List<ChunkResult> chunkResults, List<Object> rawOutput, List<Candidate> candidates) {}

    /** A stored run whose JSON columns cannot be read back. Not a database failure: the caller can refuse that one document. */
    public static final class UnreadableRunException extends RuntimeException {
        UnreadableRunException(long runId, Throwable cause) {
            super("run " + runId + " has unreadable stored JSON", cause);
        }
    }

    /** @throws UnreadableRunException if the run's stored JSON cannot be read (raised outside the row mapper, which would wrap it) */
    @SuppressWarnings("unchecked")
    public Optional<SourceRun> activeRun(long documentId) {
        Optional<Object[]> row = db.sql("""
            select r.id, r.document_id, r.attempt, r.status, r.origin, r.validator_version, r.model, r.model_digest, r.quantization,
                   r.runtime_version, r.prompt_version, r.prompt_sha256, r.schema_version, r.options::text, r.input_sha256, r.chunks,
                   r.chunk_results::text, r.raw_output::text, r.candidates::text
            from research_document d join extraction_run r on r.id = d.active_run_id where d.id = ?""").param(documentId)
            .query((rs, i) -> {
                Object[] v = new Object[19];
                for (int c = 0; c < 19; c++) v[c] = rs.getObject(c + 1);
                return v;
            }).optional();
        return row.map(v -> {
            long id = ((Number) v[0]).longValue();
            try {
                List<ChunkResult> chunkResults = json.convertValue(json.readValue((String) v[16], List.class),
                    new com.fasterxml.jackson.core.type.TypeReference<List<ChunkResult>>() {});
                return new SourceRun(id, ((Number) v[1]).longValue(), ((Number) v[2]).intValue(), (String) v[3], (String) v[4], (String) v[5],
                    (String) v[6], (String) v[7], (String) v[8], (String) v[9], (String) v[10], (String) v[11], (String) v[12],
                    json.readValue((String) v[13], Map.class), (String) v[14], ((Number) v[15]).intValue(), chunkResults, rawAnswers((String) v[17]),
                    v[18] == null ? null : json.convertValue(json.readValue((String) v[18], List.class),
                        new com.fasterxml.jackson.core.type.TypeReference<List<Candidate>>() {}));
            } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException e) {
                throw new UnreadableRunException(id, e);
            }
        });
    }

    /**
     * The model's answers exactly as stored: numbers keep their full precision (a plain read would round a long decimal to a
     * double and so change the copy), and a textual element is an answer that was not valid JSON.
     */
    private List<Object> rawAnswers(String raw) throws com.fasterxml.jackson.core.JsonProcessingException {
        if (raw == null) return null;
        List<Object> out = new ArrayList<>();
        json.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(raw).forEach(out::add);
        return out;
    }

    /**
     * Documents (after {@code afterId}, by id) whose active OK run has stored answers and was made under other validator,
     * evidence or relevance rules. Keyset paging, so a caller can step past documents it cannot re-validate.
     */
    public List<Long> staleDocuments(long afterId, int limit) {
        return db.sql("""
            select d.id from research_document d join extraction_run r on r.id = d.active_run_id
            where r.status = 'OK' and r.raw_output is not null and r.validator_version <> ? and d.id > ?
            order by d.id limit ?""").params(ExtractionValidator.fingerprint(), afterId, limit).query(Long.class).list();
    }

    /**
     * Locks the document's row and returns its active run (null if none). A re-validation takes this before writing and
     * checks that the run it re-validated is still the active one, so two writers can never both derive from the same state.
     */
    public Long lockActiveRun(long documentId) {
        List<Long> rows = db.sql("select coalesce(active_run_id, -1) from document where id = ? for update").param(documentId).query(Long.class).list();
        return rows.isEmpty() || rows.get(0) < 0 ? null : rows.get(0);
    }

    /** The run and every run it was derived from, newest first, ending at a MODEL run. */
    public List<Long> lineage(long runId) {
        return db.sql("""
            with recursive chain(id, derived_from_run_id, depth) as (
                select id, derived_from_run_id, 0 from extraction_run where id = ?
                union all
                select r.id, r.derived_from_run_id, c.depth + 1 from extraction_run r join chain c on r.id = c.derived_from_run_id where c.depth < 1000)
            select id from chain order by depth""").param(runId).query(Long.class).list();
    }

    /** A stored claim reduced to what identifies it: the same key a validator Claim has (type, wording, passage). */
    public record StoredClaim(String text, String type, String field, int start, int end) {
        public String key() {
            return type + "|" + ExtractionValidator.normalizeWording(text) + "|" + field + "|" + start + "|" + end;
        }
    }

    public List<StoredClaim> claimsOfRun(long runId) {
        return db.sql("select text, claim_type, field, span_start, span_end from claim where run_id = ? order by ordinal").param(runId)
            .query((rs, i) -> new StoredClaim(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getInt(5))).list();
    }

    /** Sentiment rows of a run as "coin|tone|market|implication", sorted. */
    public List<String> sentimentOfRun(long runId) {
        return db.sql("select coin_id || '|' || article_tone || '|' || market_sentiment_reported || '|' || implication from document_sentiment "
            + "where run_id = ? order by coin_id").param(runId).query(String.class).list();
    }

    /**
     * A person's reversal of an AI coin decision belongs to the decision, and decisions are per run: when a run is
     * re-validated, a reversed decision that the new run reproduces (same coin, same decision) stays reversed, with the
     * original reason and a pointer to its source. Otherwise the reversal would silently vanish. Returns the number carried.
     */
    public int carryOverReversals(long fromRunId, long toRunId) {
        return db.sql("""
            update coin_confirmation n set reverted_at = o.reverted_at,
                   reverted_reason = o.reverted_reason || ' (carried over from run ' || o.run_id || ')'
            from coin_confirmation o
            where o.run_id = :from and n.run_id = :to and n.coin_id = o.coin_id and n.decision = o.decision and o.reverted_at is not null
              and n.reverted_at is null""").param("from", fromRunId).param("to", toRunId).update();
    }


    private String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private Object read(String s) {
        try {
            return json.readValue(s, Object.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return s;
        }
    }

    private static OffsetDateTime ts(Instant i) {
        return i == null ? null : i.atOffset(ZoneOffset.UTC);
    }
}
