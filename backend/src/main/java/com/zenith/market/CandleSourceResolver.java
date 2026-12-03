package com.zenith.market;

import com.zenith.ingestion.provider.CandleProvider;
import com.zenith.ingestion.provider.CandleProvider.DailyCandle;
import com.zenith.ingestion.provider.CandleProvider.Market;
import com.zenith.ingestion.provider.MarketDataProvider.MarketRow;
import com.zenith.ingestion.provider.MarketDataProvider.Venue;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;

/**
 * Maps each coin to an exchange market per candle provider, in the configured priority order
 * ({@code zenith.providers.candles}, default coinbase,binance; the first verified one is the coin's primary source).
 * A mapping is accepted only when all hold:
 * <ol>
 *   <li>the aggregator's own venue list (fresh, not stale) shows the coin trading on that exchange as the same BASE/QUOTE pair;</li>
 *   <li>the exchange market's latest close is within {@link #MAX_DEVIATION} of the aggregator price;</li>
 *   <li>no other coin already uses that market.</li>
 * </ol>
 * Outcomes: verified, rejected (definitive; the stored mapping becomes INACTIVE), failed (nothing learned; stored
 * mapping untouched). Implausible provider answers are downgraded from rejected to failed.
 */
@Component
public class CandleSourceResolver {

    public static final BigDecimal MAX_DEVIATION = new BigDecimal("0.02");
    /** A real exchange lists far more USD markets; fewer means a block page or partial answer. */
    public static final int MIN_PLAUSIBLE_MARKETS = 25;
    /** If at least this share of a provider's existing mappings is rejected in one run, treat it as an anomaly. */
    public static final double MASS_REJECTION_SHARE = 0.2;

    private final List<CandleProvider> providers;
    private final Clock clock;

    public CandleSourceResolver(List<CandleProvider> all, @Value("${zenith.providers.candles}") List<String> order, Clock clock) {
        Map<String, CandleProvider> byKey = new HashMap<>();
        all.forEach(p -> byKey.put(p.providerKey(), p));
        this.providers = order.stream().map(String::trim).map(k -> {
            CandleProvider p = byKey.get(k);
            if (p == null) throw new IllegalStateException("Unknown candle provider '" + k + "' in zenith.providers.candles; known: " + byKey.keySet());
            return p;
        }).toList();
        this.clock = clock;
    }

    public List<String> order() {
        return providers.stream().map(CandleProvider::providerKey).toList();
    }

    public record Verified(String providerKey, String marketId, String quoteAsset, BigDecimal close, BigDecimal deviation) {
        public String note() {
            return marketId + " (" + quoteAsset + ") close " + close.stripTrailingZeros().toPlainString() + ", "
                + deviation.multiply(BigDecimal.valueOf(100)).setScale(2, RoundingMode.HALF_UP) + "% from reference"
                + "; listed by aggregator";
        }
    }

    public record Resolution(List<Verified> verified, Map<String, String> rejected, Map<String, String> failed) {
        public String summary() {
            List<String> parts = new ArrayList<>();
            verified.forEach(v -> parts.add(v.providerKey() + " " + v.note()));
            rejected.forEach((k, why) -> parts.add(k + ": " + why));
            failed.forEach((k, why) -> parts.add(k + " unchanged: " + why));
            return String.join("; ", parts);
        }
    }

    /**
     * @param coins          in priority order (higher-ranked coins claim a contested market first)
     * @param freshVenues    aggregator venue lists fetched this run, by coin external id (absent = unavailable)
     * @param alreadyMapped  coin external id → candle providers with an ACTIVE mapping today
     */
    public Map<String, Resolution> resolve(List<MarketRow> coins, Map<String, List<Venue>> freshVenues,
                                           Map<String, Set<String>> alreadyMapped) {
        LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        Map<String, Map<String, Market>> marketsByProvider = new HashMap<>();
        Map<String, String> providerErrors = new HashMap<>();
        for (CandleProvider p : providers) {
            try {
                Map<String, Market> markets = p.usdMarkets();
                if (markets.size() < MIN_PLAUSIBLE_MARKETS) {
                    providerErrors.put(p.providerKey(), "implausible market list (" + markets.size() + " USD markets)");
                } else {
                    marketsByProvider.put(p.providerKey(), markets);
                }
            } catch (RuntimeException e) {
                providerErrors.put(p.providerKey(), com.zenith.research.UrlRedaction.redactIn(e.getMessage()));
            }
        }

        Map<String, Map<String, String>> claimed = new HashMap<>(); // provider → marketId → coin
        Map<String, Resolution> out = new LinkedHashMap<>();
        for (MarketRow coin : coins) {
            List<Verified> verified = new ArrayList<>();
            Map<String, String> rejected = new LinkedHashMap<>();
            Map<String, String> failed = new LinkedHashMap<>();
            List<Venue> venues = freshVenues.get(coin.externalId());
            for (CandleProvider p : providers) {
                String key = p.providerKey();
                if (providerErrors.containsKey(key)) { failed.put(key, providerErrors.get(key)); continue; }
                Market m = marketsByProvider.get(key).get(coin.symbol().toUpperCase(Locale.ROOT));
                if (m == null) { rejected.put(key, "no USD/stablecoin market for " + coin.symbol()); continue; }
                if (venues == null) { failed.put(key, "aggregator venue list unavailable; no new evidence"); continue; }
                String pair = m.baseAsset() + "/" + m.quoteAsset();
                boolean listed = venues.stream().anyMatch(v -> v.exchangeId() != null && p.venueIds().contains(v.exchangeId())
                    && pair.equalsIgnoreCase(v.pair()));
                if (!listed) { rejected.put(key, "aggregator does not list " + pair + " on " + key + " for this coin"); continue; }
                String owner = claimed.computeIfAbsent(key, k -> new HashMap<>()).get(m.marketId());
                if (owner != null) { rejected.put(key, m.marketId() + " already claimed by " + owner); continue; }
                try {
                    List<DailyCandle> candles = p.dailyCandles(m, today.minusDays(1), today);
                    if (candles.isEmpty()) { rejected.put(key, m.marketId() + " has no recent candles"); continue; }
                    BigDecimal close = candles.getLast().close();
                    BigDecimal deviation = close.subtract(coin.priceUsd()).abs().divide(coin.priceUsd(), MathContext.DECIMAL64);
                    Verified v = new Verified(key, m.marketId(), m.quoteAsset(), close, deviation);
                    if (deviation.compareTo(MAX_DEVIATION) > 0) { rejected.put(key, "price mismatch: " + v.note()); continue; }
                    verified.add(v);
                    claimed.get(key).put(m.marketId(), coin.externalId());
                } catch (RuntimeException e) {
                    failed.put(key, com.zenith.research.UrlRedaction.redactIn(e.getMessage()));
                }
            }
            out.put(coin.externalId(), new Resolution(verified, rejected, failed));
        }
        guardMassRejection(out, alreadyMapped);
        return out;
    }

    /** Many existing mappings "disappearing" at once is far likelier an exchange-side anomaly than reality. */
    private void guardMassRejection(Map<String, Resolution> out, Map<String, Set<String>> alreadyMapped) {
        for (CandleProvider p : providers) {
            String key = p.providerKey();
            List<String> mappedCoins = alreadyMapped.entrySet().stream()
                .filter(e -> e.getValue().contains(key) && out.containsKey(e.getKey())).map(Map.Entry::getKey).toList();
            List<String> rejectedNow = mappedCoins.stream().filter(c -> out.get(c).rejected().containsKey(key)).toList();
            if (rejectedNow.size() >= 2 && rejectedNow.size() >= Math.ceil(mappedCoins.size() * MASS_REJECTION_SHARE)) {
                for (String c : rejectedNow) {
                    Resolution r = out.get(c);
                    String why = r.rejected().remove(key);
                    r.failed().put(key, "mass rejection (" + rejectedNow.size() + "/" + mappedCoins.size()
                        + " existing mappings) treated as provider anomaly: " + why);
                }
            }
        }
    }
}
