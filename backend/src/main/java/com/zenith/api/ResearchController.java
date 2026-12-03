package com.zenith.api;

import com.zenith.research.ResearchAnalysis;
import com.zenith.research.ResearchService;
import com.zenith.research.ResearchService.PollReport;
import com.zenith.research.ResearchStore;
import com.zenith.research.extraction.ExtractionStore;
import com.zenith.research.ResearchStore.DocumentView;
import com.zenith.research.ResearchStore.Feed;
import com.zenith.research.ResearchStore.SourceView;
import com.zenith.research.FeedHostPolicy;
import com.zenith.research.FeedUrlGuard;
import com.zenith.research.UrlCanonicalizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Phase 3 research: sources, feeds, documents and ingestion status (docs/PHASE3_DESIGN.md §4). */
@RestController
@RequestMapping("/api/research")
class ResearchController {

    private static final Set<String> KINDS = Set.of("RSS", "ATOM", "GITHUB_RELEASES", "DISCOURSE", "YOUTUBE");
    private static final Set<String> TYPES = Set.of("NEWS", "RESEARCH", "CREATOR", "COMMUNITY", "OFFICIAL", "REGULATOR");

    private final ResearchService research;
    private final ResearchAnalysis analysis;
    private final ResearchStore store;
    private final ExtractionStore extraction;
    private final JdbcClient db;
    private final Clock clock;

    private final FeedHostPolicy feedHosts;

    ResearchController(ResearchService research, ResearchAnalysis analysis, ResearchStore store, ExtractionStore extraction, JdbcClient db,
                       Clock clock, FeedHostPolicy feedHosts) {
        this.feedHosts = feedHosts;
        this.extraction = extraction;
        this.research = research;
        this.analysis = analysis;
        this.store = store;
        this.db = db;
        this.clock = clock;
    }

    record SourceWithFeeds(SourceView source, List<Feed> feeds) {}

    /** Research sources with licence notes and content policy, and their feeds with health. */
    @GetMapping("/sources")
    List<SourceWithFeeds> sources() {
        List<Feed> feeds = store.feeds();
        return store.sources().stream().map(s -> new SourceWithFeeds(s, feeds.stream().filter(f -> f.sourceId() == s.id()).toList())).toList();
    }

    /** Newest first. {@code from} defaults to 7 days ago; at most 500 rows. {@code coinId}: documents LINKED to that coin. */
    @GetMapping("/documents")
    List<DocumentView> documents(@RequestParam(required = false) String sourceType, @RequestParam(required = false) Long sourceId,
                                 @RequestParam(required = false) Long coinId,
                                 @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                 @RequestParam(required = false) String q, @RequestParam(defaultValue = "100") int limit) {
        if (sourceType != null && !TYPES.contains(sourceType)) throw new IllegalArgumentException("Unknown source type " + sourceType);
        return store.documents(sourceType, sourceId, coinId, since(from), q, Math.clamp(limit, 1, 500));
    }

    /** The document detail (unchanged fields) plus its AI extraction: claims and sentiment of the active run, and every run. */
    record DocumentResponse(@com.fasterxml.jackson.annotation.JsonUnwrapped ResearchStore.DocumentDetail detail,
                            ExtractionStore.Extraction extraction) {}

    /** One document with its feed sightings, coin links (matched text and offset) and extraction. */
    @GetMapping("/documents/{id}")
    ResponseEntity<DocumentResponse> document(@PathVariable long id) {
        return ResponseEntity.of(store.document(id).map(d -> new DocumentResponse(d, extraction.extraction(id, ResearchAnalysis.VERSION).orElse(null))));
    }

    /** Events (one story across publishers), latest activity first. {@code coinId}: events about that coin. */
    @GetMapping("/events")
    List<ResearchStore.EventView> events(@RequestParam(required = false) Long coinId,
                                         @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                         @RequestParam(defaultValue = "50") int limit) {
        return store.events(coinId, since(from), Math.clamp(limit, 1, 200));
    }

    @GetMapping("/events/{id}")
    ResponseEntity<ResearchStore.EventDetail> event(@PathVariable long id) {
        return ResponseEntity.of(store.event(id));
    }

    /** Runs the analysis pass now (deduplication, coin links, events; database only). */
    @PostMapping("/analyze")
    ResearchAnalysis.Report analyze() {
        return analysis.process();
    }

    /** Re-analyses every document with the current aliases and members (after a universe change); events are kept. */
    @PostMapping("/reanalyze")
    ResearchAnalysis.Report reanalyze() {
        analysis.requestReanalysis();
        return analysis.process();
    }

    private Instant since(LocalDate from) {
        return from != null ? from.atStartOfDay(ZoneOffset.UTC).toInstant() : clock.instant().minus(Duration.ofDays(7));
    }

    /** {@code documents} counts usable documents; {@code quarantined} those held back because their source's terms prohibit collection. */
    record Status(long documents, long quarantined, int feeds, int feedsEnabled, int feedsFailing, List<Map<String, Object>> lastRuns) {}

    @GetMapping("/status")
    Status status() {
        List<Feed> feeds = store.feeds();
        List<Map<String, Object>> runs = db.sql("""
            select status, started_at, finished_at, items_ok, items_rejected, error from job_run
            where job_name = ? order by started_at desc limit 5""").param(ResearchService.POLL_JOB).query().listOfRows();
        return new Status(store.documentCount(), store.quarantinedCount(), feeds.size(), (int) feeds.stream().filter(Feed::enabled).count(),
            (int) feeds.stream().filter(f -> f.enabled() && f.consecutiveFailures() > 0).count(), runs);
    }

    /** Polls every enabled feed now (the scheduler polls only due feeds), then analyses what arrived. */
    @PostMapping("/poll")
    PollReport poll() {
        PollReport r = research.poll(true);
        if (analysis.pending()) analysis.process();
        return r;
    }

    record NewFeed(String source, String kind, String url, Long coinId, Integer pollMinutes) {}

    @PostMapping("/feeds")
    ResponseEntity<Feed> addFeed(@RequestBody NewFeed f) {
        if (f.kind() == null || !KINDS.contains(f.kind())) throw new IllegalArgumentException("kind must be one of " + KINDS);
        if (f.url() == null) throw new IllegalArgumentException("url is required");
        UrlCanonicalizer.canonical(f.url(), null); // http(s) and well-formed, or 400
        SourceView source = store.sources().stream().filter(s -> s.name().equals(f.source())).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Unknown research source '" + f.source() + "'"));
        if ("PROHIBITED".equals(source.termsStatus())) {
            throw new IllegalArgumentException(source.name() + "'s terms prohibit automated collection");
        }
        if (ResearchStore.hostBlocked(f.url(), store.prohibitedHosts())) {
            throw new IllegalArgumentException("That host belongs to a source whose terms prohibit automated collection");
        }
        FeedUrlGuard.check(f.url().trim(), feedHosts);
        long sourceId = source.id();
        int minutes = f.pollMinutes() == null ? 30 : validInterval(f.pollMinutes());
        long id = store.addFeed(sourceId, f.kind(), f.url().trim(), f.coinId(), minutes);
        return ResponseEntity.status(HttpStatus.CREATED).body(store.feed(id).orElseThrow());
    }

    record FeedChange(Boolean enabled, Integer pollMinutes) {}

    @PatchMapping("/feeds/{id}")
    Feed updateFeed(@PathVariable long id, @RequestBody FeedChange c) {
        store.feed(id).orElseThrow(() -> new IllegalArgumentException("Unknown feed " + id));
        if (c.pollMinutes() != null) validInterval(c.pollMinutes());
        store.updateFeed(id, c.enabled(), c.pollMinutes());
        return store.feed(id).orElseThrow();
    }

    private static int validInterval(int minutes) {
        if (minutes < 5 || minutes > 10080) throw new IllegalArgumentException("pollMinutes must be between 5 and 10080");
        return minutes;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", com.zenith.research.UrlRedaction.redactIn(e.getMessage())));
    }

    @ExceptionHandler({DuplicateKeyException.class, org.springframework.dao.DataIntegrityViolationException.class})
    ResponseEntity<Map<String, String>> conflict(RuntimeException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "Rejected by the database (duplicate URL or invalid value)"));
    }
}
