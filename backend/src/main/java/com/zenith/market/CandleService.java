package com.zenith.market;

import com.zenith.ingestion.jobs.JobRuns;
import com.zenith.ingestion.provider.CandleProvider;
import com.zenith.ingestion.provider.CandleProvider.DailyCandle;
import com.zenith.ingestion.provider.CandleProvider.Market;
import com.zenith.market.CandleStore.CandleView;
import com.zenith.market.CandleStore.Series;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Daily UTC candles (M2.3) for every ACTIVE exchange mapping of current universe members, from each configured exchange
 * (Coinbase, Binance; order in {@code zenith.providers.candles}, the first being the coin's primary series).
 * <ul>
 *   <li>Backfill {@code zenith.candles.backfill-days} (default 365) once per mapping, then only new complete days.</li>
 *   <li>Only complete days are stored; today's forming candle never is. Invalid OHLC rows are rejected, not repaired.</li>
 *   <li>Where two exchanges disagree by more than 2% on a day's close, both candles are marked DISAGREEMENT.</li>
 *   <li>One series failing never stops the others; it is retried on a later run.</li>
 * </ul>
 * Prices stay in the market's quote asset (USD or USDT), never converted. No aggregator quota is used.
 */
@Service
public class CandleService {

    public static final String JOB = "candle-ingest";
    static final LocalTime RUN_AFTER = LocalTime.of(0, 45);
    static final Duration RETRY_AFTER = Duration.ofHours(1);

    private static final Logger log = LoggerFactory.getLogger(CandleService.class);

    private final Map<String, CandleProvider> providers = new LinkedHashMap<>();
    private final CandleStore store;
    private final JobRuns jobs;
    private final Clock clock;
    private final int backfillDays;
    private final ReentrantLock lock = new ReentrantLock();

    public CandleService(List<CandleProvider> all, @Value("${zenith.providers.candles}") List<String> order, CandleStore store,
                         JobRuns jobs, Clock clock, @Value("${zenith.candles.backfill-days:365}") int backfillDays) {
        Map<String, CandleProvider> byKey = new HashMap<>();
        all.forEach(p -> byKey.put(p.providerKey(), p));
        for (String k : order) {
            CandleProvider p = byKey.get(k.trim());
            if (p == null) throw new IllegalStateException("Unknown candle provider '" + k + "' in zenith.providers.candles");
            providers.put(p.providerKey(), p);
        }
        if (backfillDays < 1) throw new IllegalStateException("zenith.candles.backfill-days must be at least 1");
        this.store = store;
        this.jobs = jobs;
        this.clock = clock;
        this.backfillDays = backfillDays;
    }

    public record Report(int series, int requested, int stored, int rejected, int failedSeries, int disagreements,
                         List<String> failures, List<String> rejections) {}

    /** Brings every member series up to yesterday (UTC). Safe to call repeatedly: stored days are never re-requested. */
    public Report ingest() {
        if (!lock.tryLock()) throw new UniverseService.JobBusyException();
        try {
            long run = jobs.start(JOB);
            try {
                Report r = run();
                jobs.succeed(run, r.stored(), r.failedSeries());
                return r;
            } catch (RuntimeException e) {
                jobs.fail(run, e);
                throw e;
            }
        } finally {
            lock.unlock();
        }
    }

    private Report run() {
        LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
        LocalDate yesterday = today.minusDays(1);
        LocalDate start = today.minusDays(backfillDays);
        List<Series> all = store.memberSeries(List.copyOf(providers.keySet()));
        int requested = 0, stored = 0, failed = 0;
        List<String> failures = new ArrayList<>(), rejections = new ArrayList<>();
        for (Series s : all) {
            CandleProvider p = providers.get(s.provider());
            Market market = new Market(s.marketId(), s.symbol(), s.quoteAsset());
            List<LocalDate[]> ranges = new ArrayList<>();
            if (s.lastDay() == null) {
                ranges.add(new LocalDate[]{start, yesterday});
            } else {
                if (s.candlesFrom() == null || s.candlesFrom().isAfter(start)) {
                    ranges.add(new LocalDate[]{start, (s.candlesFrom() == null ? s.lastDay() : s.candlesFrom()).minusDays(1)});
                }
                ranges.add(new LocalDate[]{s.lastDay().plusDays(1), yesterday});
            }
            try {
                long sourceId = store.sourceId(p.sourceName());
                for (LocalDate[] r : ranges) {
                    if (r[0].isAfter(r[1])) continue;
                    requested++;
                    List<DailyCandle> valid = new ArrayList<>();
                    for (DailyCandle c : p.dailyCandles(market, r[0], r[1])) {
                        if (!c.complete() || c.day().isAfter(yesterday) || c.day().isBefore(r[0])) continue;
                        String error = validationError(c);
                        if (error == null) valid.add(c);
                        else rejections.add(s.symbol() + " " + p.sourceName() + " " + c.day() + ": " + error);
                    }
                    stored += store.save(s, sourceId, valid, clock.instant());
                    if (!r[0].isAfter(start)) store.markCoveredFrom(s, start);
                }
            } catch (RuntimeException e) {
                failed++;
                failures.add(s.symbol() + " " + p.sourceName() + " " + s.marketId() + ": " + com.zenith.research.UrlRedaction.redactIn(e.getMessage()));
                log.warn("Candles for {} from {} failed: {}", s.symbol(), p.sourceName(), com.zenith.research.UrlRedaction.redactIn(e.getMessage()));
            }
        }
        int disagreements = store.markDisagreements();
        return new Report(all.size(), requested, stored, rejections.size(), failed, disagreements, failures, rejections);
    }

    /** OHLC consistency. Null means valid. */
    static String validationError(DailyCandle c) {
        if (c.open() == null || c.high() == null || c.low() == null || c.close() == null || c.volumeBase() == null) return "missing field";
        if (c.low().signum() <= 0 || c.open().signum() <= 0 || c.close().signum() <= 0) return "non-positive price";
        if (c.volumeBase().signum() < 0) return "negative volume";
        BigDecimal top = c.open().max(c.close()), bottom = c.open().min(c.close());
        if (c.high().compareTo(top) < 0 || c.low().compareTo(bottom) > 0) return "high/low do not bound open/close";
        return null;
    }

    /** Scheduler step: once per UTC day after 00:45; a run with failed series is retried an hour later. */
    public void tick() {
        Instant now = clock.instant();
        LocalDateTime utc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        if (utc.toLocalTime().isBefore(RUN_AFTER)) return;
        Instant dayStart = utc.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant();
        if (store.cleanRunSince(JOB, dayStart) || store.attemptSince(JOB, now.minus(RETRY_AFTER))) return;
        try {
            log.info("Candles: {}", ingest());
        } catch (UniverseService.JobBusyException e) {
            log.info("Candles skipped: already running");
        } catch (RuntimeException e) {
            log.warn("Candles deferred: {}", com.zenith.research.UrlRedaction.redactIn(e.getMessage()));
        }
    }

    /** A coin's candles from one source (default: the highest-priority source that has any), oldest first. */
    public List<CandleView> candles(long coinId, String source, LocalDate from) {
        String name = source;
        if (name == null) {
            List<String> have = store.sourcesWithCandles(coinId);
            name = providers.values().stream().map(CandleProvider::sourceName).filter(have::contains).findFirst().orElse(null);
            if (name == null) return List.of();
        }
        return store.candles(coinId, name, from == null ? LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).minusDays(backfillDays) : from);
    }
}
