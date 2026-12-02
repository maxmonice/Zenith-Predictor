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
                a.sentiments, candidates); // the candidates the validator was given: what a later re-validation must use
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
        return attempt(llm, json, options, clock, ExtractionPrompt.CURRENT, doc, candidates);
    }

    /** As above with a given prompt version (the benchmark evaluates versions production does not use yet). */
    static Attempt attempt(LlmClient llm, ObjectMapper json, Map<String, Object> options, Clock clock, ExtractionPrompt.Spec prompt,
                           DocumentInput doc, List<Candidate> candidates) {
        Attempt a = new Attempt();
        a.startedAt = clock.instant();
        ExtractionValidator validator = new ExtractionValidator(doc.title(), doc.text(), candidates, doc.sourceType());
        List<Chunk> chunks = ExtractionPrompt.chunks(doc.text());
        Set<String> claimKeys = new HashSet<>();
        for (Chunk chunk : chunks) {
            if (!a.allChunksAnswered || a.error != null) { // all-or-nothing: the rest are not worth asking
                a.chunks.add(new ChunkResult(chunk.index(), chunk.start(), chunk.end(), "NOT_ATTEMPTED", 0, 0, null));
                continue;
            }
            LlmResult result;
            try {
                result = llm.complete(new LlmRequest(prompt.system(),
                    ExtractionPrompt.user(doc, candidates, chunk.text(), chunk.index() + 1, chunks.size()), prompt.schema(), options));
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

    // ------------------------------------------------------------------ re-validation (docs/M3.3B_REEXTRACTION.md)

    public static final String REVALIDATION_JOB = "research-revalidation";
    /** Documents examined per page, and the most a call examines (at least this, or ten times its limit), so it always ends. */
    static final int PAGE = 50;
    static final int MIN_EXAMINED = 500;

    /** A claim that a re-validation would add or remove, by what identifies it. */
    public record ClaimChange(String text, String type, String field, int start, int end) {}

    /**
     * @param outcome CHANGED, UNCHANGED, REFUSED (with {@code reason}: nothing is ever guessed; a document that cannot be
     *                re-validated faithfully is left exactly as it is and needs a normal extraction) or FAILED (the write failed
     *                and was rolled back; the document is as it was)
     * @param candidatesChangedSince the document's coin candidates today differ from the ones the run was validated with. The
     *                re-validation uses the run's own recorded candidates, so this does not affect its result; it tells a
     *                reader that a fresh extraction would not reproduce it.
     */
    public record DocumentRevalidation(long documentId, Long sourceRunId, String sourceValidatorVersion, String outcome, String reason,
                                       int claimsBefore, int claimsAfter, List<ClaimChange> added, List<ClaimChange> removed,
                                       int sentimentBefore, int sentimentAfter, List<String> sentimentAdded, List<String> sentimentRemoved,
                                       boolean candidatesChangedSince, Long newRunId) {}

    /**
     * @param removalShare removed claims over the current claims of the documents that could be re-validated
     * @param guardTripped the share exceeds {@code maxRemovalShare}: nothing is applied, whatever {@code dryRun} says
     */
    public record RevalidationReport(boolean dryRun, String fingerprint, int considered, int changed, int unchanged, int refused, int failed,
                                     int claimsBefore, int claimsRemoved, int claimsAdded, double removalShare, double maxRemovalShare,
                                     boolean guardTripped, boolean applied, int runsWritten, List<DocumentRevalidation> documents) {}

    /** The model's stored answers served back to {@link #attempt}: no model, no network. */
    private static final class StoredAnswers implements LlmClient {
        private final ModelInfo model;
        private final Iterator<Object> answers;
        private final ObjectMapper json;

        StoredAnswers(ModelInfo model, List<Object> answers, ObjectMapper json) {
            this.model = model;
            this.answers = answers.iterator();
            this.json = json;
        }

        @Override
        public ModelInfo model() {
            return model;
        }

        @Override
        public LlmResult complete(LlmRequest request) {
            if (!answers.hasNext()) throw new IllegalStateException("the stored answers are exhausted");
            Object a = answers.next();
            try {
                String content = a instanceof com.fasterxml.jackson.databind.JsonNode n ? (n.isTextual() ? n.asText() : json.writeValueAsString(n))
                    : a instanceof String s ? s : json.writeValueAsString(a);
                return new LlmResult(content, model, null, null, null, null, null, null);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    record Plan(DocumentRevalidation view, ExtractionStore.SourceRun source, Attempt attempt) {}

    /**
     * Whether {@code removed} claims out of {@code before} exceed the share {@code max}. Decimal, not floating point: the bound
     * is read as written ("0.10" is exactly one tenth), so a share exactly on the bound is allowed and one claim over is not.
     */
    static boolean exceedsRemovalShare(int removed, int before, double max) {
        return java.math.BigDecimal.valueOf(removed).compareTo(java.math.BigDecimal.valueOf(max).multiply(java.math.BigDecimal.valueOf(before))) > 0;
    }

    /**
     * Re-applies the current validator, evidence rules and relevance rules to the stored model answers of documents whose
     * active run was made under other ones. Never calls a model (nor asks which one is configured), never changes a run: an
     * applied document gets a NEW run (origin REVALIDATION, derived from the source run, same answers, same prompt, schema and
     * model provenance, same recorded candidate coins, no token or timing cost) that is promoted by the usual rule; the source run
     * and its claims stay as history. Attempt tracking (latest attempt, backoff) is not touched: no model was attempted.
     *
     * <p>The validator reads the run's own recorded candidate coins, never today's {@code document_coin}, so the result depends
     * on the rules and not on a re-match since the run (every re-analysis rewrites those rows in place, without history).
     *
     * <p>Every document is checked first, with nothing written. It is refused, and left untouched, if its active run is not OK,
     * lacks its stored answers or its candidate coins, if the document text or the chunk boundaries differ from what the run
     * recorded, or if the re-validated answer would be unusable. Refused documents do not use up {@code limit}: a call steps past
     * them, so documents that can never be re-validated cannot starve the ones that can. If the batch would remove more than
     * {@code maxRemovalShare} of the current claims, nothing is applied; raising that bound is the human decision to accept a
     * larger removal and never overrides a refusal. Each applied document is written in its own transaction, after locking its
     * row and confirming the run it re-validated is still the active one; a failure rolls that document back completely and
     * leaves the others as they were.
     *
     * @param dryRun true: compute and report only, write nothing (not even a job record)
     */
    public RevalidationReport revalidate(int limit, boolean dryRun, double maxRemovalShare) {
        if (!(maxRemovalShare >= 0 && maxRemovalShare <= 1)) throw new IllegalArgumentException("maxRemovalShare must be between 0 and 1");
        if (limit < 1) throw new IllegalArgumentException("limit must be at least 1");
        if (!lock.tryLock()) throw new UniverseService.JobBusyException();
        long job = -1;
        try {
            List<Plan> plans = new ArrayList<>();
            int processable = 0, examined = 0, cap = Math.max(MIN_EXAMINED, limit * 10);
            long after = 0;
            while (processable < limit && examined < cap) {
                List<Long> page = store.staleDocuments(after, Math.min(PAGE, cap - examined));
                if (page.isEmpty()) break;
                for (long id : page) {
                    if (processable >= limit) break;
                    Plan p = plan(id);
                    plans.add(p);
                    examined++;
                    after = id;
                    if (!p.view().outcome().equals("REFUSED")) processable++;
                }
            }
            int before = 0, removed = 0, added = 0;
            for (Plan p : plans) {
                if (p.view().outcome().equals("REFUSED")) continue;
                before += p.view().claimsBefore();
                removed += p.view().removed().size();
                added += p.view().added().size();
            }
            double share = before == 0 ? 0 : (double) removed / before;
            boolean tripped = exceedsRemovalShare(removed, before, maxRemovalShare);
            boolean apply = !dryRun && !tripped;
            if (apply) job = jobs.start(REVALIDATION_JOB);
            List<DocumentRevalidation> out = new ArrayList<>();
            int written = 0;
            for (Plan p : plans) {
                DocumentRevalidation v = p.view();
                if (apply && !v.outcome().equals("REFUSED")) {
                    try {
                        Long runId = write(p);
                        if (runId == null) v = with(v, "REFUSED", "the active run or the document text changed, or the document is no longer readable; nothing was written", null);
                        else {
                            written++;
                            v = with(v, v.outcome(), null, runId);
                        }
                    } catch (RuntimeException e) {
                        log.warn("Re-validation of document {} failed and was rolled back", v.documentId(), e);
                        v = with(v, "FAILED", "the write failed and was rolled back (" + e.getClass().getSimpleName() + "); the document is unchanged", null);
                    }
                }
                out.add(v);
            }
            int changed = (int) out.stream().filter(v -> v.outcome().equals("CHANGED")).count(), unchanged = (int) out.stream().filter(v -> v.outcome().equals("UNCHANGED")).count();
            int refused = (int) out.stream().filter(v -> v.outcome().equals("REFUSED")).count(), failed = (int) out.stream().filter(v -> v.outcome().equals("FAILED")).count();
            if (job >= 0) jobs.succeed(job, written, refused + failed);
            return new RevalidationReport(dryRun, ExtractionValidator.fingerprint(), plans.size(), changed, unchanged, refused, failed, before, removed, added,
                share, maxRemovalShare, tripped, apply, written, out);
        } catch (RuntimeException e) {
            if (job >= 0) jobs.fail(job, e);
            throw e;
        } finally {
            lock.unlock();
        }
    }

    private static DocumentRevalidation with(DocumentRevalidation v, String outcome, String reason, Long newRunId) {
        return new DocumentRevalidation(v.documentId(), v.sourceRunId(), v.sourceValidatorVersion(), outcome, reason, v.claimsBefore(), v.claimsAfter(),
            v.added(), v.removed(), v.sentimentBefore(), v.sentimentAfter(), v.sentimentAdded(), v.sentimentRemoved(), v.candidatesChangedSince(), newRunId);
    }

    private static Plan refused(long id, ExtractionStore.SourceRun src, String reason) {
        return new Plan(new DocumentRevalidation(id, src == null ? null : src.runId(), src == null ? null : src.validatorVersion(), "REFUSED", reason,
            0, 0, List.of(), List.of(), 0, 0, List.of(), List.of(), false, null), src, null);
    }

    Plan plan(long id) {
        Optional<ExtractionStore.SourceRun> found;
        try {
            found = store.activeRun(id);
        } catch (ExtractionStore.UnreadableRunException e) {
            return refused(id, null, "the stored run data is unreadable");
        }
        if (found.isEmpty()) return refused(id, null, "no active run");
        ExtractionStore.SourceRun src = found.get();
        if (!src.status().equals("OK")) return refused(id, src, "the active run is not OK");
        if (src.rawOutput() == null || src.rawOutput().size() != src.chunks() || src.chunkResults().size() != src.chunks()) {
            return refused(id, src, "the stored model answers are missing or incomplete");
        }
        if (src.candidates() == null) return refused(id, src, "the candidate coins of the original run were not recorded: needs a new extraction");
        if (src.chunkResults().stream().anyMatch(c -> !c.outcome().equals("OK"))) return refused(id, src, "a chunk of the run did not answer validly");
        Optional<DocumentInput> input = store.input(id);
        if (input.isEmpty()) return refused(id, src, "the document is not readable");
        DocumentInput doc = input.get();
        if (!doc.sha256().equals(src.inputSha256())) return refused(id, src, "the document text changed since the run: needs a new extraction");
        List<Chunk> chunks = ExtractionPrompt.chunks(doc.text());
        boolean sameChunks = chunks.size() == src.chunks();
        for (int i = 0; sameChunks && i < chunks.size(); i++) {
            sameChunks = chunks.get(i).start() == src.chunkResults().get(i).start() && chunks.get(i).end() == src.chunkResults().get(i).end();
        }
        if (!sameChunks) return refused(id, src, "the chunk boundaries differ from the recorded ones: needs a new extraction");

        ModelInfo provenance = new ModelInfo(src.model(), src.modelDigest(), src.quantization(), src.runtimeVersion());
        Attempt a = attempt(new StoredAnswers(provenance, src.rawOutput(), json), json, src.options(), clock, ExtractionPrompt.CURRENT, doc, src.candidates());
        if (!usable(a)) return refused(id, src, "the re-validated answer would be unusable (" + (a.error != null ? a.error : "too many rejected items") + ")");

        Map<String, ExtractionStore.StoredClaim> was = new LinkedHashMap<>();
        store.claimsOfRun(src.runId()).forEach(c -> was.putIfAbsent(c.key(), c));
        Map<String, Claim> now = new LinkedHashMap<>();
        a.claims.forEach(c -> now.putIfAbsent(c.key(), c));
        List<ClaimChange> removed = was.entrySet().stream().filter(e -> !now.containsKey(e.getKey())).map(e -> change(e.getValue())).toList();
        List<ClaimChange> added = now.entrySet().stream().filter(e -> !was.containsKey(e.getKey())).map(e -> change(e.getValue())).toList();
        List<String> sentimentWas = store.sentimentOfRun(src.runId());
        List<String> sentimentNow = a.sentiments.stream().map(s -> s.coinId() + "|" + s.tone() + "|" + s.market() + "|" + s.implication()).sorted().toList();
        List<String> sentimentAdded = sentimentNow.stream().filter(s -> !sentimentWas.contains(s)).toList();
        List<String> sentimentRemoved = sentimentWas.stream().filter(s -> !sentimentNow.contains(s)).toList();
        boolean same = removed.isEmpty() && added.isEmpty() && sentimentAdded.isEmpty() && sentimentRemoved.isEmpty();
        boolean candidatesChanged = !new HashSet<>(src.candidates()).equals(new HashSet<>(store.candidates(id)));
        return new Plan(new DocumentRevalidation(id, src.runId(), src.validatorVersion(), same ? "UNCHANGED" : "CHANGED", null, was.size(), now.size(), added,
            removed, sentimentWas.size(), sentimentNow.size(), sentimentAdded, sentimentRemoved, candidatesChanged, null), src, a);
    }

    private static ClaimChange change(ExtractionStore.StoredClaim c) {
        return new ClaimChange(c.text(), c.type(), c.field(), c.start(), c.end());
    }

    private static ClaimChange change(Claim c) {
        return new ClaimChange(c.text(), c.type(), c.evidence().field(), c.evidence().start(), c.evidence().end());
    }

    /**
     * One document, in its own transaction: lock its row, confirm the re-validated run is still the active one, then the new run, its
     * promotion and the carried-over reversals commit together or not at all. Returns the new run, or null (nothing written) when the
     * active run or the document text changed meanwhile, or the document is no longer readable.
     */
    Long write(Plan p) {
        ExtractionStore.SourceRun src = p.source();
        Attempt a = p.attempt();
        Instant at = clock.instant();
        RunRecord record = new RunRecord(src.documentId(), src.attempt(), "OK", src.model(), src.modelDigest(), src.quantization(), src.runtimeVersion(),
            src.options(), src.inputSha256(), src.chunks(), a.chunks, null, null, null, null, null, null, src.rawOutput(), a.rejected, a.decisions, null,
            at, at, a.claims, a.sentiments, src.promptVersion(), src.promptSha256(), src.schemaVersion(), "REVALIDATION", src.runId(), src.candidates());
        ExtractionStore.Saved saved = tx.execute(s -> {
            if (!Objects.equals(store.lockActiveRun(src.documentId()), src.runId())) return null;
            // The plan checked the text hash before taking the lock. The answers' evidence offsets index the text the run saw, so
            // if the document was edited since, nothing may be written against the new text.
            Optional<DocumentInput> now = store.input(src.documentId());
            if (now.isEmpty() || !now.get().sha256().equals(src.inputSha256())) return null;
            ExtractionStore.Saved sv = store.save(record, null);
            if (sv.runId() != null) store.carryOverReversals(src.runId(), sv.runId());
            return sv;
        });
        return saved == null ? null : saved.runId();
    }

    /**
     * Field-level notes (a dropped coin, a removed name) and relevance outcomes (a claim or sentiment row of a REGULATOR
     * document with no crypto signal, and the BORDERLINE or NONE label) do not make an item a rejection: they must not push
     * the rejected share over the retry threshold, or a document that is simply not about crypto would be retried forever.
     */
    static boolean countsAsRejection(Rejection r) {
        return !Set.of("claim_coin", "claim_field", ExtractionValidator.KIND_CLAIM_RELEVANCE, ExtractionValidator.KIND_SENTIMENT_RELEVANCE,
            ExtractionValidator.KIND_RELEVANCE_NOTE).contains(r.kind());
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
        return b == null ? a : a == null ? b : Integer.valueOf(a + b); // boxed on purpose: "cond ? Integer : int" would unbox a null
    }

    private static Long add(Long a, Long b) {
        return b == null ? a : a == null ? b : Long.valueOf(a + b);
    }

    private static String abbreviate(String s) {
        return s == null ? null : s.length() > 500 ? s.substring(0, 500) + "…" : s;
    }
}
