package com.zenith.ingestion.provider.coingecko;

import com.zenith.ingestion.provider.MarketDataProvider.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

/** Parsing and retry behaviour against response shapes from https://docs.coingecko.com. */
class CoinGeckoClientTest {

    static final String BASE = "https://api.coingecko.test/api/v3";
    MockRestServiceServer server;
    CoinGeckoClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new CoinGeckoClient(builder, BASE, "demo-key", Duration.ZERO);
    }

    @Test
    void topByMarketCapParsesRowsAndSendsKey() {
        server.expect(requestTo(BASE + "/coins/markets?vs_currency=usd&order=market_cap_desc&per_page=2&page=1"))
            .andExpect(header("x-cg-demo-api-key", "demo-key"))
            .andRespond(withSuccess("""
                [{"id":"bitcoin","symbol":"btc","name":"Bitcoin","current_price":91234.5,"market_cap":1810000000000,
                  "market_cap_rank":1,"fully_diluted_valuation":1910000000000,"total_volume":41000000000,
                  "circulating_supply":19950000,"total_supply":21000000,"max_supply":21000000,
                  "last_updated":"2026-11-28T14:30:12.345Z","price_change_24h":-12.3},
                 {"id":"ethereum","symbol":"eth","name":"Ethereum","current_price":3100.12,"market_cap":374000000000,
                  "market_cap_rank":2,"fully_diluted_valuation":374000000000,"total_volume":18000000000,
                  "circulating_supply":120600000,"total_supply":120600000,"max_supply":null,
                  "last_updated":"2026-11-28T14:30:10.000Z"}]""", MediaType.APPLICATION_JSON));

        List<MarketRow> rows = client.topByMarketCap(2);

        assertThat(rows).hasSize(2);
        MarketRow btc = rows.getFirst();
        assertThat(btc.externalId()).isEqualTo("bitcoin");
        assertThat(btc.priceUsd()).isEqualByComparingTo("91234.5");
        assertThat(btc.rank()).isEqualTo(1);
        assertThat(btc.maxSupply()).isEqualByComparingTo("21000000");
        assertThat(btc.providerUpdatedAt()).isEqualTo(Instant.parse("2026-11-28T14:30:12.345Z"));
        assertThat(rows.get(1).maxSupply()).isNull();
        assertThat(btc.validationError()).isNull();
        server.verify();
    }

    @Test
    void detailsCombineCategoriesVenuesListingAgeAndVolume() {
        String coinUrl = BASE + "/coins/solana?localization=false&tickers=true&market_data=false"
            + "&community_data=false&developer_data=false&sparkline=false";
        String coinJson = """
                {"id":"solana","symbol":"sol","name":"Solana","categories":["Smart Contract Platform","Layer 1 (L1)",null],
                 "genesis_date":"2020-03-16",
                 "tickers":[
                   {"base":"SOL","target":"USDT","market":{"name":"Binance","identifier":"binance"},
                    "converted_volume":{"usd":1200000000},"trust_score":"green","is_stale":false,"is_anomaly":false},
                   {"base":"SOL","target":"USD","market":{"name":"Shady","identifier":"shady"},
                    "converted_volume":{"usd":5},"trust_score":"green","is_stale":true,"is_anomaly":false},
                   {"base":"SOL","target":"USDC","market":{"name":"Small","identifier":"small"},
                    "converted_volume":{"usd":10},"trust_score":"yellow","is_stale":false,"is_anomaly":false}]}""";
        server.expect(org.springframework.test.web.client.ExpectedCount.times(2), requestTo(coinUrl))
            .andRespond(withSuccess(coinJson, MediaType.APPLICATION_JSON));
        StringBuilder prices = new StringBuilder(), volumes = new StringBuilder();
        long day0 = 1732665600000L; // 2024-11-27T00:00Z
        for (int i = 0; i < 40; i++) {
            long t = day0 + i * 86_400_000L;
            prices.append(i == 0 ? "" : ",").append("[").append(t).append(",100]");
            volumes.append(i == 0 ? "" : ",").append("[").append(t).append(",").append(i < 10 ? "1" : "30000000").append("]");
        }
        server.expect(requestTo(BASE + "/coins/solana/market_chart?vs_currency=usd&days=365&interval=daily"))
            .andRespond(withSuccess("{\"prices\":[" + prices + "],\"market_caps\":[],\"total_volumes\":[" + volumes + "]}",
                MediaType.APPLICATION_JSON));

        CoinMetadata meta = client.metadata(row("solana"));
        List<Venue> venues = client.venues(row("solana"));
        java.math.BigDecimal avg = client.avgVolume30d(row("solana"));

        assertThat(meta.categories()).containsExactly("Smart Contract Platform", "Layer 1 (L1)");
        assertThat(venues).hasSize(3);
        assertThat(venues.stream().filter(Venue::trusted).map(Venue::exchange)).containsExactly("Binance");
        assertThat(venues.getFirst().volumeUsd()).isEqualByComparingTo("1200000000");
        assertThat(avg).isEqualByComparingTo("30000000"); // last 30 days only
        server.verify();
    }

    private static MarketRow row(String id) {
        return new MarketRow(id, id, id, BigDecimal.ONE, null, null, null, 1, null, null, null, null, null, null, null, null);
    }

    @Test
    void globalCombinesDominanceAndStablecoinCap() {
        server.expect(requestTo(BASE + "/global")).andRespond(withSuccess("""
            {"data":{"total_market_cap":{"usd":3.2e12,"btc":35000000},"total_volume":{"usd":1.1e11},
                     "market_cap_percentage":{"btc":56.4,"eth":11.7},"updated_at":1764340200}}""",
            MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/coins/categories")).andRespond(withSuccess("""
            [{"id":"smart-contract-platform","market_cap":2.5e12},{"id":"stablecoins","market_cap":2.6e11}]""",
            MediaType.APPLICATION_JSON));

        GlobalRow g = client.global();

        assertThat(g.totalMcapUsd()).isEqualByComparingTo("3.2e12");
        assertThat(g.btcDominance()).isEqualByComparingTo("56.4");
        assertThat(g.ethDominance()).isEqualByComparingTo("11.7");
        assertThat(g.stablecoinMcapUsd()).isEqualByComparingTo("2.6e11");
        assertThat(g.providerUpdatedAt()).isEqualTo(Instant.ofEpochSecond(1764340200));
        assertThat(g.validationError()).isNull();
    }

    @Test
    void retriesAfter429ThenSucceeds() {
        HttpHeaders retryNow = new HttpHeaders();
        retryNow.add("Retry-After", "0");
        server.expect(times(2), requestTo(BASE + "/global"))
            .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).headers(retryNow));
        server.expect(requestTo(BASE + "/global")).andRespond(withSuccess(
            "{\"data\":{\"total_market_cap\":{\"usd\":1}}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/coins/categories")).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));

        assertThat(client.global().totalMcapUsd()).isEqualByComparingTo("1");
        server.verify();
    }

    @Test
    void givesUpAfterMaxAttempts() {
        HttpHeaders retryNow = new HttpHeaders();
        retryNow.add("Retry-After", "0");
        server.expect(times(com.zenith.ingestion.provider.PacedHttp.MAX_ATTEMPTS), requestTo(BASE + "/global"))
            .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).headers(retryNow));

        assertThatThrownBy(() -> client.global()).isInstanceOf(com.zenith.ingestion.provider.ProviderUnavailableException.class);
        server.verify();
    }

    @Test
    void invalidKeyIsNotRetried() {
        server.expect(times(1), requestTo(BASE + "/global")).andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        assertThatThrownBy(() -> client.global()).isInstanceOf(HttpClientErrorException.Unauthorized.class);
        server.verify();
    }

    @Test
    void missingKeyFailsBeforeAnyRequest() {
        var noKey = new CoinGeckoClient(RestClient.builder(), BASE, "", Duration.ZERO);
        assertThatThrownBy(noKey::global).isInstanceOf(IllegalStateException.class).hasMessageContaining("COINGECKO_API_KEY");
    }

    @Test
    void negativeSupplyIsRejected() {
        MarketRow row = new MarketRow("x", "x", "x", BigDecimal.ONE, null, null, null, 1, new BigDecimal("-1"), null, null, null, null, null, null, null);
        assertThat(row.validationError()).isEqualTo("negative value");
    }
}
