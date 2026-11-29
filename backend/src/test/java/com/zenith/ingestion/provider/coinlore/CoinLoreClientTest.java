package com.zenith.ingestion.provider.coinlore;

import com.zenith.ingestion.provider.CrossCheckProvider.CrossCheckRow;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Shape captured live from api.coinlore.net on 2026-11-29 (numbers mostly as strings). */
class CoinLoreClientTest {

    @Test
    void parsesStringNumbersAndStopsOnShortPage() {
        RestClient.Builder b = RestClient.builder();
        var server = MockRestServiceServer.bindTo(b).build();
        var client = new CoinLoreClient(b, "https://lore.test", Duration.ZERO);
        server.expect(requestTo("https://lore.test/api/tickers/?start=0&limit=100")).andRespond(withSuccess("""
            {"data":[{"id":"90","symbol":"BTC","name":"Bitcoin","nameid":"bitcoin","rank":1,"price_usd":"59327.07",
                      "market_cap_usd":"1184812176607.50","volume24":80863008918.1316,"csupply":"19970852.00",
                      "tsupply":"19970852","msupply":"21000000"}],
             "info":{"coins_num":14992,"time":1795904646}}""", MediaType.APPLICATION_JSON));

        List<CrossCheckRow> rows = client.top(100);

        assertThat(rows).hasSize(1);
        CrossCheckRow btc = rows.getFirst();
        assertThat(btc.externalId()).isEqualTo("90");
        assertThat(btc.slug()).isEqualTo("bitcoin");
        assertThat(btc.priceUsd()).isEqualByComparingTo("59327.07");
        assertThat(btc.circulatingSupply()).isEqualByComparingTo("19970852");
        server.verify();
    }
}
