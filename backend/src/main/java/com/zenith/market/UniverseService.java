package com.zenith.market;

import com.zenith.ingestion.jobs.JobRuns;
import com.zenith.ingestion.provider.CrossCheckProvider;
import com.zenith.ingestion.provider.CrossCheckProvider.CrossCheckRow;
import com.zenith.ingestion.provider.MarketDataProvider;
import com.zenith.ingestion.provider.MarketDataProvider.*;
import com.zenith.ingestion.provider.ProviderUnavailableException;
import com.zenith.ingestion.provider.RequestBudget;
import com.zenith.market.EnrichmentStore.Asset;
import com.zenith.market.EnrichmentStore.Cycle;
import com.zenith.market.UniverseRules.Candidate;
import com.zenith.market.UniverseRules.Decision;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.ResponseStatus;

import java.time.*;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Staged universe ingestion, built for tight provider quotas (CoinPaprika free: 60 requests/hour):
 * <ol>
 *   <li><b>Discovery</b> (2 calls): listing + global → cycle, snapshots, listing-only rules, enrichment queue, BTC/ETH.</li>
 *   <li><b>Enrichment</b> (resumable, prioritized BTC, ETH, then rank): metadata → venues → 30-day volume, each part
 *       committed on its own; stops cleanly when the hourly budget is spent or the provider blocks.</li>
 *   <li><b>Evaluation</b> (database only): {@link UniverseRules} on stored evidence; missing evidence never verifies,
 *       never admits, never removes.</li>
 * </ol>
 * All vendor calls happen outside database transactions, so failures never leave partial state.
 */
@Service
public class UniverseService {

    public static final String DISCOVERY_JOB = "universe-discovery";
    public static final String ENRICHMENT_JOB = "universe-enrichment";
    public static final String SNAPSHOT_JOB = "market-snapshot";
    static final int CROSS_CHECK_DEPTH = 100;
    static final Duration CYCLE_LENGTH = Duration.ofDays(30);
    static final LocalTime SNAPSHOT_AFTER = LocalTime.of(0, 45);

    private static final Logger log = LoggerFactory.getLogger(UniverseService.class);

    private final MarketDataProvider provider;
    private final CrossCheckProvider crossCheck; // may be null when disabled
    private final CandleSourceResolver candles;
    private final MarketStore store;
    private final EnrichmentStore enrichment;
    private final JobRuns jobs;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();

    public UniverseService(MarketDataProvider provider, ObjectProvider<CrossCheckProvider> crossCheck, CandleSourceResolver candles,
                           MarketStore store, EnrichmentStore enrichment, JobRuns jobs, TransactionTemplate tx, Clock clock) {
        this.provider = provider;
        this.crossCheck = crossCheck.getIfAvailable();
        this.candles = candles;
        this.store = store;
        this.enrichment = enrichment;
        this.jobs = jobs;
        this.tx = tx;
        this.clock = clock;
    }

    // =============================================================== discovery

    public record DecisionView(String externalId, String symbol, Integer rank, boolean included, boolean verified, String reason) {}

    public record DiscoveryReport(long cycleId, Instant capturedAt, String provider, int listed, int enrolled,
                                  int excludedAtDiscovery, int identityPending, boolean globalSaved, Map<String, Integer> crossCheck,
                                  int members, List<DecisionView> decisions) {}

    public DiscoveryReport discover() {
        return exclusively(DISCOVERY_JOB, run -> {
            Instant now = clock.instant();
            LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
            requireBudget(2);

            List<MarketRow> rows = provider.topByMarketCap(UniverseRules.CANDIDATE_RANK_MAX);
            GlobalRow global = provider.global();
            CrossCheckFetch cross = fetchCrossCheck();

            record Result(long cycleId, int enrolled, int excluded, int pending, boolean globalOk, Map<String, Integer> crossCounts,
                          List<Decision> decisions) {}
            Result r = tx.execute(status -> {
                long cycleId = enrichment.createCycle(provider.providerKey(), now, rows.size());
                long sourceId = store.sourceId(provider.sourceName());
                Map<String, Integer> crossCounts = new TreeMap<>();
                int enrolled = 0, excluded = 0, pending = 0;
                for (MarketRow m : rows) {
                    String result = discoveryResult(m, today);
                    Long coinId = null;
                    if (m.validationError() == null) {
                        MarketStore.Identity id = store.resolvePrimary(provider.providerKey(), m, null);
                        coinId = id.coinId();
                        if (coinId == null) {
                            pending++;
                        } else {
                            store.updateCoin(coinId, m, null, null);
                            store.saveSnapshot(coinId, m, sourceId, now, now);
                            crossCounts.merge(annotate(coinId, m, sourceId, now, cross), 1, Integer::sum);
                        }
                    }
                    enrichment.enroll(cycleId, provider.providerKey(), m, coinId, priority(m), result, now);
                    if (EnrichmentStore.CANDIDATE.equals(result)) enrolled++; else excluded++;
                }
                boolean globalOk = global.validationError() == null;
                if (globalOk) store.saveGlobal(global, sourceId, now, now);
                return new Result(cycleId, enrolled, excluded, pending, globalOk, crossCounts, evaluate(cycleId, today));
            });
            jobs.succeed(run, r.enrolled(), r.excluded());
            return new DiscoveryReport(r.cycleId(), now, provider.sourceName(), rows.size(), r.enrolled(), r.excluded(), r.pending(),
                r.globalOk(), r.crossCounts(), (int) r.decisions().stream().filter(Decision::included).count(), views(r.decisions()));
        });
    }

    /** Listing-only rules: data validity and listing age (rank is implied by the top-60 request). BTC/ETH always pass. */
    static String discoveryResult(MarketRow m, LocalDate today) {
        if (m.validationError() != null) return "invalid market data: " + m.validationError();
        if (UniverseRules.alwaysIncluded(m)) return EnrichmentStore.CANDIDATE;
        long days = UniverseRules.historyDays(m.listedSince(), today);
        if (days < UniverseRules.MIN_HISTORY_DAYS) return "history " + days + " days < " + UniverseRules.MIN_HISTORY_DAYS;
        return EnrichmentStore.CANDIDATE;
    }

    /** BTC first, ETH second, then market rank. */
    static int priority(MarketRow m) {
        String s = m.symbol() == null ? "" : m.symbol().toUpperCase(Locale.ROOT);
        if (s.equals("BTC")) return 0;
        if (s.equals("ETH")) return 1;
        return 10 + (m.rank() == null ? 9999 : m.rank());
    }

    // =============================================================== enrichment

    public record EnrichmentReport(Long cycleId, int partsCompleted, int partsFailed, int callsRemainingThisHour,
                                   Instant providerBlockedUntil, String stoppedBecause, Progress progress, int members) {}

    public record Progress(int candidates, int complete, int pending, int failed, int notNeeded, int identityPending) {}

    /** Processes queued enrichment until done, budget spent, or provider block. Safe to call repeatedly. */
    public EnrichmentReport enrich() {
        return exclusively(ENRICHMENT_JOB, run -> {
            Optional<Cycle> maybeCycle = enrichment.currentCycle(provider.providerKey());
            if (maybeCycle.isEmpty()) {
                jobs.succeed(run, 0, 0);
                return new EnrichmentReport(null, 0, 0, budgetRemaining(), blockedUntil(), "no discovery yet", null, 0);
            }
            Cycle cycle = maybeCycle.get();
            int done = 0, failed = 0;
            String stopped = "queue empty";
            while (true) {
                Instant now = clock.instant();
                Optional<Asset> next = enrichment.nextDue(cycle.id(), now);
                if (next.isEmpty()) break;
                if (budgetRemaining() <= 0) { stopped = blockedUntil() != null ? "provider block" : "hourly budget spent"; break; }
                try {
                    int[] outcome = enrichAsset(cycle, next.get());
                    done += outcome[0];
                    failed += outcome[1];
                } catch (ProviderUnavailableException e) {
                    stopped = "provider unavailable: " + com.zenith.research.UrlRedaction.redactIn(e.getMessage());
                    break;
                }
                tx.executeWithoutResult(s -> evaluate(cycle.id(), LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)));
                skipUnreachable(cycle);
            }
            resolveCandleSources(cycle);
            Progress progress = progress(cycle.id());
            if (progress.pending() == 0 && progress.failed() == 0) enrichment.completeCycle(cycle.id(), clock.instant());
            jobs.succeed(run, done, failed);
            return new EnrichmentReport(cycle.id(), done, failed, budgetRemaining(), blockedUntil(), stopped, progress,
                store.memberCoinIds(provider.providerKey()).size());
        });
    }

    /** Runs the open parts of one asset in order. Each part is committed on its own. Returns {done, failed}. */
    private int[] enrichAsset(Cycle cycle, Asset start) {
        Asset a = start;
        int done = 0;
        MarketRow row = a.row();
        Long coinId = a.coinId();
        long sourceId = store.sourceId(provider.sourceName());

        // Reused (still fresh) metadata: an excluded category needs no venue or volume calls, as on first fetch.
        if (!open(a.metadataStatus()) && coinId != null && !UniverseRules.alwaysIncluded(row)) {
            String excluded = excludedCategory(store.storedCategories(coinId));
            if (excluded != null) {
                enrichment.markNotNeeded(a.provider(), a.externalId(), "excluded category: " + excluded, "venues", "volume");
                return new int[]{0, 0};
            }
        }

        if (open(a.metadataStatus()) || coinId == null) {
            CoinMetadata meta;
            try {
                meta = provider.metadata(row);
            } catch (ProviderUnavailableException e) {
                throw e;
            } catch (RuntimeException e) {
                enrichment.markFailed(a.provider(), a.externalId(), "metadata", com.zenith.research.UrlRedaction.redactIn(e.getMessage()), clock.instant(), a.attempts());
                return new int[]{0, 1};
            }
            Instant at = clock.instant();
            CoinDetails d = new CoinDetails(meta.categories(), a.listedSince(), null, null, meta.assetType(), meta.contracts(), List.of());
            Long resolved = tx.execute(s -> {
                Long id = start.coinId();
                if (id == null) {
                    MarketStore.Identity identity = store.resolvePrimary(start.provider(), row, d);
                    if (identity.coinId() == null) {
                        enrichment.markNotNeeded(start.provider(), start.externalId(), identity.review(), "metadata", "venues", "volume");
                        return null;
                    }
                    id = identity.coinId();
                    enrichment.setCoin(start.provider(), start.externalId(), id);
                }
                boolean stablecoin = meta.categories().stream().anyMatch(n -> UniverseRules.normalise(n).contains("stablecoin"));
                store.updateCoin(id, row, d, stablecoin);
                store.saveContracts(id, meta.contracts(), sourceId, at);
                store.replaceCategories(id, meta.categories(), sourceId, at);
                enrichment.markDone(start.provider(), start.externalId(), "metadata", at);
                String excluded = excludedCategory(meta.categories());
                if (excluded != null && !UniverseRules.alwaysIncluded(row)) {
                    enrichment.markNotNeeded(start.provider(), start.externalId(), "excluded category: " + excluded, "venues", "volume");
                }
                return id;
            });
            done++;
            if (resolved == null) return new int[]{done, 0};
            coinId = resolved;
            a = enrichment.cycleAssets(cycle.id()).stream().filter(x -> x.externalId().equals(row.externalId())).findFirst().orElseThrow();
        }
        final long id = coinId;

        if (open(a.venuesStatus())) {
            List<Venue> venues;
            try {
                venues = provider.venues(row);
            } catch (ProviderUnavailableException e) {
                throw e;
            } catch (RuntimeException e) {
                enrichment.markFailed(a.provider(), a.externalId(), "venues", com.zenith.research.UrlRedaction.redactIn(e.getMessage()), clock.instant(), a.attempts());
                return new int[]{done, 1};
            }
            Instant at = clock.instant();
            Asset fa = a;
            tx.executeWithoutResult(s -> {
                store.saveVenues(id, venues, sourceId, at);
                enrichment.markDone(fa.provider(), fa.externalId(), "venues", at);
            });
            done++;
        }

        if (open(a.volumeStatus())) {
            LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
            Optional<java.math.BigDecimal> own = enrichment.avgVolumeFromOwnSnapshots(id, sourceId, today);
            java.math.BigDecimal avg;
            String method;
            if (own.isPresent()) {
                avg = own.get();
                method = "OWN_SNAPSHOTS";
            } else {
                try {
                    avg = provider.avgVolume30d(row);
                    method = "PROVIDER_HISTORY";
                } catch (ProviderUnavailableException e) {
                    throw e;
                } catch (RuntimeException e) {
                    enrichment.markFailed(a.provider(), a.externalId(), "volume", com.zenith.research.UrlRedaction.redactIn(e.getMessage()), clock.instant(), a.attempts());
                    return new int[]{done, 1};
                }
            }
            enrichment.markVolume(a.provider(), a.externalId(), avg, method, clock.instant());
            done++;
        }
        return new int[]{done, 0};
    }

    private static boolean open(String status) {
        return "PENDING".equals(status) || "FAILED".equals(status);
    }

    private static String excludedCategory(List<String> categories) {
        for (String c : categories) {
            String n = UniverseRules.normalise(c);
            if (UniverseRules.EXCLUDED_CATEGORY_MARKERS.stream().anyMatch(n::contains)) return c;
        }
        return null;
    }

    /**
     * Ranks follow market cap, and selection takes the top N by market cap. Once N members are verified and every
     * higher-ranked candidate is decided, lower-ranked non-members cannot get in, so their enrichment is skipped.
     */
    private void skipUnreachable(Cycle cycle) {
        List<Asset> assets = enrichment.cycleAssets(cycle.id()).stream().filter(Asset::candidate)
            .sorted(Comparator.comparing(a -> a.rank() == null ? Integer.MAX_VALUE : a.rank())).toList();
        Map<String, LocalDate> members = store.currentMembers(provider.providerKey());
        Set<String> verified = verifiedMembers(cycle);
        int count = 0;
        Integer cutoffRank = null;
        for (Asset a : assets) {
            if (a.needsWork()) return; // an undecided candidate ranks above: cannot conclude yet
            if (verified.contains(a.externalId()) && ++count >= UniverseRules.UNIVERSE_SIZE) { cutoffRank = a.rank(); break; }
        }
        if (cutoffRank == null) return;
        for (Asset a : assets) {
            if (a.rank() != null && a.rank() > cutoffRank && a.needsWork() && !members.containsKey(a.externalId())) {
                enrichment.markNotNeeded(a.provider(), a.externalId(), "outside top " + UniverseRules.UNIVERSE_SIZE
                    + ": " + UniverseRules.UNIVERSE_SIZE + " verified members rank higher", "metadata", "venues", "volume");
            }
        }
    }

    private Set<String> verifiedMembers(Cycle cycle) {
        LocalDate start = LocalDate.ofInstant(cycle.startedAt(), ZoneOffset.UTC);
        Set<String> out = new HashSet<>();
        store.currentMembers(provider.providerKey()).forEach((id, confirmed) -> {
            if (confirmed != null && !confirmed.isBefore(start)) out.add(id);
        });
        return out;
    }

    /** Candle sources for verified members whose venues were fetched this cycle and not yet resolved this cycle. */
    private void resolveCandleSources(Cycle cycle) {
        Set<String> verified = verifiedMembers(cycle);
        List<Asset> due = enrichment.cycleAssets(cycle.id()).stream()
            .filter(a -> verified.contains(a.externalId()) && a.coinId() != null && "DONE".equals(a.venuesStatus())
                && a.venuesSuccessAt() != null && a.venuesSuccessAt().isAfter(clock.instant().minus(EnrichmentStore.MARKET_EVIDENCE_TTL))
                && (a.candlesCheckedAt() == null || a.candlesCheckedAt().isBefore(cycle.startedAt())))
            .toList();
        if (due.isEmpty()) return;
        Map<String, List<Venue>> fresh = new HashMap<>();
        due.forEach(a -> fresh.put(a.externalId(), enrichment.venuesAt(a.coinId(), a.venuesSuccessAt())));
        Map<String, CandleSourceResolver.Resolution> resolved =
            candles.resolve(due.stream().map(Asset::row).toList(), fresh, store.activeCandleMappings(provider.providerKey()));
        Instant at = clock.instant();
        tx.executeWithoutResult(s -> due.forEach(a -> {
            var r = resolved.get(a.externalId());
            if (r == null) return;
            store.applyCandleSources(a.coinId(), r, at);
            if (r.failed().isEmpty()) enrichment.markCandlesChecked(a.provider(), a.externalId(), at); // failures retry next pass
        }));
    }

    // =============================================================== evaluation (database only)

    /** Applies the universe rules to the cycle's stored evidence and updates membership. Must run inside a transaction. */
    List<Decision> evaluate(long cycleId, LocalDate today) {
        Cycle cycle = enrichment.currentCycle(provider.providerKey()).filter(c -> c.id() == cycleId).orElseThrow();
        List<Candidate> candidates = new ArrayList<>();
        List<Decision> listingExcluded = new ArrayList<>();
        Map<String, Long> coinIds = new HashMap<>();
        Map<String, LocalDate> members = store.currentMembers(provider.providerKey());
        for (Asset a : enrichment.cycleAssets(cycleId)) {
            MarketRow m = a.row();
            if (a.coinId() != null) coinIds.put(a.externalId(), a.coinId());
            if (a.candidate()) {
                candidates.add(new Candidate(m, evidence(a, cycle)));
            } else if (a.discoveryResult().startsWith("invalid") && members.containsKey(a.externalId())) {
                // Bad provider data is not evidence against a member: keep it, unverified.
                candidates.add(new Candidate(m, new CoinDetails(null, a.listedSince(), null, null, null, List.of(),
                    List.of("listing data " + a.discoveryResult()))));
            } else {
                listingExcluded.add(new Decision(new Candidate(m, null), false, a.discoveryResult(), false));
            }
        }
        List<Decision> decisions = new ArrayList<>(UniverseRules.decide(candidates, today, members));
        decisions.addAll(listingExcluded);
        Map<Long, String> selected = new LinkedHashMap<>();
        Set<Long> confirmed = new HashSet<>();
        for (Decision d : decisions) {
            Long coinId = coinIds.get(d.candidate().market().externalId());
            if (!d.included() || coinId == null) continue;
            selected.put(coinId, d.reason());
            if (d.confirmed()) confirmed.add(coinId);
        }
        store.applyMembership(selected, confirmed, today);
        return decisions;
    }

    /** Evidence for one asset: only what was verified for this cycle counts; everything else is a named gap. */
    private CoinDetails evidence(Asset a, Cycle cycle) {
        List<String> gaps = new ArrayList<>();
        if (a.coinId() == null) gaps.add("identity pending");
        List<String> categories = null;
        if ("DONE".equals(a.metadataStatus()) && a.coinId() != null) {
            categories = store.storedCategories(a.coinId());
        } else if (!"NOT_NEEDED".equals(a.metadataStatus())) {
            gaps.add("categories: " + pendingReason(a.metadataStatus(), a));
        }
        List<Venue> venues = null;
        Instant freshAfter = clock.instant().minus(EnrichmentStore.MARKET_EVIDENCE_TTL);
        if ("DONE".equals(a.venuesStatus()) && a.venuesSuccessAt() != null && a.venuesSuccessAt().isAfter(freshAfter)) {
            venues = enrichment.venuesAt(a.coinId(), a.venuesSuccessAt());
        } else if (!"NOT_NEEDED".equals(a.venuesStatus())) {
            gaps.add("venues: " + pendingReason(a.venuesStatus(), a));
        }
        java.math.BigDecimal volume = null;
        boolean volumeFresh = "DONE".equals(a.volumeStatus()) && a.volumeSuccessAt() != null && a.volumeSuccessAt().isAfter(freshAfter);
        if (volumeFresh) {
            volume = a.avgVolume30dUsd();
        } else if (!"NOT_NEEDED".equals(a.volumeStatus())) {
            gaps.add("volume history: " + pendingReason(a.volumeStatus(), a));
        }
        // Early-stopped or identity-held assets have every part NOT_NEEDED but no evidence: never verified.
        if (a.candidate() && categories == null && venues == null && !volumeFresh && gaps.isEmpty()) {
            gaps.add("not enriched: " + (a.lastError() == null ? "skipped" : a.lastError()));
        }
        // Volume rule is evaluated only on fresh evidence; "fewer than 30 days" must not fire for an unenriched coin.
        if (!volumeFresh && gaps.stream().noneMatch(g -> g.startsWith("volume history"))) gaps.add("volume history: not enriched");
        return new CoinDetails(categories, a.listedSince(), volume, venues, null, List.of(), gaps);
    }

    private static String pendingReason(String status, Asset a) {
        return "FAILED".equals(status) ? "failed (" + a.lastError() + "), retry at " + a.nextAttemptAt() : "pending enrichment";
    }

    // =============================================================== daily snapshot & scheduling

    public record SnapshotReport(Instant capturedAt, int members, int saved, int rejected, boolean globalSaved,
                                 Map<String, Integer> crossCheck) {}

    /** Daily market + global snapshot for current members (2 calls). Primary data only; an outage leaves a gap. */
    public SnapshotReport snapshot() {
        return exclusively(SNAPSHOT_JOB, run -> {
            Instant now = clock.instant();
            Map<String, Long> members = store.memberCoinIds(provider.providerKey());
            if (members.isEmpty()) {
                jobs.succeed(run, 0, 0);
                return new SnapshotReport(now, 0, 0, 0, false, Map.of());
            }
            requireBudget(2);
            List<MarketRow> rows = provider.markets(members.keySet());
            GlobalRow global = provider.global();
            CrossCheckFetch cross = fetchCrossCheck();
            Map<String, Integer> crossCounts = new TreeMap<>();
            int saved = tx.execute(status -> {
                long sourceId = store.sourceId(provider.sourceName());
                int ok = 0;
                for (MarketRow m : rows) {
                    Long coinId = members.get(m.externalId());
                    if (coinId == null || m.validationError() != null) continue;
                    store.saveSnapshot(coinId, m, sourceId, now, now);
                    crossCounts.merge(annotate(coinId, m, sourceId, now, cross), 1, Integer::sum);
                    ok++;
                }
                if (global.validationError() == null) store.saveGlobal(global, sourceId, now, now);
                return ok;
            });
            boolean globalOk = global.validationError() == null;
            jobs.succeed(run, saved, members.size() - saved + (globalOk ? 0 : 1));
            return new SnapshotReport(now, members.size(), saved, members.size() - saved, globalOk, crossCounts);
        });
    }

    /**
     * Scheduler entry point (every few minutes): discovery when no cycle is younger than 30 days, the daily snapshot
     * once per UTC day after 00:45, then an enrichment pass. Each step defers itself when the budget does not allow it.
     */
    public void tick() {
        Instant now = clock.instant();
        Optional<Cycle> cycle = enrichment.currentCycle(provider.providerKey());
        if ((cycle.isEmpty() || cycle.get().startedAt().isBefore(now.minus(CYCLE_LENGTH))) && budgetRemaining() >= 2) {
            runQuietly("discovery", this::discover);
            cycle = enrichment.currentCycle(provider.providerKey());
        }
        LocalDateTime utc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        if (!utc.toLocalTime().isBefore(SNAPSHOT_AFTER) && !enrichment.hasSnapshotOn(utc.toLocalDate(), provider.sourceName())
            && !store.memberCoinIds(provider.providerKey()).isEmpty() && budgetRemaining() >= 2) {
            runQuietly("snapshot", this::snapshot);
        }
        boolean work = cycle.isPresent() && enrichment.nextDue(cycle.get().id(), now).isPresent() && budgetRemaining() > 0;
        boolean candlesDue = cycle.isPresent() && !"COMPLETE".equals(cycle.get().status())
            && enrichment.nextDue(cycle.get().id(), now).isEmpty();
        if (work || candlesDue) runQuietly("enrichment", this::enrich);
    }

    private void runQuietly(String what, java.util.function.Supplier<?> step) {
        try {
            log.info("Universe {}: {}", what, step.get());
        } catch (JobBusyException e) {
            log.info("Universe {} skipped: another market job is running", what);
        } catch (RuntimeException e) {
            log.warn("Universe {} deferred: {}", what, com.zenith.research.UrlRedaction.redactIn(e.getMessage()));
        }
    }

    // =============================================================== read model

    public List<MarketStore.UniverseEntry> universe() {
        return store.universe(provider.providerKey(), provider.sourceName());
    }

    public Optional<MarketStore.GlobalView> global() {
        return store.latestGlobal(provider.sourceName());
    }

    public List<MarketStore.Review> identityReviews() {
        return store.openReviews();
    }

    public record EnrichmentStatus(Long cycleId, Instant cycleStartedAt, String cycleStatus, int callsRemainingThisHour,
                                   Instant providerBlockedUntil, Progress progress, List<Asset> assets) {}

    public EnrichmentStatus enrichmentStatus() {
        Optional<Cycle> cycle = enrichment.currentCycle(provider.providerKey());
        return cycle.map(c -> new EnrichmentStatus(c.id(), c.startedAt(), c.status(), budgetRemaining(), blockedUntil(),
                progress(c.id()), enrichment.cycleAssets(c.id())))
            .orElse(new EnrichmentStatus(null, null, null, budgetRemaining(), blockedUntil(), null, List.of()));
    }

    private Progress progress(long cycleId) {
        int candidates = 0, complete = 0, pending = 0, failed = 0, notNeeded = 0, identity = 0;
        for (Asset a : enrichment.cycleAssets(cycleId)) {
            if (!a.candidate()) continue;
            candidates++;
            if (a.coinId() == null) identity++;
            List<String> parts = List.of(a.metadataStatus(), a.venuesStatus(), a.volumeStatus());
            if (parts.contains("FAILED")) failed++;
            else if (parts.contains("PENDING")) pending++;
            else if (parts.stream().allMatch("NOT_NEEDED"::equals)) notNeeded++;
            else complete++;
        }
        return new Progress(candidates, complete, pending, failed, notNeeded, identity);
    }

    // =============================================================== helpers

    private int budgetRemaining() {
        return provider.budget().map(RequestBudget::remaining).orElse(Integer.MAX_VALUE);
    }

    private Instant blockedUntil() {
        return provider.budget().flatMap(RequestBudget::blockedUntil).orElse(null);
    }

    private void requireBudget(int calls) {
        int remaining = budgetRemaining();
        if (remaining < calls) {
            throw new ProviderUnavailableException(provider.sourceName() + " budget allows " + remaining + " calls now, " + calls
                + " needed" + (blockedUntil() != null ? "; blocked until " + blockedUntil() : ""), null);
        }
    }

    private static List<DecisionView> views(List<Decision> decisions) {
        return decisions.stream().map(d -> new DecisionView(d.candidate().market().externalId(), d.candidate().market().symbol(),
            d.candidate().market().rank(), d.included(), d.confirmed(), d.reason())).toList();
    }

    private record CrossCheckFetch(List<CrossCheckRow> rows, String error) {}

    private CrossCheckFetch fetchCrossCheck() {
        if (crossCheck == null) return new CrossCheckFetch(null, "cross-check disabled");
        try {
            return new CrossCheckFetch(crossCheck.top(CROSS_CHECK_DEPTH), null);
        } catch (RuntimeException e) {
            return new CrossCheckFetch(null, com.zenith.research.UrlRedaction.redactIn(e.getMessage()));
        }
    }

    /** Writes the annotation and returns its status. Annotation only: nothing reads it back for decisions. */
    private String annotate(long coinId, MarketRow m, long sourceId, Instant capturedAt, CrossCheckFetch cross) {
        String status;
        String note;
        if (cross.rows() == null) {
            status = "UNAVAILABLE";
            note = cross.error();
        } else {
            Optional<CrossCheckRow> match = store.resolveCrossCheck(crossCheck.providerKey(), coinId, m.externalId(),
                m.symbol(), m.name(), cross.rows());
            if (match.isEmpty()) {
                status = "UNMATCHED";
                note = "no unambiguous " + crossCheck.sourceName() + " entry in its top " + CROSS_CHECK_DEPTH;
            } else {
                String[] result = MarketStore.crossCheck(m, match.get(), crossCheck.sourceName());
                status = result[0];
                note = result[1];
            }
        }
        Long crossSourceId = crossCheck == null ? null : store.sourceId(crossCheck.sourceName());
        store.annotateSnapshot(coinId, sourceId, capturedAt, status, note, crossSourceId, clock.instant());
        return status;
    }

    private <T> T exclusively(String jobName, JobBody<T> body) {
        if (!lock.tryLock()) throw new JobBusyException();
        try {
            long run = jobs.start(jobName);
            try {
                return body.run(run);
            } catch (RuntimeException e) {
                jobs.fail(run, e);
                throw e;
            }
        } finally {
            lock.unlock();
        }
    }

    @FunctionalInterface
    private interface JobBody<T> {
        T run(long jobRunId);
    }

    @ResponseStatus(HttpStatus.CONFLICT)
    public static class JobBusyException extends RuntimeException {
        public JobBusyException() {
            super("Another market job is already running");
        }
    }
}
