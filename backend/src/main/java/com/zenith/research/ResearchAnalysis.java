package com.zenith.research;

import com.zenith.ingestion.jobs.JobRuns;
import com.zenith.market.UniverseService;
import com.zenith.research.CoinMatcher.Link;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * M3.2 analysis pass (docs/PHASE3_DESIGN.md §2 steps 3–5), database only, no provider calls. For each document not yet
 * analysed at {@link #VERSION}, oldest first, in its own transaction:
 * <ol>
 *   <li>SimHash; a near-identical document from another publisher within 72 h makes this one its duplicate.</li>
 *   <li>Coin links ({@link CoinMatcher}) against current universe members; re-analysis replaces them.</li>
 *   <li>Event: a duplicate joins its original's event; otherwise the document joins an open event (activity within
 *       48 h) that shares a linked coin and a similar title, or starts one. Event membership is assigned once.</li>
 * </ol>
 * Reads only the {@code research_document} view, so quarantined content never enters analysis.
 */
@Service
public class ResearchAnalysis {

    public static final String JOB = "research-analysis";
    /** Bump when matching or fingerprint rules change: every document is re-analysed (events are kept). */
    public static final int VERSION = 1;
    static final Duration DUPLICATE_WINDOW = Duration.ofHours(72);
    static final Duration EVENT_WINDOW = Duration.ofHours(48);
    static final int BATCH = 500;
    static final int DEFAULT_MAX_PER_TICK = 200;
    static final int MAX_LISTED = 10;

    private static final Logger log = LoggerFactory.getLogger(ResearchAnalysis.class);
    private static final String TIME = "coalesce(published_at, retrieved_at)";

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final JobRuns jobs;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();
    private final int maxPerTick;

    /** {@code maxPerTick} (zenith.analysis.max-documents-per-tick) bounds scheduler ticks only; a value below 1 falls back to the default. */
    public ResearchAnalysis(JdbcClient db, TransactionTemplate tx, JobRuns jobs, Clock clock,
                            @Value("${zenith.analysis.max-documents-per-tick:" + DEFAULT_MAX_PER_TICK + "}") int maxPerTick) {
        this.db = db;
        this.tx = tx;
        this.jobs = jobs;
        this.clock = clock;
        if (maxPerTick < 1) {
            log.warn("zenith.analysis.max-documents-per-tick={} is invalid (must be >= 1); using {}", maxPerTick, DEFAULT_MAX_PER_TICK);
            maxPerTick = DEFAULT_MAX_PER_TICK;
        }
        this.maxPerTick = maxPerTick;
    }

    public record Report(int analysed, int duplicates, int linked, int ambiguous, int eventsCreated, int eventsJoined) {}

    public boolean pending() {
        return db.sql("select exists (select 1 from research_document where analysis_version is null or analysis_version < ?)")
            .param(VERSION).query(Boolean.class).single();
    }

    /**
     * Analyses every pending document. Safe to call repeatedly. Used by the manual endpoints: deliberately unbounded and
     * fail-fast (an operator waits for the whole result and sees the error), unlike the capped, failure-tolerant {@link #tick()}.
     */
    public Report process() {
        return run(Integer.MAX_VALUE, false);
    }

    /**
     * Pending = {@code analysis_version} null or below {@link #VERSION}; each document is committed in its own transaction and
     * stamped with VERSION, so a stopped batch simply resumes with the remaining ones (oldest first). With {@code tolerant}, a
     * document that throws is logged, left pending, and skipped for the rest of this run; it does not count against the cap.
     */
    private Report run(int cap, boolean tolerant) {
        return runCounting(cap, tolerant).report();
    }

    /** Tick outcome: {@code failed} documents threw (attempted once, left pending); {@code remaining} were not attempted (cap reached). */
    record Outcome(Report report, int failed, long remaining) {}

    private Outcome runCounting(int cap, boolean tolerant) {
        if (!lock.tryLock()) throw new UniverseService.JobBusyException();
        try {
            long run = jobs.start(JOB);
            try {
                CoinMatcher matcher = matcher();
                Set<Long> members = memberIds();
                int[] n = new int[6];
                Set<Long> failed = new LinkedHashSet<>();
                Set<String> errorClasses = new TreeSet<>();
                while (n[0] < cap) {
                    // Over-fetch by the failed ids (they stay pending and sort first) so poison documents cannot fill the page.
                    int limit = (int) Math.min(BATCH, (long) cap - n[0]) + failed.size();
                    List<Long> ids = db.sql("select id from research_document where analysis_version is null or analysis_version < ? "
                        + "order by " + TIME + ", id limit ?").params(VERSION, limit).query(Long.class).list();
                    ids.removeAll(failed);
                    if (ids.isEmpty()) break;
                    for (long id : ids) {
                        if (!tolerant) { tx.executeWithoutResult(s -> analyse(id, matcher, members, n)); continue; }
                        try {
                            tx.executeWithoutResult(s -> analyse(id, matcher, members, n));
                        } catch (RuntimeException e) {
                            failed.add(id);
                            errorClasses.add(e.getClass().getSimpleName());
                            // Bounded noise: id and exception class only, and only for the first MAX_LISTED failures; the summary has the rest.
                            if (failed.size() <= MAX_LISTED) log.warn("Research analysis: document {} failed ({}), skipped this run", id, e.getClass().getSimpleName());
                        }
                    }
                }
                Report r = new Report(n[0], n[1], n[2], n[3], n[4], n[5]);
                long remaining = !tolerant ? 0 : db.sql("select count(*) from research_document where analysis_version is null or analysis_version < ?")
                    .param(VERSION).query(Long.class).single() - failed.size();
                if (failed.isEmpty()) jobs.succeed(run, r.analysed(), 0);
                else {
                    String note = (r.analysed() == 0 ? "FAILED" : "PARTIAL") + ": processed " + r.analysed() + ", failed " + failed.size() + " (skipped for the rest of this tick, left pending; ids "
                        + failed.stream().limit(MAX_LISTED).map(String::valueOf).collect(java.util.stream.Collectors.joining(","))
                        + (failed.size() > MAX_LISTED ? ", capped at " + MAX_LISTED : "") + "; " + errorClasses + "), not attempted " + remaining + ", cap " + cap;
                    if (r.analysed() == 0) jobs.failWithNote(run, 0, failed.size(), note);
                    else jobs.succeedWithNote(run, r.analysed(), failed.size(), note);
                }
                return new Outcome(r, failed.size(), remaining);
            } catch (RuntimeException e) {
                jobs.fail(run, e);
                throw e;
            }
        } finally {
            lock.unlock();
        }
    }

    /** Marks every document for re-analysis (after alias or membership changes). Coin links are recomputed; events are kept. */
    public int requestReanalysis() {
        return db.sql("update document set analysis_version = 0 where analysis_version is not null").update();
    }

    private record Doc(long id, long sourceId, String sourceType, String title, String text, Instant time, boolean providerTime,
                       Long feedCoinId, Long eventId) {}

    private void analyse(long id, CoinMatcher matcher, Set<Long> members, int[] n) {
        Doc d = db.sql("""
            select d.id, d.source_id, s.type, d.title, d.text, coalesce(d.published_at, d.retrieved_at), d.published_at is not null,
                   f.coin_id, d.event_id
            from research_document d join source s on s.id = d.source_id join feed f on f.id = d.first_feed_id where d.id = ?""")
            .param(id).query((rs, i) -> new Doc(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getObject(6, OffsetDateTime.class).toInstant(), rs.getBoolean(7), (Long) rs.getObject(8), (Long) rs.getObject(9)))
            .optional().orElse(null);
        if (d == null) return; // quarantined since it was listed

        long simhash = TextFingerprint.simhash(d.title(), d.text());
        Long duplicateOf = db.sql("""
            select coalesce(duplicate_of, id) from research_document
            where id <> :id and source_id <> :source and simhash is not null
              and bit_count((simhash # :hash)::bit(64)) <= :bits
              and coalesce(published_at, retrieved_at) between :from and :to
            order by coalesce(published_at, retrieved_at), id limit 1""")
            .param("id", d.id()).param("source", d.sourceId()).param("hash", simhash).param("bits", TextFingerprint.NEAR_DUPLICATE_BITS)
            .param("from", ts(d.time().minus(DUPLICATE_WINDOW))).param("to", ts(d.time().plus(DUPLICATE_WINDOW)))
            .query(Long.class).optional().orElse(null);
        if (duplicateOf != null) n[1]++;

        db.sql("delete from document_coin where document_id = ?").param(d.id()).update();
        Long official = d.feedCoinId() != null && members.contains(d.feedCoinId()) ? d.feedCoinId() : null;
        List<Link> links = matcher.match(d.title(), d.text(), official);
        for (Link l : links) {
            db.sql("""
                insert into document_coin (document_id, coin_id, status, method, in_title, field, span_start, evidence_span, low_relevance)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(d.id(), l.coinId(), l.status(), l.method(), l.inTitle(), l.field(), l.spanStart(), l.evidenceSpan(), l.lowRelevance())
                .update();
            if (l.status().equals("LINKED")) n[2]++; else n[3]++;
        }

        Long eventId = d.eventId();
        if (eventId == null) {
            if (duplicateOf != null) {
                eventId = db.sql("select event_id from research_document where id = ?").param(duplicateOf).query(Long.class).optional().orElse(null);
                if (eventId != null) n[5]++;
            }
            Set<Long> coins = new HashSet<>();
            links.stream().filter(l -> l.status().equals("LINKED")).forEach(l -> coins.add(l.coinId()));
            if (eventId == null && !coins.isEmpty()) {
                eventId = openEventFor(d, coins);
                if (eventId != null) n[5]++;
                else {
                    eventId = db.sql("""
                        insert into event (title, origin_document_id, first_seen_at, last_seen_at, independent_origin_count, status, updated_at)
                        values (?, ?, ?, ?, 1, 'UNCONFIRMED', ?) returning id""")
                        .params(d.title(), d.id(), ts(d.time()), ts(d.time()), ts(clock.instant())).query(Long.class).single();
                    n[4]++;
                }
            }
        }
        db.sql("update document set simhash = ?, duplicate_of = ?, event_id = ?, analysis_version = ?, analysed_at = ? where id = ?")
            .params(simhash, duplicateOf, eventId, VERSION, ts(clock.instant()), d.id()).update();
        if (eventId != null) refreshEvent(eventId);
        n[0]++;
    }

    /**
     * The open event sharing a linked coin whose member titles are most similar (Jaccard ≥ threshold), if any. Only titles
     * from other publishers count: one publisher's separate items (release v1.0, v1.1; follow-ups) are not one story.
     */
    private Long openEventFor(Doc d, Set<Long> coins) {
        Set<String> tokens = TextFingerprint.titleTokens(d.title());
        record Candidate(long eventId, String title) {}
        List<Candidate> candidates = db.sql("""
            select distinct e.id, m.title from event e
            join research_document m on m.event_id = e.id and m.source_id <> :source
            where e.last_seen_at >= :from and e.first_seen_at <= :to
              and exists (select 1 from research_document x join document_coin c on c.document_id = x.id
                          where x.event_id = e.id and c.status = 'LINKED' and c.coin_id in (:coins))""")
            .param("source", d.sourceId())
            .param("from", ts(d.time().minus(EVENT_WINDOW))).param("to", ts(d.time().plus(EVENT_WINDOW))).param("coins", coins)
            .query((rs, i) -> new Candidate(rs.getLong(1), rs.getString(2))).list();
        Long best = null;
        double bestScore = TextFingerprint.SAME_STORY_JACCARD;
        for (Candidate c : candidates) {
            double score = TextFingerprint.jaccard(tokens, TextFingerprint.titleTokens(c.title()));
            if (score >= bestScore) {
                if (best == null || score > bestScore) best = c.eventId();
                bestScore = score;
            }
        }
        return best;
    }

    /**
     * Recomputes an event from its visible members: time span; origin = earliest member with a publisher timestamp (else
     * earliest); independent origins = distinct publishers among non-duplicates; CONFIRMED with two or more, or with a
     * regulator, or with a project's official feed about its own coin.
     */
    private void refreshEvent(long eventId) {
        db.sql("""
            with m as (
                select d.id, d.source_id, d.title, d.duplicate_of, d.published_at is not null as provider_time,
                       coalesce(d.published_at, d.retrieved_at) as t
                from research_document d where d.event_id = :e),
            origin as (select id, title from m order by provider_time desc, t, id limit 1),
            facts as (
                select min(t) as first_seen, max(t) as last_seen,
                       greatest(count(distinct source_id) filter (where duplicate_of is null), 1) as origins,
                       bool_or(s.type = 'REGULATOR') as regulator,
                       bool_or(s.type = 'OFFICIAL' and exists (
                           select 1 from document dd join feed f on f.id = dd.first_feed_id
                           join document_coin c on c.document_id = dd.id and c.coin_id = f.coin_id and c.status = 'LINKED'
                           where dd.id = m.id)) as official
                from m join source s on s.id = m.source_id)
            update event e set
                title = (select title from origin), origin_document_id = (select id from origin),
                first_seen_at = facts.first_seen, last_seen_at = facts.last_seen, independent_origin_count = facts.origins,
                status = case when e.status = 'CONFLICTING' then 'CONFLICTING'
                              when facts.origins >= 2 or facts.regulator or facts.official then 'CONFIRMED' else 'UNCONFIRMED' end,
                updated_at = :now
            from facts where e.id = :e and facts.first_seen is not null""")
            .param("e", eventId).param("now", ts(clock.instant())).update();
    }

    private CoinMatcher matcher() {
        List<CoinMatcher.Coin> coins = db.sql("""
            select c.id, c.symbol, c.name,
                   coalesce((select array_agg(k.address) from coin_contract k where k.coin_id = c.id), '{}')
            from universe_membership m join coin c on c.id = m.coin_id where m.valid_to is null""")
            .query((rs, i) -> new CoinMatcher.Coin(rs.getLong(1), rs.getString(2), rs.getString(3),
                Arrays.asList((String[]) rs.getArray(4).getArray()))).list();
        List<CoinMatcher.Alias> aliases = db.sql("select coin_symbol, coin_name, alias, kind, ambiguous from coin_alias")
            .query((rs, i) -> new CoinMatcher.Alias(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getBoolean(5)))
            .list();
        return new CoinMatcher(coins, aliases);
    }

    private Set<Long> memberIds() {
        return new HashSet<>(db.sql("select coin_id from universe_membership where valid_to is null").query(Long.class).list());
    }

    /**
     * Scheduler step: analyses at most {@code maxPerTick} pending documents (database only); the rest follow on later ticks. job_run:
     * clean = SUCCEEDED, error null; some documents failed = SUCCEEDED with items_rejected = failed and a PARTIAL note; every attempted
     * document failed = FAILED with the same note. Failed documents stay pending and are retried next tick.
     */
    public void tick() {
        if (!pending()) return;
        try {
            Outcome o = runCounting(maxPerTick, true);
            int processed = o.report().analysed();
            if (o.failed() > 0) {
                log.warn("Research analysis {}: processed {}, failed {} (left pending, retried next tick), not attempted {} (cap {})",
                    processed == 0 ? "FAILED" : "PARTIAL", processed, o.failed(), o.remaining(), maxPerTick);
            } else if (processed > 0) {
                log.info("Research analysis: processed {}, failed 0, not attempted {} (cap {}): {}", processed, o.remaining(), maxPerTick, o.report());
            }
        } catch (UniverseService.JobBusyException e) {
            log.info("Research analysis skipped: already running");
        }
    }

    private static OffsetDateTime ts(Instant i) {
        return i.atOffset(ZoneOffset.UTC);
    }
}
