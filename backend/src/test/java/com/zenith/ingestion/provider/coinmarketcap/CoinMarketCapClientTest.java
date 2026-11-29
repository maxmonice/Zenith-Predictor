package com.zenith.ingestion.provider.coinmarketcap;

import com.zenith.ingestion.provider.MarketDataProvider.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

/** The listing record below is the shape returned live by /v3/cryptocurrency/listings/latest on 2026-11-28. */
class CoinMarketCapClientTest {

    static final String BASE = "https://pro-api.cmc.test";
    static final String BTC = """
        {"tags":["mineable","pow","store-of-value"],"id":1,"name":"Bitcoin","symbol":"BTC","slug":"bitcoin",
         "infinite_supply":false,"circulating_supply":20117925,"total_supply":20117925,"max_supply":21000000,
         "date_added":"2010-07-13T00:00:00.000Z","num_market_pairs":12794,"cmc_rank":1,
         "last_updated":"2026-11-28T15:59:48.015Z",
         "quote":[{"id":2781,"symbol":"USD","price":59471.14023027285,"volume_24h":16355089649.136824,
                   "volume_30d":616488210208.225,"market_cap":1196435938817.1118,
                   "fully_diluted_market_cap":1248893944835.73,"last_updated":"2026-11-28T15:59:48.015Z"}]}""";

    /** URI variables are percent-encoded (",", ":"); servers decode them. */
    static final String AUX_ENCODED = CoinMarketCapClient.AUX.replace(",", "%2C");

    MockRestServiceServer server;
    CoinMarketCapClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new CoinMarketCapClient(builder, BASE, "cmc-key", Duration.ZERO);
    }

    @Test
    void listingRowCarriesSupplyFdvTagsAgeAndVolume() {
        server.expect(requestTo(BASE + "/v3/cryptocurrency/listings/latest?start=1&limit=60&sort=market_cap&aux="
                + AUX_ENCODED))
            .andExpect(header("X-CMC_PRO_API_KEY", "cmc-key"))
            .andRespond(withSuccess("{\"status\":{\"error_code\":\"0\",\"credit_count\":1},\"data\":[" + BTC + "]}",
                MediaType.APPLICATION_JSON));

        MarketRow btc = client.topByMarketCap(60).getFirst();

        assertThat(btc.externalId()).isEqualTo("1");
        assertThat(btc.symbol()).isEqualTo("BTC");
        assertThat(btc.rank()).isEqualTo(1);
        assertThat(btc.priceUsd()).isEqualByComparingTo("59471.14023027285");
        assertThat(btc.fdvUsd()).isEqualByComparingTo("1248893944835.73");
        assertThat(btc.circulatingSupply()).isEqualByComparingTo("20117925");
        assertThat(btc.maxSupply()).isEqualByComparingTo("21000000");
        assertThat(btc.tags()).containsExactly("mineable", "pow", "store-of-value");
        assertThat(btc.listedSince()).isEqualTo(LocalDate.of(2010, 7, 13));
        assertThat(btc.avgVolume30dUsd()).isEqualByComparingTo("20549607006.94"); // volume_30d / 30
        assertThat(btc.providerUpdatedAt()).isEqualTo(Instant.parse("2026-11-28T15:59:48.015Z"));
        assertThat(btc.validationError()).isNull();
    }

    @Test
    void quotesAcceptIdKeyedObjectShapeToo() {
        server.expect(requestTo(BASE + "/v3/cryptocurrency/quotes/latest?id=1&aux=" + AUX_ENCODED))
            .andRespond(withSuccess("{\"data\":{\"1\":" + BTC + "}}", MediaType.APPLICATION_JSON));
        assertThat(client.markets(List.of("1"))).extracting(MarketRow::symbol).containsExactly("BTC");
    }

    @Test
    void detailsUseListingFieldsPlusMarketPairs() {
        MarketRow row = CoinMarketCapClient.rows(json("{\"data\":[" + BTC + "]}")).getFirst();
        server.expect(requestTo(BASE + "/v2/cryptocurrency/market-pairs/latest?id=1&category=spot&limit=100"))
            .andRespond(withSuccess("""
                {"data":{"id":1,"symbol":"BTC","market_pairs":[
                  {"exchange":{"id":270,"name":"Binance"},"market_pair":"BTC/USDT","outlier_detected":0,
                   "quote":{"exchange_reported":{"price":59470},"USD":{"price":59471,"volume_24h":3100000000}}},
                  {"exchange":{"id":999,"name":"Wash Ex"},"market_pair":"BTC/USDT","outlier_detected":1,
                   "quote":{"USD":{"price":59000,"volume_24h":9000000000}}}]}}""", MediaType.APPLICATION_JSON));

        CoinMetadata meta = client.metadata(row);   // free: from the listing row
        List<Venue> venues = client.venues(row);    // 1 credit

        assertThat(meta.categories()).containsExactly("mineable", "pow", "store-of-value");
        assertThat(client.avgVolume30d(row)).isEqualByComparingTo("20549607006.94");
        assertThat(venues).extracting(Venue::exchange, Venue::trusted)
            .containsExactly(org.assertj.core.groups.Tuple.tuple("Binance", true), org.assertj.core.groups.Tuple.tuple("Wash Ex", false));
        assertThat(venues.getFirst().volumeUsd()).isEqualByComparingTo("3100000000");
    }

    @Test
    void globalReadsDominanceAndStablecoinCap() {
        server.expect(requestTo(BASE + "/v1/global-metrics/quotes/latest")).andRespond(withSuccess("""
            {"data":{"btc_dominance":58.5855,"eth_dominance":11.2,"last_updated":"2026-11-28T15:55:00.000Z",
                     "quote":{"USD":{"total_market_cap":2041752444181.33,"total_volume_24h":46812305487.89,
                                     "stablecoin_market_cap":260000000000}}}}""", MediaType.APPLICATION_JSON));

        GlobalRow g = client.global();

        assertThat(g.totalMcapUsd()).isEqualByComparingTo("2041752444181.33");
        assertThat(g.btcDominance()).isEqualByComparingTo("58.5855");
        assertThat(g.stablecoinMcapUsd()).isEqualByComparingTo("260000000000");
        assertThat(g.validationError()).isNull();
    }

    @Test
    void planNotAuthorisedIsNotRetried() {
        server.expect(times(1), requestTo(BASE + "/v1/global-metrics/quotes/latest")).andRespond(withStatus(HttpStatus.FORBIDDEN)
            .contentType(MediaType.APPLICATION_JSON)
            .body("{\"status\":{\"error_code\":1006,\"error_message\":\"Your API Key subscription plan doesn't support this endpoint.\"}}"));
        assertThatThrownBy(client::global).isInstanceOf(HttpClientErrorException.Forbidden.class)
            .hasMessageContaining("doesn't support this endpoint");
        server.verify();
    }

    @Test
    void missingKeyFailsBeforeAnyRequest() {
        var noKey = new CoinMarketCapClient(RestClient.builder(), BASE, " ", Duration.ZERO);
        assertThatThrownBy(noKey::global).isInstanceOf(IllegalStateException.class).hasMessageContaining("COINMARKETCAP_API_KEY");
    }

    private static com.fasterxml.jackson.databind.JsonNode json(String s) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
