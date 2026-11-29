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
import com.zenith.research.extraction.ExtractionPrompt.DocumentInput;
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
 * M3.3 extraction (docs/PHASE3_DESIGN.md §8.1): due documents are sent to the configured model in chunks, each answer is
 * checked by {@link ExtractionValidator}, and the run is stored with everything needed to reproduce it.
 * <ul>
 *   <li>A run with an unusable answer (invalid JSON, or more than half its items rejected) is retried once; a second
 *       failure marks the document FAILED with backoff (15 min doubling, up to 24 h).</li>
 *   <li>An unreachable model stops the batch without marking anything; the work waits.</li>
 *   <li>Results are written in one transaction after re-checking the quarantine; runs are never updated.</li>
 * </ul>
 */
@Service
public class ExtractionService {

    public static final String JOB = "research-extraction";
    static final Duration BASE_BACKOFF = Duration.ofMinutes(15);
    static final Duration MAX_BACKOFF = Duration.ofHours(24);
    static final double MAX_REJECTED_SHARE = 0.5;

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
        this.options = Map.of("temperature", temperature, "seed", seed, "num_ctx", numCtx);
    }

    public record DocumentOutcome(long documentId, String outcome, Long runId, int claims, int sentiments, int rejected) {}

    public record Report(int documents, int done, int failed, int skipped, String stoppedBecause, List<DocumentOutcome> outcomes) {}

    /** Extracts up to {@code limit} due documents. */
    public Report process(int limit) {
        return exclusively(() -> run(store.due(ResearchAnalysis.VERSION, clock.instant(), limit)));
    }

    /** Re-extracts one document now with the current prompt, schema and model, whatever its state (it must be readable). */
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
        if (maybe.isEmpty()) return new DocumentOutcome(documentId, "NOT_READABLE", null, 0, 0, 0);
        DocumentInput doc = maybe.get();
        List<Candidate> candidates = store.candidates(documentId);
        ModelInfo model = llm.model(); // unavailable: stop before anything is recorded

        for (int attempt = 1; ; attempt++) {
            Attempt a = attempt(doc, candidates, model);
            boolean usable = a.error == null && a.schemaValid && !tooManyRejected(a);
            boolean last = attempt >= 2 || a.error != null;
            String status = usable ? (a.rejected.stream().anyMatch(ExtractionService::countsAsRejection) ? "PARTIAL" : "OK")
                : last ? "FAILED" : "INVALID";
            Instant next = usable || !last ? null : nextAttempt(documentId);
            RunRecord record = new RunRecord(documentId, attempt, status, model.name(), model.digest(), model.quantization(),
                model.runtimeVersion(), options, doc.sha256(), a.chunks, a.promptTokens, a.outputTokens, a.loadMs, a.promptMs, a.evalMs,
                a.totalMs, a.raw, a.rejected, a.decisions, a.error, a.startedAt, clock.instant(), a.claims, a.sentiments);
            Optional<Long> runId = tx.execute(s -> store.save(record, usable, next));
            if (runId == null || runId.isEmpty()) return new DocumentOutcome(documentId, "QUARANTINED", null, 0, 0, 0);
            if (usable) return new DocumentOutcome(documentId, "DONE", runId.get(), a.claims.size(), a.sentiments.size(), a.rejected.size());
            if (last) {
                log.warn("Extraction of document {} failed: {}", documentId, a.error != null ? a.error : "answer unusable twice");
                return new DocumentOutcome(documentId, "FAILED", runId.get(), 0, 0, a.rejected.size());
            }
        }
    }

    /** One model answer per chunk, validated against the whole document and merged. */
    private static final class Attempt {
        final List<Object> raw = new ArrayList<>();
        final List<Rejection> rejected = new ArrayList<>();
        final List<Claim> claims = new ArrayList<>();
        final List<Sentiment> sentiments = new ArrayList<>();
        final List<Decision> decisions = new ArrayList<>();
        boolean schemaValid = true;
        int items, chunks;
        Integer promptTokens, outputTokens;
        Long loadMs, promptMs, evalMs, totalMs;
        String error;
        Instant startedAt;
    }

    private Attempt attempt(DocumentInput doc, List<Candidate> candidates, ModelInfo model) {
        Attempt a = new Attempt();
        a.startedAt = clock.instant();
        ExtractionValidator validator = new ExtractionValidator(doc.title(), doc.text(), candidates);
        List<String> chunks = ExtractionPrompt.chunks(doc.text());
        a.chunks = chunks.size();
        Set<String> claimKeys = new HashSet<>();
        for (int i = 0; i < chunks.size(); i++) {
            LlmResult result;
            try {
                result = llm.complete(new LlmRequest(ExtractionPrompt.SYSTEM,
                    ExtractionPrompt.user(doc, candidates, chunks.get(i), i + 1, chunks.size()), ExtractionPrompt.SCHEMA, options));
            } catch (LlmUnavailableException e) {
                throw e;
            } catch (RuntimeException e) {
                a.error = e.getClass().getSimpleName() + ": " + e.getMessage();
                return a;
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
                a.schemaValid = false;
                a.rejected.add(new Rejection("answer", i, "not valid JSON", abbreviate(result.content())));
                continue;
            }
            Result r = validator.validate(answer);
            a.schemaValid &= r.schemaValid();
            a.items += r.items();
            int part = i + 1;
            r.rejections().forEach(x -> a.rejected.add(new Rejection(x.kind(), x.index(), "chunk " + part + ": " + x.reason(), x.item())));
            // Overlapping chunks can yield the same item twice: keep the first.
            for (Claim c : r.claims()) {
                String key = c.type() + "|" + c.evidence().field() + "|" + c.evidence().start() + "|" + c.evidence().end();
                if (claimKeys.add(key) && a.claims.size() < ExtractionValidator.MAX_CLAIMS * chunks.size()) a.claims.add(c);
            }
            r.sentiments().stream().filter(s -> a.sentiments.stream().noneMatch(x -> x.coinId() == s.coinId())).forEach(a.sentiments::add);
            r.decisions().stream().filter(d -> a.decisions.stream().noneMatch(x -> x.coinId() == d.coinId())).forEach(a.decisions::add);
        }
        return a;
    }

    /** Field-level notes (a dropped coin, a removed name) do not make an item a rejection. */
    private static boolean countsAsRejection(Rejection r) {
        return !r.kind().equals("claim_coin") && !r.kind().equals("claim_field");
    }

    private static boolean tooManyRejected(Attempt a) {
        long rejected = a.rejected.stream().filter(ExtractionService::countsAsRejection).count();
        return a.items > 0 && (double) rejected / a.items > MAX_REJECTED_SHARE;
    }

    private Instant nextAttempt(long documentId) {
        int failures = store.attempts(documentId);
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
