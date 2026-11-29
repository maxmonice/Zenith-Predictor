package com.zenith.ingestion.provider.coinpaprika;

import com.zenith.ingestion.provider.MarketDataProvider.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Response shapes captured live from api.coinpaprika.com (keyless) on 2026-11-28/29. */
class CoinPaprikaClientTest {

    static final String BASE = "https://paprika.test";
    static final String TICKERS = """
        [{"id":"btc-bitcoin","name":"Bitcoin","symbol":"BTC","rank":1,"total_supply":20118572,"max_supply":21000000,
          "beta_value":1.06244,"first_data_at":"2010-07-17T00:00:00Z","last_updated":"2026-11-28T22:23:05Z",
          "quotes":{"USD":{"price":59272.11267896081,"volume_24h":9926940359.415909,"market_cap":1192470266523}}},
         {"id":"eth-ethereum","name":"Ethereum","symbol":"ETH","rank":2,"total_supply":120700000,"max_supply":0,
          "first_data_at":"2015-08-07T00:00:00Z","last_updated":"2026-11-28T22:23:05Z",
          "quotes":{"USD":{"price":1650,"volume_24h":7000000000,"market_cap":199155000000}}},
         {"id":"far-away","name":"Far","symbol":"FAR","rank":61,"total_supply":1,"max_supply":1,
          "first_data_at":"2020-01-01T00:00:00Z","last_updated":"2026-11-28T22:23:05Z",
          "quotes":{"USD":{"price":1,"volume_24h":1,"market_cap":1}}}]""";

    MockRestServiceServer server;
    CoinPaprikaClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder b = RestClient.builder();
        server = MockRestServiceServer.bindTo(b).build();
        client = new CoinPaprikaClient(b, BASE, Duration.ZERO, null);
    }

    @Test
    void tickersDeriveCirculatingSupplyAndFdvWithBasis() {
        server.expect(requestTo(BASE + "/v1/tickers?quotes=USD")).andExpect(header("User-Agent", "zenith-predictor"))
            .andRespond(withSuccess(TICKERS, MediaType.APPLICATION_JSON));

        List<MarketRow> rows = client.topByMarketCap(60);

        assertThat(rows).extracting(MarketRow::externalId).containsExactly("btc-bitcoin", "eth-ethereum");
        MarketRow btc = rows.getFirst();
        // market_cap / price, because CoinPaprika's free plan omits circulating_supply. Live it matched total_supply
        // (20,118,572) and CoinMarketCap's reported 20,117,925 to within 0.003%.
        BigDecimal expected = new BigDecimal("1192470266523").divide(new BigDecimal("59272.11267896081"), java.math.MathContext.DECIMAL64);
        assertThat(btc.circulatingSupply()).isEqualByComparingTo(expected.setScale(8, java.math.RoundingMode.HALF_UP));
        assertThat(btc.circulatingSupply().subtract(new BigDecimal("20118572")).abs()).isLessThan(new BigDecimal("1000"));
        assertThat(btc.basis().circulating()).isEqualTo("DERIVED");
    }

    @Test
    void fdvUsesMaxSupplyElseTotalSupply() {
        server.expect(requestTo(BASE + "/v1/tickers?quotes=USD")).andRespond(withSuccess(TICKERS, MediaType.APPLICATION_JSON));
        List<MarketRow> rows = client.topByMarketCap(60);

        MarketRow btc = rows.get(0);
        assertThat(btc.fdvUsd()).isEqualByComparingTo(new BigDecimal("59272.11267896081").multiply(new BigDecimal("21000000")).setScale(2, java.math.RoundingMode.HALF_UP));
        assertThat(btc.basis().fdv()).isEqualTo("DERIVED_MAX_SUPPLY");
        MarketRow eth = rows.get(1); // max_supply 0 = no cap
        assertThat(eth.fdvUsd()).isEqualByComparingTo(new BigDecimal("1650").multiply(new BigDecimal("120700000")));
        assertThat(eth.basis().fdv()).isEqualTo("DERIVED_TOTAL_SUPPLY");
        assertThat(eth.basis().derivation()).startsWith("coinpaprika-derivation-v1");
        assertThat(eth.listedSince()).isEqualTo(LocalDate.of(2015, 8, 7));
        assertThat(btc.validationError()).isNull();
    }

    @Test
    void detailsCombineTagsContractsTrustedSpotVenuesAndVolume() {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        server.expect(requestTo(BASE + "/v1/coins/uni-uniswap")).andRespond(withSuccess("""
            {"id":"uni-uniswap","name":"Uniswap","symbol":"UNI","type":"token","platform":"arb-arbitrum",
             "contract":"0xfa7f8980b0f1e64a2062791cc3b0871572f1f7f0",
             "contracts":[{"contract":"0x1f9840a85d5af5bf1d1762f925bdaddc4201f984","platform":"eth-ethereum","type":"ERC20"}],
             "tags":[{"id":"defi","name":"DeFi"},{"id":"erc20","name":"ERC20"}]}""", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/v1/coins/uni-uniswap/markets?quotes=USD")).andRespond(withSuccess("""
            [{"exchange_id":"binance","exchange_name":"Binance","pair":"UNI/USDT","category":"Spot","outlier":false,
              "adjusted_volume_24h_share":8.99,"quotes":{"USD":{"price":7.1,"volume_24h":85441052.23}},"trust_score":"high"},
             {"exchange_id":"shady","exchange_name":"Shady","pair":"UNI/USDT","category":"Spot","outlier":true,
              "adjusted_volume_24h_share":0.1,"quotes":{"USD":{"price":7.9,"volume_24h":5}},"trust_score":"high"},
             {"exchange_id":"binance-futures","exchange_name":"Binance Futures","pair":"UNI/USDT","category":"Derivatives",
              "outlier":false,"quotes":{"USD":{"volume_24h":999}},"trust_score":"high"}]""", MediaType.APPLICATION_JSON));
        StringBuilder hist = new StringBuilder("[");
        for (int i = 31; i >= 0; i--) {
            if (i < 31) hist.append(',');
            hist.append("{\"timestamp\":\"").append(today.minusDays(i)).append("T00:00:00Z\",\"price\":7,\"volume_24h\":")
                .append(i == 0 ? 1 : 30_000_000).append(",\"market_cap\":1}");
        }
        server.expect(requestTo(BASE + "/v1/tickers/uni-uniswap/historical?start=" + today.minusDays(31) + "&interval=1d"))
            .andRespond(withSuccess(hist.append(']').toString(), MediaType.APPLICATION_JSON));

        CoinMetadata meta = client.metadata(row("uni-uniswap", "UNI"));
        List<Venue> venues = client.venues(row("uni-uniswap", "UNI"));
        BigDecimal avg = client.avgVolume30d(row("uni-uniswap", "UNI"));

        assertThat(meta.categories()).containsExactly("defi", "erc20");
        assertThat(meta.assetType()).isEqualTo("token");
        assertThat(meta.contracts()).containsExactly(new Contract("eth-ethereum", "0x1f9840a85d5af5bf1d1762f925bdaddc4201f984"),
            new Contract("arb-arbitrum", "0xfa7f8980b0f1e64a2062791cc3b0871572f1f7f0"));
        assertThat(venues).extracting(Venue::exchangeId).containsExactly("binance", "shady"); // derivatives dropped
        assertThat(venues).extracting(Venue::trusted).containsExactly(true, false);           // outlier untrusted
        assertThat(avg).isEqualByComparingTo("30000000");                                     // today's partial ignored
        server.verify();
    }

    @Test
    void quotaResponsesSurfaceAsProviderUnavailableWithRetryAfter() {
        HttpHeaders twoDays = new HttpHeaders();
        twoDays.add("Retry-After", "178403");
        server.expect(requestTo(BASE + "/v1/coins/btc-bitcoin/markets?quotes=USD"))
            .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).headers(twoDays));
        server.expect(requestTo(BASE + "/v1/coins/btc-bitcoin")).andRespond(withStatus(HttpStatus.PAYMENT_REQUIRED)
            .contentType(MediaType.APPLICATION_JSON)
            .body("{\"type\":\"payment_required\",\"soft_limit\":\"60 requests per hour\"}"));

        var e1 = org.assertj.core.api.Assertions.catchThrowableOfType(
            com.zenith.ingestion.provider.ProviderUnavailableException.class, () -> client.venues(row("btc-bitcoin", "BTC")));
        assertThat(e1.retryAfter()).isEqualTo(Duration.ofSeconds(178403));
        var e2 = org.assertj.core.api.Assertions.catchThrowableOfType(
            com.zenith.ingestion.provider.ProviderUnavailableException.class, () -> client.metadata(row("btc-bitcoin", "BTC")));
        assertThat(e2.getMessage()).contains("60 requests per hour");
    }

    @Test
    void globalReadsTotalsAndBtcDominance() {
        server.expect(requestTo(BASE + "/v1/global")).andRespond(withSuccess("""
            {"market_cap_usd":2126420479235,"volume_24h_usd":72364682820,"bitcoin_dominance_percentage":56.08,
             "cryptocurrencies_number":12000,"last_updated":1795904754}""", MediaType.APPLICATION_JSON));
        GlobalRow g = client.global();
        assertThat(g.totalMcapUsd()).isEqualByComparingTo("2126420479235");
        assertThat(g.btcDominance()).isEqualByComparingTo("56.08");
        assertThat(g.ethDominance()).isNull();       // not provided; never invented
        assertThat(g.stablecoinMcapUsd()).isNull();
        assertThat(g.validationError()).isNull();
    }

    private static MarketRow row(String id, String symbol) {
        return new MarketRow(id, symbol, symbol, BigDecimal.ONE, null, null, null, 1, null, null, null, null, null,
            LocalDate.of(2020, 1, 1), null, Basis.REPORTED);
    }
}
