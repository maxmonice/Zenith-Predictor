package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zenith.ingestion.jobs.JobRuns;
import com.zenith.llm.LlmClient;
import com.zenith.llm.LlmClient.LlmRequest;
import com.zenith.llm.LlmClient.LlmResult;
import com.zenith.llm.LlmClient.ModelInfo;
import com.zenith.llm.LlmUnavailableException;
import com.zenith.market.UniverseService;
import com.zenith.research.ResearchAnalysis;
import com.zenith.research.extraction.ExtractionPrompt.Chunk;
import com.zenith.research.extraction.ExtractionPrompt.DocumentInput;
import com.zenith.research.extraction.ExtractionStore.ChunkResult;
import com.zenith.research.extraction.ExtractionStore.RunRecord;
import com.zenith.research.extraction.ExtractionValidator.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * M3.3 extraction (docs/PHASE3_DESIGN.md §8.1, M3.3a.1). Due documents are sent to the configured model chunk by chunk,
 * each answer is checked by {@link ExtractionValidator} against the chunk the model saw, and the run is stored with
 * everything needed to reproduce it.
 *
 * <p><b>Chunk processing is all-or-nothing.</b> If any chunk's call fails or its answer is not usable JSON, the attempt
 * is unusable and nothing from the other chunks is kept; each chunk's outcome is recorded in {@code chunk_results}.
 * Individual items rejected by the validator do not make a run partial: a run whose chunks all answered is OK, with its
 * rejections listed, unless more than half of all items were rejected (then the answer is unusable). An unusable
 * attempt is retried once; a second failure is recorded as FAILED with backoff (15 min doubling, up to 24 h). New runs
 * are therefore OK, INVALID or FAILED; PARTIAL is reserved for a future policy that keeps successful chunks (and labels
 * validator-v1 runs).
 *
 * <p>Promotion to the document's active run is decided and written by {@link ExtractionStore#save} in one transaction.
 */
@Service
public class ExtractionService {

    public static final String JOB = "research-extraction";
    static final Duration BASE_BACKOFF = Duration.ofMinutes(15);
    static final Duration MAX_BACKOFF = Duration.ofHours(24);
    static final double MAX_REJECTED_SHARE = 0.5;
    static final int MAX_ATTEMPTS = 2;

    private static final Logger log = LoggerFactory.getLogger(ExtractionService.class);

    private final LlmClient llm;
    private final ExtractionStore store;
    private final JobRuns jobs;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;
    private final Map<String, Object> options;
    private final ReentrantLock lock = new ReentrantLock();

    public ExtractionService(LlmClient llm, ExtractionStore store, JobRuns jobs, TransactionTemplate tx, ObjectMapper json, Clock clock,
                             @Value("${zenith.llm.temperature:0}") double temperature, @Value("${zenith.llm.seed:7}") int seed,
                             @Value("${zenith.llm.num-ctx:8192}") int numCtx) {
        this.llm = llm;
        this.store = store;
        this.jobs = jobs;
        this.tx = tx;
        this.json = json;
        this.clock = clock;
        this.options = options(temperature, seed, numCtx);
    }

    /** The generation options as sent to the model and recorded with each run (defaults: 0, 7, 8192). */
    static Map<String, Object> options(double temperature, int seed, int numCtx) {
        return Map.of("temperature", temperature, "seed", seed, "num_ctx", numCtx);
    }

    public record DocumentOutcome(long documentId, String outcome, Long runId, boolean promoted, int claims, int sentiments, int rejected) {}

    public record Report(int documents, int done, int failed, int skipped, String stoppedBecause, List<DocumentOutcome> outcomes) {}

    /** Extracts up to {@code limit} due documents (never-extracted ones, and failed ones whose retry time has passed). */
    public Report process(int limit) {
        return exclusively(() -> run(store.due(ResearchAnalysis.VERSION, clock.instant(), limit)));
    }

    /** Re-extracts one document now with the current prompt, schema and model. The previous active run stays unless the new one is OK. */
    public Report extract(long documentId) {
        return exclusively(() -> run(List.of(documentId)));
    }

    private Report exclusively(java.util.function.Supplier<Report> body) {
        if (!lock.tryLock()) throw new UniverseService.JobBusyException();
        try {
            long run = jobs.start(JOB);
            try {
                Report r = body.get();
                jobs.succeed(run, r.done(), r.failed());
                return r;
            } catch (RuntimeException e) {
                jobs.fail(run, e);
                throw e;
            }
        } finally {
            lock.unlock();
        }
    }

    private Report run(List<Long> ids) {
        List<DocumentOutcome> outcomes = new ArrayList<>();
        String stopped = null;
        for (long id : ids) {
            try {
                outcomes.add(extractOne(id));
            } catch (LlmUnavailableException e) {
                stopped = "model unavailable: " + e.getMessage();
                break;
            }
        }
        int done = (int) outcomes.stream().filter(o -> o.outcome().equals("DONE")).count();
        int failed = (int) outcomes.stream().filter(o -> o.outcome().equals("FAILED")).count();
        return new Report(outcomes.size(), done, failed, outcomes.size() - done - failed, stopped, outcomes);
    }

    private DocumentOutcome extractOne(long documentId) {
        Optional<DocumentInput> maybe = store.input(documentId);
        if (maybe.isEmpty()) return new DocumentOutcome(documentId, "NOT_READABLE", null, false, 0, 0, 0);
        DocumentInput doc = maybe.get();
        List<Candidate> candidates = store.candidates(documentId);
        ModelInfo model = llm.model(); // unavailable: stop before anything is recorded

        for (int attempt = 1; ; attempt++) {
            Attempt a = attempt(llm, json, options, clock, doc, candidates);
            boolean usable = usable(a);
            boolean last = attempt >= MAX_ATTEMPTS || a.error != null;
            String status = usable ? "OK" : last ? "FAILED" : "INVALID";
            Instant next = usable || !last ? null : nextAttempt(documentId);
            RunRecord record = new RunRecord(documentId, attempt, status, model.name(), model.digest(), model.quantization(),
                model.runtimeVersion(), options, doc.sha256(), a.chunks.size(), a.chunks, a.promptTokens, a.outputTokens, a.loadMs,
                a.promptMs, a.evalMs, a.totalMs, a.raw, a.rejected, a.decisions, a.error, a.startedAt, clock.instant(), a.claims,
                a.sentiments);
            ExtractionStore.Saved saved = tx.execute(s -> store.save(record, next));
            if (saved == null || saved.runId() == null) return new DocumentOutcome(documentId, "QUARANTINED", null, false, 0, 0, 0);
            if (usable) {
                return new DocumentOutcome(documentId, "DONE", saved.runId(), saved.promoted(), a.claims.size(), a.sentiments.size(),
                    (int) a.rejected.stream().filter(ExtractionService::countsAsRejection).count());
            }
            if (last) {
                log.warn("Extraction of document {} failed: {}", documentId, a.error != null ? a.error : "answer unusable twice");
                return new DocumentOutcome(documentId, "FAILED", saved.runId(), false, 0, 0, a.rejected.size());
            }
        }
    }

    /**
     * All chunks of one attempt, validated against the chunk each answer came from, merged deterministically. Package
     * visible so the M3.3b benchmark runs exactly this code without the store.
     */
    static final class Attempt {
        final List<Object> raw = new ArrayList<>();
        final List<Rejection> rejected = new ArrayList<>();
        final List<Claim> claims = new ArrayList<>();
        final List<Sentiment> sentiments = new ArrayList<>();
        final List<Decision> decisions = new ArrayList<>();
        final List<ChunkResult> chunks = new ArrayList<>();
        boolean allChunksAnswered = true;
        int items;
        Integer promptTokens, outputTokens;
        Long loadMs, promptMs, evalMs, totalMs;
        String error;
        Instant startedAt;
    }

    /** Whether production would keep this attempt (status OK): every chunk answered with valid JSON and at most half rejected. */
    static boolean usable(Attempt a) {
        return a.error == null && a.allChunksAnswered && !tooManyRejected(a);
    }

    /** One attempt over every chunk. Touches no database; throws {@link LlmUnavailableException} when the model is unreachable. */
    static Attempt attempt(LlmClient llm, ObjectMapper json, Map<String, Object> options, Clock clock, DocumentInput doc,
                           List<Candidate> candidates) {
        Attempt a = new Attempt();
        a.startedAt = clock.instant();
        ExtractionValidator validator = new ExtractionValidator(doc.title(), doc.text(), candidates);
        List<Chunk> chunks = ExtractionPrompt.chunks(doc.text());
        Set<String> claimKeys = new HashSet<>();
        for (Chunk chunk : chunks) {
            if (!a.allChunksAnswered || a.error != null) { // all-or-nothing: the rest are not worth asking
                a.chunks.add(new ChunkResult(chunk.index(), chunk.start(), chunk.end(), "NOT_ATTEMPTED", 0, 0, null));
                continue;
            }
            LlmResult result;
            try {
                result = llm.complete(new LlmRequest(ExtractionPrompt.SYSTEM,
                    ExtractionPrompt.user(doc, candidates, chunk.text(), chunk.index() + 1, chunks.size()), ExtractionPrompt.SCHEMA, options));
            } catch (LlmUnavailableException e) {
                throw e;
            } catch (RuntimeException e) {
                a.error = "chunk " + chunk.index() + ": " + e.getClass().getSimpleName() + ": " + e.getMessage();
                a.chunks.add(new ChunkResult(chunk.index(), chunk.start(), chunk.end(), "CALL_FAILED", 0, 0, a.error));
                continue;
            }
            a.promptTokens = add(a.promptTokens, result.promptTokens());
            a.outputTokens = add(a.outputTokens, result.outputTokens());
            a.loadMs = add(a.loadMs, result.loadMs());
            a.promptMs = add(a.promptMs, result.promptMs());
            a.evalMs = add(a.evalMs, result.evalMs());
            a.totalMs = add(a.totalMs, result.totalMs());
            JsonNode answer;
            try {
                answer = json.readTree(result.content());
                a.raw.add(answer);
            } catch (Exception e) {
                a.raw.add(result.content());
                a.allChunksAnswered = false;
                a.rejected.add(new Rejection("answer", chunk.index(), "chunk " + chunk.index() + ": not valid JSON", abbreviate(result.content())));
                a.chunks.add(new ChunkResult(chunk.index(), chunk.start(), chunk.end(), "INVALID_JSON", 0, 0, null));
                continue;
            }
            Result r = validator.validate(answer, chunk.ref());
            int rejectedHere = (int) r.rejections().stream().filter(ExtractionService::countsAsRejection).count();
            a.chunks.add(new ChunkResult(chunk.index(), chunk.start(), chunk.end(), r.schemaValid() ? "OK" : "SCHEMA_INVALID", r.items(),
                rejectedHere, null));
            if (!r.schemaValid()) a.allChunksAnswered = false;
            a.items += r.items();
            r.rejections().forEach(x -> a.rejected.add(new Rejection(x.kind(), x.index(), "chunk " + chunk.index() + ": " + x.reason(), x.item())));
            // Overlapping chunks can return the same claim (same wording, type and passage): keep the first, in chunk order.
            for (Claim c : r.claims()) if (claimKeys.add(c.key())) a.claims.add(c);
            r.sentiments().stream().filter(s -> a.sentiments.stream().noneMatch(x -> x.coinId() == s.coinId())).forEach(a.sentiments::add);
            r.decisions().stream().filter(d -> a.decisions.stream().noneMatch(x -> x.coinId() == d.coinId())).forEach(a.decisions::add);
        }
        return a;
    }

    /** Field-level notes (a dropped coin, a removed name) do not make an item a rejection. */
    static boolean countsAsRejection(Rejection r) {
        return !r.kind().equals("claim_coin") && !r.kind().equals("claim_field");
    }

    private static boolean tooManyRejected(Attempt a) {
        long rejected = a.rejected.stream().filter(ExtractionService::countsAsRejection).count();
        return a.items > 0 && (double) rejected / a.items > MAX_REJECTED_SHARE;
    }

    private Instant nextAttempt(long documentId) {
        int failures = store.consecutiveFailures(documentId);
        Duration wait = BASE_BACKOFF.multipliedBy(1L << Math.min(failures, 10));
        return clock.instant().plus(wait.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : wait);
    }

    private static Integer add(Integer a, Integer b) {
        return b == null ? a : a == null ? b : a + b;
    }

    private static Long add(Long a, Long b) {
        return b == null ? a : a == null ? b : a + b;
    }

    private static String abbreviate(String s) {
        return s == null ? null : s.length() > 500 ? s.substring(0, 500) + "…" : s;
    }
}
