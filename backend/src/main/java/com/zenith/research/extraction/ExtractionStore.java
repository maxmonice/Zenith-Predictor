package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zenith.research.extraction.ExtractionPrompt.DocumentInput;
import com.zenith.research.extraction.ExtractionValidator.Candidate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

/**
 * SQL for extraction runs and their results. Every read joins {@code research_document}, so quarantined content never
 * leaves the database through extraction; every write re-checks that view in the same transaction.
 */
@Repository
public class ExtractionStore {

    private final JdbcClient db;
    private final ObjectMapper json;

    public ExtractionStore(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    /**
     * Documents due for extraction (design decision E3): readable, analysed, with feed text, not a duplicate, about a
     * candidate coin or from a regulator, and never extracted or failed with the retry time passed.
     */
    public List<Long> due(int analysisVersion, Instant now, int limit) {
        return db.sql("""
            select d.id from research_document d join source s on s.id = d.source_id
            where d.analysis_version >= :av and d.text_origin = 'FEED' and d.duplicate_of is null
              and (s.type = 'REGULATOR' or exists (select 1 from document_coin c where c.document_id = d.id))
              and (d.extraction_status is null or (d.extraction_status = 'FAILED' and d.next_extraction_at <= :now))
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

    /** Everything a run records, results included. */
    public record RunRecord(long documentId, int attempt, String status, String model, String modelDigest, String quantization,
                            String runtimeVersion, Map<String, Object> options, String inputSha256, int chunks, Integer promptTokens,
                            Integer outputTokens, Long loadMs, Long promptMs, Long evalMs, Long totalMs, List<Object> rawOutput,
                            List<ExtractionValidator.Rejection> rejected, List<ExtractionValidator.Decision> decisions, String error,
                            Instant startedAt, Instant finishedAt, List<ExtractionValidator.Claim> claims,
                            List<ExtractionValidator.Sentiment> sentiments) {}

    /**
     * Stores the run and, when it is usable, its claims and sentiment, then updates the document's extraction state.
     * Must run in a transaction. Returns the run id, or empty when the document is no longer readable (quarantined).
     */
    public Optional<Long> save(RunRecord r, boolean usable, Instant nextAttemptAt) {
        boolean readable = db.sql("select exists (select 1 from research_document where id = ?)").param(r.documentId())
            .query(Boolean.class).single();
        if (!readable) return Optional.empty();
        long runId = db.sql("""
            insert into extraction_run (document_id, attempt, status, model, model_digest, quantization, runtime_version, prompt_version,
                prompt_sha256, schema_version, validator_version, options, input_sha256, chunks, prompt_tokens, output_tokens, load_ms,
                prompt_ms, eval_ms, total_ms, raw_output, rejected_items, ambiguous_decisions, error, started_at, finished_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?, ?) returning id""")
            .params(r.documentId(), r.attempt(), r.status(), r.model(), r.modelDigest(), r.quantization(), r.runtimeVersion(),
                ExtractionPrompt.VERSION, ExtractionPrompt.SHA256, ExtractionPrompt.SCHEMA_VERSION, ExtractionValidator.VERSION,
                write(r.options()), r.inputSha256(), r.chunks(), r.promptTokens(), r.outputTokens(), r.loadMs(), r.promptMs(), r.evalMs(),
                r.totalMs(), r.rawOutput() == null ? null : write(r.rawOutput()), write(r.rejected()), write(r.decisions()), r.error(),
                ts(r.startedAt()), ts(r.finishedAt()))
            .query(Long.class).single();
        if (usable) {
            int ordinal = 0;
            for (var c : r.claims()) {
                long claimId = db.sql("""
                    insert into claim (run_id, document_id, ordinal, text, claim_type, category, attributed_to, time_reference, field,
                        span_start, span_end, evidence_span, evidence_strength, model_confidence)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) returning id""")
                    .params(runId, r.documentId(), ordinal++, c.text(), c.type(), c.category(), c.attributedTo(), c.timeReference(),
                        c.evidence().field(), c.evidence().start(), c.evidence().end(), c.evidence().text(), c.strength().name(),
                        c.modelConfidence())
                    .query(Long.class).single();
                for (long coinId : c.coinIds()) {
                    db.sql("insert into claim_coin (claim_id, coin_id) values (?, ?)").params(claimId, coinId).update();
                }
            }
            for (var s : r.sentiments()) {
                db.sql("""
                    insert into document_sentiment (run_id, document_id, coin_id, article_tone, market_sentiment_reported, implication,
                        field, span_start, evidence_span, evidence_strength) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                    .params(runId, r.documentId(), s.coinId(), s.tone(), s.market(), s.implication(), s.evidence().field(),
                        s.evidence().start(), s.evidence().text(), s.strength().name())
                    .update();
            }
            db.sql("update document set extraction_status = 'DONE', active_run_id = ?, extraction_attempts = extraction_attempts + 1, "
                + "next_extraction_at = null where id = ?").params(runId, r.documentId()).update();
        } else if (nextAttemptAt != null) {
            db.sql("update document set extraction_status = 'FAILED', extraction_attempts = extraction_attempts + 1, "
                + "next_extraction_at = ? where id = ?").params(ts(nextAttemptAt), r.documentId()).update();
        }
        return Optional.of(runId);
    }

    public int attempts(long documentId) {
        return db.sql("select extraction_attempts from document where id = ?").param(documentId).query(Integer.class).single();
    }

    // ------------------------------------------------------------------ reads (all behind research_document)

    public record ClaimView(long id, long documentId, String documentTitle, String documentUrl, String source, String sourceType,
                            OffsetDateTime publishedAt, Long eventId, Integer eventSources, String eventStatus, String text, String type,
                            String category, String attributedTo, String timeReference, String field, int spanStart, int spanEnd,
                            String evidence, String evidenceStrength, String modelConfidence, List<String> coins, long runId,
                            String model, String promptVersion, String verification) {}

    private static final String CLAIM_SELECT = """
        select c.id, d.id, d.title, d.url, s.name, s.type, d.published_at, d.event_id, e.independent_origin_count, e.status,
               c.text, c.claim_type, c.category, c.attributed_to, c.time_reference, c.field, c.span_start, c.span_end,
               c.evidence_span, c.evidence_strength, c.model_confidence,
               coalesce((select array_agg(k.symbol order by k.symbol) from claim_coin cc join coin k on k.id = cc.coin_id
                         where cc.claim_id = c.id), '{}'),
               r.id, r.model, r.prompt_version
        from claim c
        join research_document d on d.id = c.document_id and d.active_run_id = c.run_id
        join source s on s.id = d.source_id
        join extraction_run r on r.id = c.run_id
        left join event e on e.id = d.event_id""";

    private static ClaimView claimView(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ClaimView(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
            rs.getObject(7, OffsetDateTime.class), (Long) rs.getObject(8), (Integer) rs.getObject(9), rs.getString(10), rs.getString(11),
            rs.getString(12), rs.getString(13), rs.getString(14), rs.getString(15), rs.getString(16), rs.getInt(17), rs.getInt(18),
            rs.getString(19), rs.getString(20), rs.getString(21), Arrays.asList((String[]) rs.getArray(22).getArray()), rs.getLong(23),
            rs.getString(24), rs.getString(25), "EXTRACTED_UNVERIFIED");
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

    public record SentimentView(String symbol, String articleTone, String marketSentimentReported, String implication, String field,
                                int spanStart, String evidence, String evidenceStrength) {}

    public record RunSummary(long id, int attempt, String status, String model, String modelDigest, String promptVersion,
                             int rejected, Long totalMs, OffsetDateTime finishedAt, boolean active) {}

    public record Extraction(String status, int attempts, OffsetDateTime nextAttemptAt, Long activeRunId, List<ClaimView> claims,
                             List<SentimentView> sentiment, List<RunSummary> runs) {}

    public Optional<Extraction> extraction(long documentId) {
        return db.sql("select extraction_status, extraction_attempts, next_extraction_at, active_run_id from research_document where id = ?")
            .param(documentId).query((rs, i) -> new Object[]{rs.getString(1), rs.getInt(2), rs.getObject(3, OffsetDateTime.class),
                rs.getObject(4)}).optional()
            .map(row -> {
                Long active = row[3] == null ? null : ((Number) row[3]).longValue();
                List<ClaimView> claims = db.sql(CLAIM_SELECT + " where d.id = ? order by c.ordinal").param(documentId)
                    .query((rs, i) -> claimView(rs)).list();
                List<SentimentView> sentiment = db.sql("""
                    select k.symbol, s.article_tone, s.market_sentiment_reported, s.implication, s.field, s.span_start, s.evidence_span,
                           s.evidence_strength
                    from document_sentiment s join coin k on k.id = s.coin_id
                    join research_document d on d.id = s.document_id and d.active_run_id = s.run_id
                    where s.document_id = ? order by k.symbol""").param(documentId)
                    .query((rs, i) -> new SentimentView(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getInt(6), rs.getString(7), rs.getString(8))).list();
                List<RunSummary> runs = db.sql("""
                    select r.id, r.attempt, r.status, r.model, r.model_digest, r.prompt_version, jsonb_array_length(r.rejected_items),
                           r.total_ms, r.finished_at
                    from extraction_run r join research_document d on d.id = r.document_id where r.document_id = ? order by r.id desc""")
                    .param(documentId)
                    .query((rs, i) -> new RunSummary(rs.getLong(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getString(6), rs.getInt(7), (Long) rs.getObject(8), rs.getObject(9, OffsetDateTime.class),
                        Objects.equals(rs.getLong(1), active))).list();
                return new Extraction((String) row[0], (Integer) row[1], (OffsetDateTime) row[2], active, claims, sentiment, runs);
            });
    }

    /** One run in full (raw output and rejections included), if its document is readable. */
    public Optional<Map<String, Object>> run(long runId) {
        return db.sql("""
            select r.* from extraction_run r join research_document d on d.id = r.document_id where r.id = ?""")
            .param(runId).query().listOfRows().stream().findFirst().map(row -> {
                Map<String, Object> out = new LinkedHashMap<>(row);
                for (String k : List.of("options", "raw_output", "rejected_items", "ambiguous_decisions")) {
                    Object v = out.get(k);
                    if (v != null) out.put(k, read(v.toString()));
                }
                return out;
            });
    }

    public record Status(long due, long done, long failed, long runs, long rejectedItems, long acceptedClaims, Map<String, Long> runStatuses) {}

    public Status status(int analysisVersion, Instant now) {
        Map<String, Long> statuses = new TreeMap<>();
        db.sql("select r.status, count(*) from extraction_run r join research_document d on d.id = r.document_id group by r.status")
            .query(rs -> { statuses.put(rs.getString(1), rs.getLong(2)); });
        return new Status(dueCount(analysisVersion, now),
            db.sql("select count(*) from research_document where extraction_status = 'DONE'").query(Long.class).single(),
            db.sql("select count(*) from research_document where extraction_status = 'FAILED'").query(Long.class).single(),
            statuses.values().stream().mapToLong(Long::longValue).sum(),
            db.sql("select coalesce(sum(jsonb_array_length(r.rejected_items)), 0) from extraction_run r join research_document d on d.id = r.document_id")
                .query(Long.class).single(),
            db.sql("select count(*) from claim c join research_document d on d.id = c.document_id and d.active_run_id = c.run_id")
                .query(Long.class).single(),
            statuses);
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
