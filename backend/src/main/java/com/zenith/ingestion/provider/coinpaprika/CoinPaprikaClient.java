package com.zenith.ingestion.provider.coinpaprika;

import com.fasterxml.jackson.databind.JsonNode;
import com.zenith.ingestion.provider.MarketDataProvider;
import com.zenith.ingestion.provider.PacedHttp;
import com.zenith.ingestion.provider.ProviderUnavailableException;
import com.zenith.ingestion.provider.RequestBudget;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.*;
import java.util.*;

/**
 * CoinPaprika free keyless API (https://coinpaprika.com/api, https://docs.coinpaprika.com): personal use only,
 * "Powered by CoinPaprika" credit required. Observed limits (402 body, 2026-11-29): 60 requests/hour soft limit with a
 * 1-hour block, 25k/month. Every attempt goes through a persistent {@link RequestBudget} (default 40/hour) and any
 * provider block is stored, so restarts and other jobs honour it.
 * The free {@code /tickers} omits circulating supply and FDV; both are derived here and labelled as such.
 */
@Component
@ConditionalOnProperty(name = "zenith.providers.market", havingValue = "coinpaprika", matchIfMissing = true)
public class CoinPaprikaClient implements MarketDataProvider {

    public static final String DERIVATION = "coinpaprika-derivation-v1: circulating_supply = market_cap_usd / price_usd; "
        + "fdv_usd = price_usd x max_supply (if max_supply > 0, else x total_supply)";
    static final Set<String> TRUSTED_SCORES = Set.of("high", "medium");
    static final Duration DEFAULT_BLOCK = Duration.ofHours(1);

    private final PacedHttp http;
    private final RequestBudget budget; // null in unit tests

    @org.springframework.beans.factory.annotation.Autowired
    public CoinPaprikaClient(RestClient.Builder builder,
                             @Value("${zenith.coinpaprika.base-url}") String baseUrl,
                             @Value("${zenith.coinpaprika.min-interval}") Duration minInterval,
                             @Value("${zenith.coinpaprika.requests-per-hour}") int perHour,
                             JdbcClient db, Clock clock) {
        this(builder, baseUrl, minInterval, db == null ? null : new RequestBudget("coinpaprika", perHour, db, clock));
    }

    CoinPaprikaClient(RestClient.Builder builder, String baseUrl, Duration minInterval, RequestBudget budget) {
        this.budget = budget;
        this.http = new PacedHttp(builder, baseUrl, minInterval, h -> h.set("User-Agent", "zenith-predictor"), () -> {
            if (budget != null && !budget.tryAcquire()) {
                throw new ProviderUnavailableException("CoinPaprika hourly budget spent or provider block active"
                    + budget.blockedUntil().map(t -> " until " + t).orElse(""), null);
            }
        });
    }

    @Override public String sourceName() { return "CoinPaprika"; }
    @Override public String providerKey() { return "coinpaprika"; }
    @Override public Optional<RequestBudget> budget() { return Optional.ofNullable(budget); }

    /** One call returns the top 2,000 coins. */
    @Override
    public List<MarketRow> topByMarketCap(int limit) {
        return tickers().stream().filter(r -> r.rank() != null && r.rank() <= limit)
            .sorted(Comparator.comparing(MarketRow::rank)).toList();
    }

    /** One call; ids outside the top 2,000 are simply absent. */
    @Override
    public List<MarketRow> markets(Collection<String> externalIds) {
        Set<String> wanted = new HashSet<>(externalIds);
        return tickers().stream().filter(r -> wanted.contains(r.externalId())).toList();
    }

    /** One call: tags, type, contracts. */
    @Override
    public CoinMetadata metadata(MarketRow row) {
        JsonNode coin = get("/v1/coins/{id}", row.externalId());
        List<String> tags = new ArrayList<>();
        for (JsonNode t : coin.path("tags")) tags.add(t.path("id").asText());
        return new CoinMetadata(tags, text(coin, "type"), contracts(coin));
    }

    /** One call: spot markets only. */
    @Override
    public List<Venue> venues(MarketRow row) {
        List<Venue> venues = new ArrayList<>();
        for (JsonNode m : get("/v1/coins/{id}/markets?quotes=USD", row.externalId())) {
            if (!"spot".equalsIgnoreCase(m.path("category").asText())) continue;
            Boolean outlier = m.hasNonNull("outlier") ? m.get("outlier").asBoolean() : null;
            String trust = text(m, "trust_score");
            venues.add(new Venue(text(m, "exchange_id"), text(m, "exchange_name"), text(m, "pair"),
                dec(m.path("quotes").path("USD").get("volume_24h")), trust,
                !Boolean.TRUE.equals(outlier) && TRUSTED_SCORES.contains(trust), outlier, dec(m.get("adjusted_volume_24h_share"))));
        }
        return venues;
    }

    /** One call: 31 days of daily ticks (free plan allows 1 year daily). */
    @Override
    public BigDecimal avgVolume30d(MarketRow row) {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        return avgLast30CompletedDays(get("/v1/tickers/{id}/historical?start={start}&interval=1d", row.externalId(), today.minusDays(31)), today);
    }

    @Override
    public GlobalRow global() {
        JsonNode g = get("/v1/global");
        return new GlobalRow(dec(g.get("market_cap_usd")), dec(g.get("volume_24h_usd")),
            dec(g.get("bitcoin_dominance_percentage")), null, null,
            g.hasNonNull("last_updated") ? Instant.ofEpochSecond(g.get("last_updated").asLong()) : null);
    }

    /** Provider-imposed blocks are persisted (Retry-After, at least 1 hour for a 402 without one). */
    private JsonNode get(String uri, Object... vars) {
        try {
            return http.get(JsonNode.class, uri, vars);
        } catch (ProviderUnavailableException e) {
            if (budget != null && e.getCause() != null) { // null cause = our own budget refusal, not the provider
                Duration d = e.retryAfter() != null && e.retryAfter().compareTo(Duration.ZERO) > 0 ? e.retryAfter() : DEFAULT_BLOCK;
                budget.block(d, com.zenith.research.UrlRedaction.redactIn(e.getMessage()));
            }
            throw e;
        }
    }

    private List<MarketRow> tickers() {
        List<MarketRow> rows = new ArrayList<>();
        for (JsonNode t : get("/v1/tickers?quotes=USD")) rows.add(row(t));
        return rows;
    }

    static MarketRow row(JsonNode t) {
        JsonNode q = t.path("quotes").path("USD");
        BigDecimal price = dec(q.get("price"));
        BigDecimal marketCap = dec(q.get("market_cap"));
        BigDecimal total = dec(t.get("total_supply"));
        BigDecimal max = dec(t.get("max_supply"));

        BigDecimal circulating = price != null && price.signum() > 0 && marketCap != null
            ? marketCap.divide(price, MathContext.DECIMAL64).setScale(8, RoundingMode.HALF_UP) : null;
        BigDecimal fdv = null;
        String fdvBasis = null;
        if (price != null && max != null && max.signum() > 0) {
            fdv = price.multiply(max).setScale(2, RoundingMode.HALF_UP);
            fdvBasis = "DERIVED_MAX_SUPPLY";
        } else if (price != null && total != null && total.signum() > 0) {
            fdv = price.multiply(total).setScale(2, RoundingMode.HALF_UP);
            fdvBasis = "DERIVED_TOTAL_SUPPLY";
        }
        String first = text(t, "first_data_at");
        return new MarketRow(text(t, "id"), text(t, "symbol"), text(t, "name"), price, marketCap, fdv,
            dec(q.get("volume_24h")), t.hasNonNull("rank") && t.get("rank").asInt() > 0 ? t.get("rank").asInt() : null,
            circulating, total, max, instant(text(t, "last_updated")), null,
            first == null ? null : LocalDate.ofInstant(Instant.parse(first), ZoneOffset.UTC), null,
            new Basis(circulating == null ? null : "DERIVED", fdvBasis, DERIVATION));
    }

    /** Mean daily volume of the 30 most recent completed UTC days; null if fewer than 30 exist. */
    static BigDecimal avgLast30CompletedDays(JsonNode hist, LocalDate today) {
        TreeMap<LocalDate, BigDecimal> byDay = new TreeMap<>();
        for (JsonNode p : hist) {
            BigDecimal v = dec(p.get("volume_24h"));
            if (v != null) byDay.put(LocalDate.ofInstant(Instant.parse(p.get("timestamp").asText()), ZoneOffset.UTC), v);
        }
        List<BigDecimal> last30 = byDay.headMap(today, false).descendingMap().values().stream().limit(30).toList();
        if (last30.size() < 30) return null;
        return last30.stream().reduce(BigDecimal.ZERO, BigDecimal::add).divide(BigDecimal.valueOf(30), 2, RoundingMode.HALF_UP);
    }

    private static List<Contract> contracts(JsonNode coin) {
        Set<Contract> out = new LinkedHashSet<>();
        for (JsonNode c : coin.path("contracts")) {
            if (c.hasNonNull("contract") && c.hasNonNull("platform")) out.add(new Contract(c.get("platform").asText(), c.get("contract").asText()));
        }
        if (coin.hasNonNull("contract") && coin.hasNonNull("platform")) {
            out.add(new Contract(coin.get("platform").asText(), coin.get("contract").asText()));
        }
        return List.copyOf(out);
    }

    private static BigDecimal dec(JsonNode n) {
        if (n == null || n.isNull()) return null;
        if (n.isNumber()) return n.decimalValue();
        try {
            return new BigDecimal(n.asText());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static Instant instant(String s) {
        return s == null ? null : Instant.parse(s);
    }
}
