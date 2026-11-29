package com.zenith.market;

import com.zenith.ingestion.provider.MarketDataProvider.MarketRow;
import com.zenith.ingestion.provider.MarketDataProvider.Venue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

/** SQL for universe cycles, per-asset enrichment state and the stored evidence enrichment produces. */
@Repository
public class EnrichmentStore {

    public static final String CANDIDATE = "CANDIDATE";
    /** Classification changes rarely; tags/contracts younger than this are reused instead of re-fetched. */
    public static final Duration METADATA_TTL = Duration.ofDays(90);
    /** Venue lists and 30-day volume count as current evidence for this long; older evidence is a gap, never verified. */
    public static final Duration MARKET_EVIDENCE_TTL = Duration.ofDays(7);

    private final JdbcClient db;

    public EnrichmentStore(JdbcClient db) {
        this.db = db;
    }

    public record Cycle(long id, String provider, Instant startedAt, int candidates, String status) {}

    /**
     * Opens a new cycle and supersedes the provider's open one. Must run inside a transaction: the advisory lock
     * serialises concurrent discoveries (also across instances), and a partial unique index allows one ENRICHING row.
     */
    public long createCycle(String provider, Instant startedAt, int candidates) {
        db.sql("select 1 from (select pg_advisory_xact_lock(hashtext('universe_cycle:' || ?))) l").param(provider).query(Integer.class).single();
        db.sql("update universe_cycle set status = 'SUPERSEDED', superseded_at = ? where provider = ? and status = 'ENRICHING'")
            .params(ts(startedAt), provider).update();
        return db.sql("insert into universe_cycle (provider, started_at, candidates, status) values (?, ?, ?, 'ENRICHING') returning id")
            .params(provider, ts(startedAt), candidates).query(Long.class).single();
    }

    public Optional<Cycle> currentCycle(String provider) {
        return db.sql("select id, provider, started_at, candidates, status from universe_cycle where provider = ? order by id desc limit 1")
            .param(provider).query((rs, i) -> new Cycle(rs.getLong(1), rs.getString(2), rs.getObject(3, OffsetDateTime.class).toInstant(),
                rs.getInt(4), rs.getString(5))).optional();
    }

    public void completeCycle(long cycleId, Instant at) {
        db.sql("update universe_cycle set status = 'COMPLETE', completed_at = ? where id = ? and status = 'ENRICHING'")
            .params(ts(at), cycleId).update();
    }

    /** Enrolls (or re-enrolls) an asset into a cycle with fresh listing facts. Last-success timestamps are kept. */
    public void enroll(long cycleId, String provider, MarketRow m, Long coinId, int priority, String discoveryResult, Instant now) {
        boolean candidate = CANDIDATE.equals(discoveryResult);
        db.sql("""
            insert into asset_enrichment (provider, external_id, cycle_id, coin_id, symbol, name, rank, price_usd, market_cap_usd,
                listed_since, priority, discovery_result, metadata_status, venues_status, volume_status, updated_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now())
            on conflict (provider, external_id) do update set
                cycle_id = excluded.cycle_id, coin_id = coalesce(excluded.coin_id, asset_enrichment.coin_id),
                symbol = excluded.symbol, name = excluded.name, rank = excluded.rank, price_usd = excluded.price_usd,
                market_cap_usd = excluded.market_cap_usd, listed_since = excluded.listed_since, priority = excluded.priority,
                discovery_result = excluded.discovery_result,
                -- metadata is reused while younger than the TTL and identity is known; venues/volume are per cycle
                metadata_status = case when excluded.metadata_status = 'NOT_NEEDED' then 'NOT_NEEDED'
                    when asset_enrichment.metadata_success_at > ? and coalesce(excluded.coin_id, asset_enrichment.coin_id) is not null
                        then 'DONE' else 'PENDING' end,
                venues_status = case when excluded.venues_status = 'NOT_NEEDED' then 'NOT_NEEDED'
                    when asset_enrichment.venues_success_at > ? and coalesce(excluded.coin_id, asset_enrichment.coin_id) is not null
                        then 'DONE' else 'PENDING' end,
                volume_status = case when excluded.volume_status = 'NOT_NEEDED' then 'NOT_NEEDED'
                    when asset_enrichment.volume_success_at > ? and coalesce(excluded.coin_id, asset_enrichment.coin_id) is not null
                        then 'DONE' else 'PENDING' end,
                attempts = 0, next_attempt_at = null, last_error = null, updated_at = now()""")
            .params(provider, m.externalId(), cycleId, coinId, m.symbol().toUpperCase(Locale.ROOT), m.name(), m.rank(),
                m.priceUsd(), m.marketCapUsd(), m.listedSince(), priority, discoveryResult,
                candidate ? "PENDING" : "NOT_NEEDED", candidate ? "PENDING" : "NOT_NEEDED", candidate ? "PENDING" : "NOT_NEEDED",
                ts(now.minus(METADATA_TTL)), ts(now.minus(MARKET_EVIDENCE_TTL)), ts(now.minus(MARKET_EVIDENCE_TTL)))
            .update();
    }

    public record Asset(String provider, String externalId, long cycleId, Long coinId, String symbol, String name, Integer rank,
                        BigDecimal priceUsd, BigDecimal marketCapUsd, LocalDate listedSince, int priority, String discoveryResult,
                        String metadataStatus, Instant metadataSuccessAt, String venuesStatus, Instant venuesSuccessAt,
                        String volumeStatus, Instant volumeSuccessAt, BigDecimal avgVolume30dUsd, String volumeMethod,
                        Instant candlesCheckedAt, int attempts, Instant nextAttemptAt, String lastError) {

        public boolean candidate() { return CANDIDATE.equals(discoveryResult); }

        public boolean needsWork() {
            return candidate() && (open(metadataStatus) || open(venuesStatus) || open(volumeStatus));
        }

        private static boolean open(String status) { return "PENDING".equals(status) || "FAILED".equals(status); }

        /** Listing facts as a market row (supplies are not needed by the rules, so no supply basis is claimed). */
        public MarketRow row() {
            return new MarketRow(externalId, symbol, name, priceUsd, marketCapUsd, null, null, rank, null, null, null, null,
                null, listedSince, null, null);
        }
    }

    public List<Asset> cycleAssets(long cycleId) {
        return db.sql("select * from asset_enrichment where cycle_id = ? order by priority, external_id").param(cycleId)
            .query((rs, i) -> new Asset(rs.getString("provider"), rs.getString("external_id"), rs.getLong("cycle_id"),
                (Long) rs.getObject("coin_id"), rs.getString("symbol"), rs.getString("name"), (Integer) rs.getObject("rank"),
                rs.getBigDecimal("price_usd"), rs.getBigDecimal("market_cap_usd"), rs.getObject("listed_since", LocalDate.class),
                rs.getInt("priority"), rs.getString("discovery_result"),
                rs.getString("metadata_status"), instant(rs.getObject("metadata_success_at", OffsetDateTime.class)),
                rs.getString("venues_status"), instant(rs.getObject("venues_success_at", OffsetDateTime.class)),
                rs.getString("volume_status"), instant(rs.getObject("volume_success_at", OffsetDateTime.class)),
                rs.getBigDecimal("avg_volume_30d_usd"), rs.getString("volume_method"),
                instant(rs.getObject("candles_checked_at", OffsetDateTime.class)), rs.getInt("attempts"),
                instant(rs.getObject("next_attempt_at", OffsetDateTime.class)), rs.getString("last_error")))
            .list();
    }

    /** Next asset with work due, by priority (BTC, ETH, then market rank). */
    public Optional<Asset> nextDue(long cycleId, Instant now) {
        return cycleAssets(cycleId).stream()
            .filter(a -> a.needsWork() && (a.nextAttemptAt() == null || !a.nextAttemptAt().isAfter(now)))
            .findFirst();
    }

    public void setCoin(String provider, String externalId, long coinId) {
        db.sql("update asset_enrichment set coin_id = ?, updated_at = now() where provider = ? and external_id = ?")
            .params(coinId, provider, externalId).update();
    }

    /** part: metadata | venues | volume. */
    public void markDone(String provider, String externalId, String part, Instant at) {
        db.sql("update asset_enrichment set " + part + "_status = 'DONE', " + part + "_success_at = ?, last_error = null, "
                + "attempts = 0, next_attempt_at = null, updated_at = now() where provider = ? and external_id = ?")
            .params(ts(at), provider, externalId).update();
    }

    public void markVolume(String provider, String externalId, BigDecimal avg, String method, Instant at) {
        db.sql("""
            update asset_enrichment set volume_status = 'DONE', volume_success_at = ?, avg_volume_30d_usd = ?, volume_method = ?,
                last_error = null, attempts = 0, next_attempt_at = null, updated_at = now()
            where provider = ? and external_id = ?""")
            .params(ts(at), avg, method, provider, externalId).update();
    }

    /** Marks parts that are still open as NOT_NEEDED (e.g. excluded category, outside top 30, identity review). */
    public void markNotNeeded(String provider, String externalId, String reason, String... parts) {
        for (String part : parts) {
            db.sql("update asset_enrichment set " + part + "_status = 'NOT_NEEDED', last_error = ?, updated_at = now() "
                    + "where provider = ? and external_id = ? and " + part + "_status in ('PENDING', 'FAILED')")
                .params(reason, provider, externalId).update();
        }
    }

    /** Backoff 15 min × 2^(attempts-1), capped at 24 h. The failed part alone is retried later. */
    public void markFailed(String provider, String externalId, String part, String error, Instant now, int previousAttempts) {
        int attempts = previousAttempts + 1;
        Duration backoff = Duration.ofMinutes(15L << Math.min(attempts - 1, 7));
        if (backoff.compareTo(Duration.ofHours(24)) > 0) backoff = Duration.ofHours(24);
        db.sql("update asset_enrichment set " + part + "_status = 'FAILED', attempts = ?, next_attempt_at = ?, last_error = ?, "
                + "updated_at = now() where provider = ? and external_id = ?")
            .params(attempts, ts(now.plus(backoff)), error == null ? null : error.substring(0, Math.min(1000, error.length())),
                provider, externalId).update();
    }

    public void markCandlesChecked(String provider, String externalId, Instant at) {
        db.sql("update asset_enrichment set candles_checked_at = ?, updated_at = now() where provider = ? and external_id = ?")
            .params(ts(at), provider, externalId).update();
    }

    /** The venue rows written at {@code capturedAt} (the venues part's success time). */
    public List<Venue> venuesAt(long coinId, Instant capturedAt) {
        return db.sql("""
            select exchange, pair, volume_usd, trust_score, is_trusted, is_outlier, volume_share from exchange_volume
            where coin_id = ? and captured_at = ?""")
            .params(coinId, ts(capturedAt))
            .query((rs, i) -> new Venue(rs.getString(1), rs.getString(1), rs.getString(2), rs.getBigDecimal(3), rs.getString(4),
                Boolean.TRUE.equals(rs.getObject(5)), (Boolean) rs.getObject(6), rs.getBigDecimal(7)))
            .list();
    }

    /**
     * Mean 24h volume over the last 30 completed UTC days from our own daily snapshots (one per day), or empty if any of
     * those days is missing — then the provider's history endpoint is used instead.
     */
    public Optional<BigDecimal> avgVolumeFromOwnSnapshots(long coinId, long sourceId, LocalDate today) {
        List<BigDecimal> daily = db.sql("""
            select distinct on (captured_at::date) volume_24h_usd from market_snapshot
            where coin_id = ? and source_id = ? and captured_at >= ? and captured_at < ? and volume_24h_usd is not null
            order by captured_at::date, captured_at desc""")
            .params(coinId, sourceId, ts(today.minusDays(30).atStartOfDay(ZoneOffset.UTC).toInstant()),
                ts(today.atStartOfDay(ZoneOffset.UTC).toInstant()))
            .query(BigDecimal.class).list();
        if (daily.size() < 30) return Optional.empty();
        return Optional.of(daily.stream().reduce(BigDecimal.ZERO, BigDecimal::add).divide(BigDecimal.valueOf(daily.size()), 2, RoundingMode.HALF_UP));
    }

    public boolean hasSnapshotOn(LocalDate day, String sourceName) {
        return db.sql("""
            select exists (select 1 from global_snapshot g join source s on s.id = g.source_id
                           where s.name = ? and g.captured_at >= ? and g.captured_at < ?)""")
            .params(sourceName, ts(day.atStartOfDay(ZoneOffset.UTC).toInstant()), ts(day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()))
            .query(Boolean.class).single();
    }

    private static Instant instant(OffsetDateTime t) {
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime ts(Instant i) {
        return i == null ? null : OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }
}
