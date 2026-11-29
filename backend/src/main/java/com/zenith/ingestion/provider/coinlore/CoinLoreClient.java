package com.zenith.ingestion.provider.coinlore;

import com.fasterxml.jackson.databind.JsonNode;
import com.zenith.ingestion.provider.CrossCheckProvider;
import com.zenith.ingestion.provider.PacedHttp;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * CoinLore free keyless API (https://www.coinlore.com/cryptocurrency-data-api), ~1 req/s recommended,
 * at most 100 tickers per request. Cross-check annotations only — see {@link CrossCheckProvider}.
 */
@Component
@ConditionalOnProperty(name = "zenith.providers.crosscheck", havingValue = "coinlore", matchIfMissing = true)
public class CoinLoreClient implements CrossCheckProvider {

    static final int PAGE = 100;

    private final PacedHttp http;

    public CoinLoreClient(RestClient.Builder builder,
                          @Value("${zenith.coinlore.base-url}") String baseUrl,
                          @Value("${zenith.coinlore.min-interval}") Duration minInterval) {
        this.http = new PacedHttp(builder, baseUrl, minInterval, h -> h.set("User-Agent", "zenith-predictor"));
    }

    @Override public String sourceName() { return "CoinLore"; }
    @Override public String providerKey() { return "coinlore"; }

    @Override
    public List<CrossCheckRow> top(int limit) {
        List<CrossCheckRow> out = new ArrayList<>();
        for (int start = 0; start < limit; start += PAGE) {
            JsonNode data = http.get(JsonNode.class, "/api/tickers/?start={s}&limit={n}", start, Math.min(PAGE, limit - start)).path("data");
            for (JsonNode t : data) {
                out.add(new CrossCheckRow(t.path("id").asText(), t.path("symbol").asText(), t.path("name").asText(),
                    t.path("nameid").asText(), dec(t.get("price_usd")), dec(t.get("csupply"))));
            }
            if (data.size() < PAGE) break;
        }
        return out;
    }

    /** CoinLore sends most numbers as strings. */
    private static BigDecimal dec(JsonNode n) {
        if (n == null || n.isNull()) return null;
        try {
            return new BigDecimal(n.asText());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
