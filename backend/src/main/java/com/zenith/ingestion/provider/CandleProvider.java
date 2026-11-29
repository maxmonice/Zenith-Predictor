package com.zenith.ingestion.provider;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Exchange-specific daily OHLCV candles. Priority comes from {@code zenith.providers.candles} (default coinbase,binance).
 * Prices are in the market's quote asset (e.g. USDT on Binance, USD on Coinbase), never silently converted.
 */
public interface CandleProvider {

    String sourceName();

    String providerKey();

    /**
     * This exchange's ids in aggregator venue lists (CoinPaprika/CoinGecko/CoinMarketCap). A mapping is created only
     * when the aggregator lists the coin on one of these ids with the same BASE/QUOTE pair.
     */
    Set<String> venueIds();

    /** Tradable markets quoted in USD or a USD stablecoin, keyed by upper-case base symbol (best quote per base). */
    Map<String, Market> usdMarkets();

    /** Daily UTC candles for {@code from..to} inclusive, oldest first; today's candle has {@code complete = false}. */
    List<DailyCandle> dailyCandles(Market market, LocalDate from, LocalDate to);

    record Market(String marketId, String baseAsset, String quoteAsset) {}

    record DailyCandle(LocalDate day, BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close,
                       BigDecimal volumeBase, boolean complete) {}
}
