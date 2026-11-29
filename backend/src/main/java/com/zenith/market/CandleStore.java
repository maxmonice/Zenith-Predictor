package com.zenith.market;

import com.zenith.ingestion.provider.CandleProvider.DailyCandle;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/** daily_candle persistence. Complete UTC days only; a stored day is never overwritten. */
@Repository
public class CandleStore {

    /** Closes of two exchanges for the same coin and day further apart than this mark both candles DISAGREEMENT. */
    public static final BigDecimal DISAGREEMENT_TOLERANCE = new BigDecimal("0.02");

    private final JdbcClient db;

    public CandleStore(JdbcClient db) {
        this.db = db;
    }

    /** An ACTIVE exchange mapping of a current universe member. */
    public record Series(long coinId, String symbol, String provider, String marketId, String quoteAsset, LocalDate candlesFrom,
                         LocalDate lastDay) {}

    public List<Series> memberSeries(List<String> providers) {
        return db.sql("""
            select c.id, c.symbol, r.provider, r.external_id, r.quote_asset, r.candles_from,
                   (select max(d.day) from daily_candle d join source s on s.id = d.source_id
                     where d.coin_id = c.id and lower(s.name) = r.provider and d.market_id = r.external_id) as last_day
            from universe_membership m
            join coin c on c.id = m.coin_id
            join coin_provider_ref r on r.coin_id = c.id and r.status = 'ACTIVE' and r.quote_asset is not null
            where m.valid_to is null and r.provider in (:providers)
            order by c.symbol, r.provider""")
            .param("providers", providers)
            .query((rs, i) -> new Series(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getObject(6, LocalDate.class), rs.getObject(7, LocalDate.class)))
            .list();
    }

    /** Inserts complete candles; days already stored for this coin and source are left as they are. Returns rows inserted. */
    public int save(Series s, long sourceId, List<DailyCandle> candles, Instant retrievedAt) {
        int n = 0;
        for (DailyCandle c : candles) {
            BigDecimal volumeQuote = c.volumeBase().multiply(c.close()).setScale(2, RoundingMode.HALF_UP);
            n += db.sql("""
                insert into daily_candle (coin_id, day, open, high, low, close, volume_usd, source_id, retrieved_at, quality,
                    quote_asset, market_id, open_time, candle_kind)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, 'FULL', ?, ?, ?, 'VENUE')
                on conflict (coin_id, day, source_id) do nothing""")
                .params(s.coinId(), c.day(), c.open(), c.high(), c.low(), c.close(), volumeQuote, sourceId,
                    retrievedAt.atOffset(ZoneOffset.UTC), s.quoteAsset(), s.marketId(), c.day().atStartOfDay().atOffset(ZoneOffset.UTC))
                .update();
        }
        return n;
    }

    public void markCoveredFrom(Series s, LocalDate from) {
        db.sql("""
            update coin_provider_ref set candles_from = ? where coin_id = ? and provider = ? and external_id = ? and status = 'ACTIVE'
              and (candles_from is null or candles_from > ?)""")
            .params(from, s.coinId(), s.provider(), s.marketId(), from).update();
    }

    /** Marks both candles DISAGREEMENT where two sources' closes for a coin and day differ by more than the tolerance. */
    public int markDisagreements() {
        return db.sql("""
            update daily_candle d set quality = 'DISAGREEMENT'
            from daily_candle o
            where o.coin_id = d.coin_id and o.day = d.day and o.source_id <> d.source_id and d.quality = 'FULL'
              and abs(d.close - o.close) / least(d.close, o.close) > ?""")
            .param(DISAGREEMENT_TOLERANCE).update();
    }

    public long sourceId(String name) {
        return db.sql("select id from source where name = ?").param(name).query(Long.class).single();
    }

    public record CandleView(LocalDate day, BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close,
                             BigDecimal volumeQuote, String quoteAsset, String quality, String source, String marketId,
                             OffsetDateTime retrievedAt) {}

    /** One source's series for a coin, oldest first. */
    public List<CandleView> candles(long coinId, String sourceName, LocalDate from) {
        return db.sql("""
            select d.day, d.open, d.high, d.low, d.close, d.volume_usd, d.quote_asset, d.quality, s.name, d.market_id, d.retrieved_at
            from daily_candle d join source s on s.id = d.source_id
            where d.coin_id = ? and s.name = ? and d.day >= ? order by d.day""")
            .params(coinId, sourceName, from)
            .query((rs, i) -> new CandleView(rs.getObject(1, LocalDate.class), rs.getBigDecimal(2), rs.getBigDecimal(3),
                rs.getBigDecimal(4), rs.getBigDecimal(5), rs.getBigDecimal(6), rs.getString(7), rs.getString(8), rs.getString(9),
                rs.getString(10), rs.getObject(11, OffsetDateTime.class)))
            .list();
    }

    /** Sources that hold candles for the coin. */
    public List<String> sourcesWithCandles(long coinId) {
        return db.sql("select distinct s.name from daily_candle d join source s on s.id = d.source_id where d.coin_id = ?")
            .param(coinId).query(String.class).list();
    }

    /** A run since {@code since} that succeeded with no failed series. */
    public boolean cleanRunSince(String job, Instant since) {
        return db.sql("""
            select exists (select 1 from job_run where job_name = ? and status = 'SUCCEEDED' and coalesce(items_rejected, 0) = 0
                           and started_at >= ?)""")
            .params(job, since.atOffset(ZoneOffset.UTC)).query(Boolean.class).single();
    }

    /** Any run (any outcome) since {@code since}. */
    public boolean attemptSince(String job, Instant since) {
        return db.sql("select exists (select 1 from job_run where job_name = ? and started_at >= ?)")
            .params(job, since.atOffset(ZoneOffset.UTC)).query(Boolean.class).single();
    }
}
