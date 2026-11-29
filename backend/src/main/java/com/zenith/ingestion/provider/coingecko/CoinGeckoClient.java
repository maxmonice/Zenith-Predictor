package com.zenith.ingestion.provider.coingecko;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.zenith.ingestion.provider.MarketDataProvider;
import com.zenith.ingestion.provider.PacedHttp;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;

/**
 * CoinGecko Demo API (https://docs.coingecko.com). Optional and disabled by default:
 * active only with {@code zenith.providers.market=coingecko} and a key. Demo limits: 100 calls/min, 365-day history.
 */
@Component
@ConditionalOnProperty(name = "zenith.providers.market", havingValue = "coingecko")
public class CoinGeckoClient implements MarketDataProvider {

    static final int HISTORY_DAYS = 365;

    private final PacedHttp http;
    private final String apiKey;

    public CoinGeckoClient(RestClient.Builder builder,
                           @Value("${zenith.coingecko.base-url}") String baseUrl,
                           @Value("${zenith.coingecko.api-key}") String apiKey,
                           @Value("${zenith.coingecko.min-interval}") Duration minInterval) {
        this.apiKey = apiKey;
        this.http = new PacedHttp(builder, baseUrl, minInterval, h -> h.set("x-cg-demo-api-key", apiKey));
    }

    @Override public String sourceName() { return "CoinGecko"; }
    @Override public String providerKey() { return "coingecko"; }

    @Override
    public List<MarketRow> topByMarketCap(int limit) {
        if (limit < 1 || limit > 250) throw new IllegalArgumentException("limit must be 1..250");
        return toRows(get(MarketJson[].class,
            "/coins/markets?vs_currency=usd&order=market_cap_desc&per_page={n}&page=1", limit));
    }

    @Override
    public List<MarketRow> markets(Collection<String> externalIds) {
        if (externalIds.isEmpty()) return List.of();
        if (externalIds.size() > 250) throw new IllegalArgumentException("at most 250 ids per call");
        return toRows(get(MarketJson[].class,
            "/coins/markets?vs_currency=usd&ids={ids}&per_page=250&page=1", String.join(",", externalIds)));
    }

    /** One call: categories (CoinGecko exposes no contract list on this endpoint shape used here). */
    @Override
    public CoinMetadata metadata(MarketRow row) {
        CoinJson c = coin(row.externalId());
        return new CoinMetadata(c.categories() == null ? List.of() : c.categories().stream().filter(Objects::nonNull).toList(),
            null, List.of());
    }

    /** One call: tickers with trust score. */
    @Override
    public List<Venue> venues(MarketRow row) {
        CoinJson c = coin(row.externalId());
        return c.tickers() == null ? List.of() : c.tickers().stream()
            .map(t -> new Venue(
                t.market() == null ? null : t.market().identifier(),
                t.market() == null ? "unknown" : t.market().name(),
                t.base() + "/" + t.target(),
                t.convertedVolume() == null ? null : t.convertedVolume().get("usd"),
                t.trustScore(),
                "green".equals(t.trustScore()) && !Boolean.TRUE.equals(t.isStale()) && !Boolean.TRUE.equals(t.isAnomaly()),
                t.isAnomaly(), null))
            .toList();
    }

    /** One call: 365 days of daily volume. */
    @Override
    public BigDecimal avgVolume30d(MarketRow row) {
        ChartJson chart = get(ChartJson.class,
            "/coins/{id}/market_chart?vs_currency=usd&days={days}&interval=daily", row.externalId(), HISTORY_DAYS);
        return avgLast30CompletedDays(byDay(chart.totalVolumes()));
    }

    private CoinJson coin(String id) {
        return get(CoinJson.class, "/coins/{id}?localization=false&tickers=true&market_data=false"
            + "&community_data=false&developer_data=false&sparkline=false", id);
    }

    @Override
    public GlobalRow global() {
        GlobalJson.Data g = get(GlobalJson.class, "/global").data();
        BigDecimal stablecoins = Arrays.stream(get(CategoryJson[].class, "/coins/categories"))
            .filter(c -> "stablecoins".equals(c.id())).map(CategoryJson::marketCap).findFirst().orElse(null);
        return new GlobalRow(usd(g.totalMarketCap()), usd(g.totalVolume()),
            g.marketCapPercentage() == null ? null : g.marketCapPercentage().get("btc"),
            g.marketCapPercentage() == null ? null : g.marketCapPercentage().get("eth"),
            stablecoins, g.updatedAt() == null ? null : Instant.ofEpochSecond(g.updatedAt()));
    }

    private <T> T get(Class<T> type, String uri, Object... vars) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("COINGECKO_API_KEY is not set (add it to .env and restart)");
        }
        return http.get(type, uri, vars);
    }

    private static List<MarketRow> toRows(MarketJson[] rows) {
        return Arrays.stream(rows).map(m -> new MarketRow(m.id(), m.symbol(), m.name(), m.currentPrice(), m.marketCap(),
            m.fullyDilutedValuation(), m.totalVolume(), m.marketCapRank(), m.circulatingSupply(), m.totalSupply(),
            m.maxSupply(), m.lastUpdated(), null, null, null, Basis.REPORTED)).toList();
    }

    /** Mean of the 30 most recent completed UTC days (today's partial point excluded); null if fewer exist. */
    static BigDecimal avgLast30CompletedDays(TreeMap<LocalDate, BigDecimal> volumes) {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        List<BigDecimal> last30 = volumes.headMap(today, false).descendingMap().values().stream()
            .filter(Objects::nonNull).limit(30).toList();
        if (last30.size() < 30) return null;
        return last30.stream().reduce(BigDecimal.ZERO, BigDecimal::add).divide(BigDecimal.valueOf(30), 2, RoundingMode.HALF_UP);
    }

    /** [[epochMillis, value], ...] → UTC day → value (later points in the same day win). */
    static TreeMap<LocalDate, BigDecimal> byDay(List<List<BigDecimal>> series) {
        TreeMap<LocalDate, BigDecimal> out = new TreeMap<>();
        if (series == null) return out;
        for (List<BigDecimal> p : series) {
            if (p == null || p.size() < 2 || p.get(0) == null) continue;
            out.put(LocalDate.ofInstant(Instant.ofEpochMilli(p.get(0).longValue()), ZoneOffset.UTC), p.get(1));
        }
        return out;
    }

    private static BigDecimal usd(Map<String, BigDecimal> m) { return m == null ? null : m.get("usd"); }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record MarketJson(String id, String symbol, String name, BigDecimal currentPrice, BigDecimal marketCap,
                      Integer marketCapRank, BigDecimal fullyDilutedValuation, BigDecimal totalVolume,
                      BigDecimal circulatingSupply, BigDecimal totalSupply, BigDecimal maxSupply, Instant lastUpdated) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record CoinJson(String id, List<String> categories, LocalDate genesisDate, List<TickerJson> tickers) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record TickerJson(String base, String target, MarketRef market, Map<String, BigDecimal> convertedVolume,
                      String trustScore, Boolean isStale, Boolean isAnomaly) {}

    record MarketRef(String name, String identifier) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record ChartJson(List<List<BigDecimal>> prices, List<List<BigDecimal>> marketCaps, List<List<BigDecimal>> totalVolumes) {}

    record GlobalJson(Data data) {
        @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
        record Data(Map<String, BigDecimal> totalMarketCap, Map<String, BigDecimal> totalVolume,
                    Map<String, BigDecimal> marketCapPercentage, Long updatedAt) {}
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record CategoryJson(String id, BigDecimal marketCap) {}
}
