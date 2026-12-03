package com.zenith.research;

import com.zenith.ingestion.jobs.JobRuns;
import com.zenith.ingestion.research.FeedFetchException;
import com.zenith.ingestion.research.FeedFetcher;
import com.zenith.ingestion.research.FeedParser;
import com.zenith.market.UniverseService;
import com.zenith.research.ResearchStore.Feed;
import com.zenith.research.ResearchStore.NewDocument;
import org.jsoup.Jsoup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * M3.1: polls research feeds and stores their items as documents (docs/PHASE3_DESIGN.md §2 steps 1–3, URL level).
 * <ul>
 *   <li>Conditional GET; a feed is due every {@code poll_minutes}, doubled per consecutive failure (max 24 h).</li>
 *   <li>One document per canonical URL; every listing of it by a feed is kept as a sighting, so no feed item is lost.</li>
 *   <li>Only text the feed itself provides is kept (never the article page); HEADLINE_ONLY sources keep title + link.</li>
 *   <li>A failing feed or item never stops the others.</li>
 *   <li>Terms are enforced per source ({@code source.terms_status}): PROHIBITED is never fetched, UNVERIFIED only when
 *       allowed by config, CONDITIONAL (SEC) only with a declared contact, which is sent to that source alone.</li>
 * </ul>
 */
@Service
public class ResearchService {

    public static final String POLL_JOB = "research-poll";
    static final int EXCERPT_CHARS = 400;
    static final int MAX_TEXT_CHARS = 100_000;
    static final Duration MAX_BACKOFF = Duration.ofHours(24);
    static final Duration FUTURE_TOLERANCE = Duration.ofHours(1);

    private static final Logger log = LoggerFactory.getLogger(ResearchService.class);

    private final FeedFetcher fetcher;
    private final ResearchStore store;
    private final JobRuns jobs;
    private final Clock clock;
    private final boolean allowUnverified;
    private final String contact;
    private final ReentrantLock lock = new ReentrantLock();

    public ResearchService(FeedFetcher fetcher, ResearchStore store, JobRuns jobs, Clock clock,
                           @Value("${zenith.research.allow-unverified-terms:false}") boolean allowUnverified,
                           @Value("${zenith.research.contact:}") String contact) {
        this.fetcher = fetcher;
        this.store = store;
        this.jobs = jobs;
        this.clock = clock;
        this.allowUnverified = allowUnverified;
        this.contact = validContact(contact);
        if (contact != null && !contact.isBlank() && this.contact == null) {
            log.warn("ZENITH_RESEARCH_CONTACT ignored: expected \"Name email@domain\"; sources that require identification stay off");
        }
    }

    /** SEC asks for a name and a contact email in the User-Agent. Anything else counts as no contact. */
    static String validContact(String contact) {
        if (contact == null) return null;
        String c = contact.strip();
        return c.matches("[\\p{L}\\p{N}][^@\\r\\n]{0,80}\\s[^\\s@]+@[^\\s@]+\\.[A-Za-z]{2,}") ? c : null;
    }

    /**
     * Why a feed may not be fetched, or null when it may. Enforced on every poll, manual or scheduled: the source's terms
     * status, and also the feed's host, so a prohibited publisher's feed filed under another source is still refused.
     */
    String termsBlock(Feed f, Set<String> prohibitedHosts) {
        if (ResearchStore.hostBlocked(f.url(), prohibitedHosts)) return "feed host belongs to a source whose terms prohibit automated collection";
        return switch (f.termsStatus()) {
            case "PERMITTED" -> null;
            case "CONDITIONAL" -> contact == null ? "terms require an identifying User-Agent: set ZENITH_RESEARCH_CONTACT" : null;
            case "UNVERIFIED" -> allowUnverified ? null : "terms unverified: set ZENITH_RESEARCH_ALLOW_UNVERIFIED=true to poll anyway";
            default -> "terms prohibit automated collection";
        };
    }

    public record FeedResult(long feedId, String source, String url, String outcome, int items, int newDocuments, int rejected,
                             List<String> rejections) {}

    public record PollReport(int feedsPolled, int skippedForTerms, int notModified, int failed, int items, int newDocuments, int rejected,
                             List<FeedResult> feeds) {}

    /** Polls due feeds ({@code force}: every enabled feed). */
    public PollReport poll(boolean force) {
        if (!lock.tryLock()) throw new UniverseService.JobBusyException();
        try {
            long run = jobs.start(POLL_JOB);
            try {
                Instant now = clock.instant();
                List<FeedResult> results = new ArrayList<>();
                Set<String> prohibited = store.prohibitedHosts();
                for (Feed f : store.feeds()) {
                    if (!f.enabled() || !(force || due(f, now))) continue;
                    String blocked = termsBlock(f, prohibited);
                    if (blocked != null) {
                        results.add(new FeedResult(f.id(), f.sourceName(), f.url(), "SKIPPED_TERMS", 0, 0, 0, List.of(blocked)));
                        continue;
                    }
                    try {
                        results.add(pollOne(f));
                    } catch (RuntimeException e) { // e.g. a database error: this feed fails, the others still run
                        String text = UrlRedaction.redactIn(e.getMessage()); // a database error may quote a URL with a token
                        store.feedFailed(f.id(), clock.instant(), e.getClass().getSimpleName() + ": " + text);
                        results.add(new FeedResult(f.id(), f.sourceName(), f.url(), "FAILED", 0, 0, 0, List.of(String.valueOf(text))));
                    }
                }
                int skipped = count(results, "SKIPPED_TERMS");
                PollReport r = new PollReport(results.size() - skipped, skipped, count(results, "NOT_MODIFIED"), count(results, "FAILED"),
                    results.stream().mapToInt(FeedResult::items).sum(), results.stream().mapToInt(FeedResult::newDocuments).sum(),
                    results.stream().mapToInt(FeedResult::rejected).sum(), results);
                jobs.succeed(run, r.newDocuments(), r.failed());
                return r;
            } catch (RuntimeException e) {
                jobs.fail(run, e);
                throw e;
            }
        } finally {
            lock.unlock();
        }
    }

    /** Scheduler step: polls due feeds, if any. */
    public void tick() {
        Instant now = clock.instant();
        Set<String> prohibited = store.prohibitedHosts();
        if (store.feeds().stream().noneMatch(f -> f.enabled() && due(f, now) && termsBlock(f, prohibited) == null)) return;
        try {
            PollReport r = poll(false);
            log.info("Research poll: {} feeds, {} new documents, {} failed", r.feedsPolled(), r.newDocuments(), r.failed());
        } catch (UniverseService.JobBusyException e) {
            log.info("Research poll skipped: already running");
        } catch (RuntimeException e) {
            log.warn("Research poll deferred: {}", UrlRedaction.redactIn(e.getMessage()));
        }
    }

    static boolean due(Feed f, Instant now) {
        if (f.lastPolledAt() == null) return true;
        Duration interval = Duration.ofMinutes(f.pollMinutes()).multipliedBy(1L << Math.min(f.consecutiveFailures(), 10));
        if (interval.compareTo(MAX_BACKOFF) > 0) interval = MAX_BACKOFF;
        return !f.lastPolledAt().plus(interval).isAfter(now);
    }

    private FeedResult pollOne(Feed f) {
        Instant at = clock.instant();
        FeedParser.Feed parsed;
        FeedFetcher.Result fetched;
        try {
            fetched = fetcher.fetch(f.url(), f.etag(), f.lastModified(), "CONDITIONAL".equals(f.termsStatus()) ? contact : null);
            if (fetched.notModified()) {
                store.feedNotModified(f.id(), at);
                return new FeedResult(f.id(), f.sourceName(), f.url(), "NOT_MODIFIED", 0, 0, 0, List.of());
            }
            parsed = FeedParser.parse(fetched.body());
        } catch (RuntimeException e) {
            String reason = FeedFetchException.persistable(e); // fixed reasons only: no host, address or port is persisted or returned
            store.feedFailed(f.id(), at, reason);
            log.warn("Feed {} failed ({}): {}", UrlRedaction.redact(f.url()), reason, UrlRedaction.redactIn(e.getMessage()));
            return new FeedResult(f.id(), f.sourceName(), f.url(), "FAILED", 0, 0, 0, List.of(reason));
        }
        int fresh = 0;
        List<String> rejections = new ArrayList<>();
        for (FeedParser.Item item : parsed.items()) {
            try {
                if (store.saveWithSighting(toDocument(f, parsed.language(), item, at), item.guid(), item.link())) fresh++;
            } catch (RuntimeException e) { // invalid item or a database rejection: reported, never silently dropped
                rejections.add(UrlRedaction.redactIn((item.guid() != null ? item.guid() : String.valueOf(item.link())) + ": " + e.getMessage()));
            }
        }
        store.feedSucceeded(f.id(), at, fetched.etag(), fetched.lastModified(),
            rejections.isEmpty() ? null : rejections.size() + " item(s) rejected, first: " + rejections.getFirst());
        return new FeedResult(f.id(), f.sourceName(), f.url(), "OK", parsed.items().size(), fresh, rejections.size(), rejections);
    }

    /** Validates and normalises one feed item. Throws IllegalArgumentException for items that cannot become a document. */
    NewDocument toDocument(Feed f, String language, FeedParser.Item item, Instant retrievedAt) {
        if (item.link() == null) throw new IllegalArgumentException("item has no link");
        String canonical = UrlCanonicalizer.canonical(item.link(), f.url());
        String title = plain(item.title());
        String text = "HEADLINE_ONLY".equals(f.contentPolicy()) ? null : BoilerplateCleaner.clean(f.sourceName(), title, plain(item.html()));
        if (text != null && text.length() > MAX_TEXT_CHARS) text = text.substring(0, MAX_TEXT_CHARS);
        if (title == null || title.isEmpty()) {
            if (text == null) throw new IllegalArgumentException("item has neither title nor text");
            title = abbreviate(text, 120);
        }
        Instant published = item.publishedAt();
        // A date in the future is not a publication time we can trust: label the retrieval time instead.
        if (published != null && published.isAfter(retrievedAt.plus(FUTURE_TOLERANCE))) published = null;
        String link = item.link().startsWith("http") ? item.link() : canonical;
        return new NewDocument(f.sourceId(), f.id(), link, canonical, UrlCanonicalizer.sha256(canonical), title,
            text == null ? null : abbreviate(text, EXCERPT_CHARS), text, item.author(), language, item.categories(), published,
            retrievedAt, UrlCanonicalizer.sha256(title + "\n" + (text == null ? "" : text)));
    }

    static String plain(String html) {
        if (html == null) return null;
        return Jsoup.parse(html).text().replace(' ', ' ').replaceAll("\\s+", " ").trim();
    }

    static String abbreviate(String s, int max) {
        if (s.length() <= max) return s;
        int cut = s.lastIndexOf(' ', max - 1);
        return s.substring(0, cut > max / 2 ? cut : max - 1) + "…";
    }

    private static int count(List<FeedResult> results, String outcome) {
        return (int) results.stream().filter(r -> r.outcome().equals(outcome)).count();
    }
}
