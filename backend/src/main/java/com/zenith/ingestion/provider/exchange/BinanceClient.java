package com.zenith.ingestion.provider.exchange;

import com.fasterxml.jackson.databind.JsonNode;
import com.zenith.ingestion.provider.CandleProvider;
import com.zenith.ingestion.provider.PacedHttp;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Binance public market data on the market-data-only host data-api.binance.vision (no key; limit 6,000 weight/min
 * per IP; klines cost 2, exchangeInfo 20). Personal, non-commercial use only — see docs/ARCHITECTURE.md §2.
 */
@Component
public class BinanceClient implements CandleProvider {

    /** Preferred quote assets, best first. Both are USD stablecoins, not USD: kept as the candle's quote_asset. */
    static final List<String> QUOTES = List.of("USDT", "USDC");
    static final int MAX_KLINES = 1000;

    private final PacedHttp http;

    public BinanceClient(RestClient.Builder builder,
                         @Value("${zenith.binance.base-url}") String baseUrl,
                         @Value("${zenith.binance.min-interval}") Duration minInterval) {
        this.http = new PacedHttp(builder, baseUrl, minInterval, h -> {});
    }

    @Override public String sourceName() { return "Binance"; }
    @Override public String providerKey() { return "binance"; }
    /** Spot Binance only; 'binance-us' and 'binance-futures' are different venues. */
    @Override public Set<String> venueIds() { return Set.of("binance"); }

    @Override
    public Map<String, Market> usdMarkets() {
        Map<String, Market> best = new HashMap<>();
        for (JsonNode s : http.get(JsonNode.class, "/api/v3/exchangeInfo").path("symbols")) {
            String quote = s.path("quoteAsset").asText();
            if (!"TRADING".equals(s.path("status").asText()) || !QUOTES.contains(quote)) continue;
            String base = s.path("baseAsset").asText().toUpperCase(Locale.ROOT);
            Market m = new Market(s.path("symbol").asText(), base, quote);
            best.merge(base, m, (a, b) -> QUOTES.indexOf(a.quoteAsset()) <= QUOTES.indexOf(b.quoteAsset()) ? a : b);
        }
        return best;
    }

    @Override
    public List<DailyCandle> dailyCandles(Market market, LocalDate from, LocalDate to) {
        // shortcut: one request (≤1000 days); paginate when the M2.3 backfill needs longer ranges.
        if (ChronoUnit.DAYS.between(from, to) + 1 > MAX_KLINES) throw new IllegalArgumentException("range exceeds " + MAX_KLINES + " days");
        long start = from.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        long end = to.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() - 1;
        JsonNode klines = http.get(JsonNode.class, "/api/v3/klines?symbol={s}&interval=1d&startTime={a}&endTime={b}&limit={n}",
            market.marketId(), start, end, MAX_KLINES);
        long now = Instant.now().toEpochMilli();
        List<DailyCandle> out = new ArrayList<>();
        for (JsonNode k : klines) {
            // [openTime, open, high, low, close, volume, closeTime, ...]; prices are strings
            out.add(new DailyCandle(LocalDate.ofInstant(Instant.ofEpochMilli(k.get(0).asLong()), ZoneOffset.UTC),
                dec(k, 1), dec(k, 2), dec(k, 3), dec(k, 4), dec(k, 5), k.get(6).asLong() < now));
        }
        return out;
    }

    // Parsed from text: JsonNode.decimalValue() silently returns 0 for string nodes.
    private static java.math.BigDecimal dec(JsonNode k, int i) {
        return new java.math.BigDecimal(k.get(i).asText());
    }
}
