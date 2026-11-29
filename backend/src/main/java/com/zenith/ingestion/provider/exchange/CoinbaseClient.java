package com.zenith.ingestion.provider.exchange;

import com.fasterxml.jackson.databind.JsonNode;
import com.zenith.ingestion.provider.CandleProvider;
import com.zenith.ingestion.provider.PacedHttp;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Coinbase Exchange public candles (https://docs.cdp.coinbase.com/exchange): no key, 10 req/s per IP (burst 15),
 * at most 300 candles per request, returned newest first. Daily buckets start 00:00 UTC (verified live).
 */
@Component
public class CoinbaseClient implements CandleProvider {

    static final List<String> QUOTES = List.of("USD", "USDT");
    static final int MAX_CANDLES = 300;

    private final PacedHttp http;

    public CoinbaseClient(RestClient.Builder builder,
                          @Value("${zenith.coinbase.base-url}") String baseUrl,
                          @Value("${zenith.coinbase.min-interval}") Duration minInterval) {
        // Coinbase rejects requests without a User-Agent; a generic client name only.
        this.http = new PacedHttp(builder, baseUrl, minInterval, h -> h.set("User-Agent", "zenith-predictor"));
    }

    @Override public String sourceName() { return "Coinbase"; }
    @Override public String providerKey() { return "coinbase"; }
    /** CoinPaprika 'coinbase', CoinGecko 'gdax', CoinMarketCap 'coinbase-exchange'. */
    @Override public Set<String> venueIds() { return Set.of("coinbase", "gdax", "coinbase-exchange"); }

    @Override
    public Map<String, Market> usdMarkets() {
        Map<String, Market> best = new HashMap<>();
        for (JsonNode p : http.get(JsonNode.class, "/products")) {
            String quote = p.path("quote_currency").asText();
            if (!"online".equals(p.path("status").asText()) || p.path("trading_disabled").asBoolean(false)
                || !QUOTES.contains(quote)) continue;
            String base = p.path("base_currency").asText().toUpperCase(Locale.ROOT);
            Market m = new Market(p.path("id").asText(), base, quote);
            best.merge(base, m, (a, b) -> QUOTES.indexOf(a.quoteAsset()) <= QUOTES.indexOf(b.quoteAsset()) ? a : b);
        }
        return best;
    }

    @Override
    public List<DailyCandle> dailyCandles(Market market, LocalDate from, LocalDate to) {
        // shortcut: one request (≤300 days); paginate when the M2.3 backfill needs longer ranges.
        if (ChronoUnit.DAYS.between(from, to) + 1 > MAX_CANDLES) throw new IllegalArgumentException("range exceeds " + MAX_CANDLES + " days");
        JsonNode rows = http.get(JsonNode.class, "/products/{id}/candles?granularity=86400&start={a}&end={b}",
            market.marketId(), from.atStartOfDay(ZoneOffset.UTC).toInstant(), to.atStartOfDay(ZoneOffset.UTC).toInstant());
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        List<DailyCandle> out = new ArrayList<>();
        for (JsonNode r : rows) {
            // [time, low, high, open, close, volume]
            LocalDate day = LocalDate.ofInstant(Instant.ofEpochSecond(r.get(0).asLong()), ZoneOffset.UTC);
            out.add(new DailyCandle(day, dec(r, 3), dec(r, 2), dec(r, 1), dec(r, 4), dec(r, 5), day.isBefore(today)));
        }
        out.sort(Comparator.comparing(DailyCandle::day));
        return out;
    }

    private static BigDecimal dec(JsonNode r, int i) {
        return new BigDecimal(r.get(i).asText());
    }
}
