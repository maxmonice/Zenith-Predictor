package com.zenith.ingestion.provider.coinmarketcap;

import com.fasterxml.jackson.databind.JsonNode;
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
 * CoinMarketCap Pro API, free Basic plan (https://coinmarketcap.com/api/documentation/pro-api-reference/):
 * 15,000 credits/month, 50 requests/min. One listing call covers 250 coins and already carries tags,
 * date_added and 30-day volume, so the universe rules need no historical endpoints.
 * Optional and disabled by default: active only with {@code zenith.providers.market=coinmarketcap} and a key.
 */
@Component
@ConditionalOnProperty(name = "zenith.providers.market", havingValue = "coinmarketcap")
public class CoinMarketCapClient implements MarketDataProvider {

    static final String AUX = "num_market_pairs,cmc_rank,date_added,tags,max_supply,circulating_supply,total_supply,volume_30d";

    private final PacedHttp http;
    private final String apiKey;

    public CoinMarketCapClient(RestClient.Builder builder,
                               @Value("${zenith.coinmarketcap.base-url}") String baseUrl,
                               @Value("${zenith.coinmarketcap.api-key}") String apiKey,
                               @Value("${zenith.coinmarketcap.min-interval}") Duration minInterval) {
        this.apiKey = apiKey;
        this.http = new PacedHttp(builder, baseUrl, minInterval, h -> h.set("X-CMC_PRO_API_KEY", apiKey));
    }

    @Override public String sourceName() { return "CoinMarketCap"; }
    @Override public String providerKey() { return "coinmarketcap"; }

    /** 1 credit per 250 coins. */
    @Override
    public List<MarketRow> topByMarketCap(int limit) {
        if (limit < 1 || limit > 250) throw new IllegalArgumentException("limit must be 1..250");
        return rows(get("/v3/cryptocurrency/listings/latest?start=1&limit={n}&sort=market_cap&aux={aux}", limit, AUX));
    }

    /** 1 credit per 250 coins. */
    @Override
    public List<MarketRow> markets(Collection<String> externalIds) {
        if (externalIds.isEmpty()) return List.of();
        if (externalIds.size() > 250) throw new IllegalArgumentException("at most 250 ids per call");
        return rows(get("/v3/cryptocurrency/quotes/latest?id={ids}&aux={aux}", String.join(",", externalIds), AUX));
    }

    /** Free: tags come with the listing row. */
    @Override
    public CoinMetadata metadata(MarketRow row) {
        return new CoinMetadata(row.tags() == null ? List.of() : row.tags(), null, List.of());
    }

    /** 1 credit: spot pairs, top 100 by volume. */
    @Override
    public List<Venue> venues(MarketRow row) {
        JsonNode data = get("/v2/cryptocurrency/market-pairs/latest?id={id}&category=spot&limit=100", row.externalId()).path("data");
        List<Venue> venues = new ArrayList<>();
        for (JsonNode p : data.path("market_pairs")) {
            boolean outlier = p.path("outlier_detected").asInt(0) != 0;
            venues.add(new Venue(text(p.path("exchange"), "slug"), text(p.path("exchange"), "name"), text(p, "market_pair"),
                decimal(usd(p.path("quote")), "volume_24h"), null, !outlier, outlier, null));
        }
        return venues;
    }

    /** Free: volume_30d comes with the listing row. */
    @Override
    public BigDecimal avgVolume30d(MarketRow row) {
        return row.avgVolume30dUsd();
    }

    /** 1 credit. */
    @Override
    public GlobalRow global() {
        JsonNode d = get("/v1/global-metrics/quotes/latest").path("data");
        JsonNode q = usd(d.path("quote"));
        return new GlobalRow(decimal(q, "total_market_cap"), decimal(q, "total_volume_24h"), decimal(d, "btc_dominance"),
            decimal(d, "eth_dominance"), decimal(q, "stablecoin_market_cap"), instant(d, "last_updated"));
    }

    private JsonNode get(String uri, Object... vars) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("COINMARKETCAP_API_KEY is not set (add it to .env and restart)");
        }
        return http.get(JsonNode.class, uri, vars);
    }

    /** {@code data} is an array (listings) or an id-keyed object (quotes); both hold the same coin objects. */
    static List<MarketRow> rows(JsonNode body) {
        JsonNode data = body.path("data");
        List<JsonNode> coins = new ArrayList<>();
        data.elements().forEachRemaining(n -> {
            if (n.isArray()) n.elements().forEachRemaining(coins::add); else coins.add(n);
        });
        return coins.stream().map(CoinMarketCapClient::row).toList();
    }

    private static MarketRow row(JsonNode c) {
        JsonNode q = usd(c.path("quote"));
        BigDecimal volume30d = decimal(q, "volume_30d");
        List<String> tags = new ArrayList<>();
        c.path("tags").forEach(t -> tags.add(t.isTextual() ? t.asText() : text(t, "slug")));
        Instant added = instant(c, "date_added");
        return new MarketRow(c.path("id").asText(), text(c, "symbol"), text(c, "name"), decimal(q, "price"),
            decimal(q, "market_cap"), decimal(q, "fully_diluted_market_cap"), decimal(q, "volume_24h"),
            c.hasNonNull("cmc_rank") ? c.get("cmc_rank").asInt() : null, decimal(c, "circulating_supply"),
            decimal(c, "total_supply"), decimal(c, "max_supply"), instant(q.has("last_updated") ? q : c, "last_updated"),
            tags, added == null ? null : LocalDate.ofInstant(added, ZoneOffset.UTC),
            volume30d == null ? null : volume30d.divide(BigDecimal.valueOf(30), 2, RoundingMode.HALF_UP), Basis.REPORTED);
    }

    /** USD quote: v3 returns an array of quotes with a symbol, v1/v2 an object keyed by currency. */
    static JsonNode usd(JsonNode quote) {
        if (quote.isArray()) {
            for (JsonNode q : quote) if ("USD".equals(q.path("symbol").asText())) return q;
            return quote.path(0);
        }
        return quote.path("USD");
    }

    private static BigDecimal decimal(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() || !v.isNumber() ? null : v.decimalValue();
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static Instant instant(JsonNode n, String field) {
        String v = text(n, field);
        return v == null ? null : Instant.parse(v);
    }
}
