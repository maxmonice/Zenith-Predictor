package com.zenith.ingestion.provider.exchange;

import com.zenith.ingestion.provider.CandleProvider.DailyCandle;
import com.zenith.ingestion.provider.CandleProvider.Market;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Response shapes as returned live by data-api.binance.vision and api.exchange.coinbase.com on 2026-11-28. */
class ExchangeClientsTest {

    @Test
    void binancePrefersUsdtAndSkipsNonTradingSymbols() {
        RestClient.Builder b = RestClient.builder();
        var server = MockRestServiceServer.bindTo(b).build();
        var binance = new BinanceClient(b, "https://bn.test", Duration.ZERO);
        server.expect(requestTo("https://bn.test/api/v3/exchangeInfo")).andRespond(withSuccess("""
            {"symbols":[
              {"symbol":"BTCUSDC","status":"TRADING","baseAsset":"BTC","quoteAsset":"USDC"},
              {"symbol":"BTCUSDT","status":"TRADING","baseAsset":"BTC","quoteAsset":"USDT"},
              {"symbol":"OLDUSDT","status":"BREAK","baseAsset":"OLD","quoteAsset":"USDT"},
              {"symbol":"ETHBTC","status":"TRADING","baseAsset":"ETH","quoteAsset":"BTC"}]}""", MediaType.APPLICATION_JSON));

        Map<String, Market> markets = binance.usdMarkets();

        assertThat(markets).containsOnlyKeys("BTC");
        assertThat(markets.get("BTC")).isEqualTo(new Market("BTCUSDT", "BTC", "USDT"));
    }

    @Test
    void binanceKlinesParseStringPricesAndUtcDays() {
        RestClient.Builder b = RestClient.builder();
        var server = MockRestServiceServer.bindTo(b).build();
        var binance = new BinanceClient(b, "https://bn.test", Duration.ZERO);
        server.expect(requestTo("https://bn.test/api/v3/klines?symbol=BTCUSDT&interval=1d"
                + "&startTime=1764201600000&endTime=1764374399999&limit=1000"))
            .andRespond(withSuccess("""
                [[1764201600000,"60577.18000000","62248.91000000","58792.37000000","59923.10000000","21002.83346000",1764287999999,"0",1,"0","0","0"],
                 [1764288000000,"59923.10000000","60266.01000000","58934.56000000","59477.75000000","7085.34001000",1764374399999,"0",1,"0","0","0"]]""",
                MediaType.APPLICATION_JSON));

        List<DailyCandle> c = binance.dailyCandles(new Market("BTCUSDT", "BTC", "USDT"),
            LocalDate.of(2025, 11, 27), LocalDate.of(2025, 11, 28));

        assertThat(c).extracting(DailyCandle::day).containsExactly(LocalDate.of(2025, 11, 27), LocalDate.of(2025, 11, 28));
        assertThat(c.getFirst().open()).isEqualByComparingTo("60577.18");
        assertThat(c.getFirst().high()).isEqualByComparingTo("62248.91");
        assertThat(c.getFirst().close()).isEqualByComparingTo("59923.10");
        assertThat(c.getFirst().complete()).isTrue(); // closed in the past
    }

    @Test
    void binanceBanWithRetryAfterIsRetried() {
        RestClient.Builder b = RestClient.builder();
        var server = MockRestServiceServer.bindTo(b).build();
        var binance = new BinanceClient(b, "https://bn.test", Duration.ZERO);
        HttpHeaders retry = new HttpHeaders();
        retry.add("Retry-After", "0");
        server.expect(times(1), requestTo("https://bn.test/api/v3/exchangeInfo"))
            .andRespond(withStatus(HttpStatus.I_AM_A_TEAPOT).headers(retry));
        server.expect(requestTo("https://bn.test/api/v3/exchangeInfo")).andRespond(withSuccess("{\"symbols\":[]}", MediaType.APPLICATION_JSON));

        assertThat(binance.usdMarkets()).isEmpty();
        server.verify();
    }

    @Test
    void coinbaseCandlesAreReorderedOldestFirstWithOhlcMapped() {
        RestClient.Builder b = RestClient.builder();
        var server = MockRestServiceServer.bindTo(b).build();
        var coinbase = new CoinbaseClient(b, "https://cb.test", Duration.ZERO);
        server.expect(requestTo("https://cb.test/products/BTC-USD/candles?granularity=86400"
                + "&start=2025-11-27T00%3A00%3A00Z&end=2025-11-28T00%3A00%3A00Z"))
            .andExpect(header("User-Agent", "zenith-predictor"))
            .andRespond(withSuccess("""
                [[1764288000,58872.5,60200,59858.49,59458.09,3134.58648613],
                 [1764201600,58700,62140.28,60495.56,59858.49,15239.78891719]]""", MediaType.APPLICATION_JSON));

        List<DailyCandle> c = coinbase.dailyCandles(new Market("BTC-USD", "BTC", "USD"),
            LocalDate.of(2025, 11, 27), LocalDate.of(2025, 11, 28));

        assertThat(c).extracting(DailyCandle::day).containsExactly(LocalDate.of(2025, 11, 27), LocalDate.of(2025, 11, 28));
        DailyCandle first = c.getFirst(); // [time, low, high, open, close, volume]
        assertThat(first.low()).isEqualByComparingTo("58700");
        assertThat(first.high()).isEqualByComparingTo("62140.28");
        assertThat(first.open()).isEqualByComparingTo("60495.56");
        assertThat(first.close()).isEqualByComparingTo("59858.49");
    }

    @Test
    void coinbaseMarketsPreferUsdAndSkipDisabledProducts() {
        RestClient.Builder b = RestClient.builder();
        var server = MockRestServiceServer.bindTo(b).build();
        var coinbase = new CoinbaseClient(b, "https://cb.test", Duration.ZERO);
        server.expect(requestTo("https://cb.test/products")).andRespond(withSuccess("""
            [{"id":"BTC-USDT","base_currency":"BTC","quote_currency":"USDT","status":"online","trading_disabled":false},
             {"id":"BTC-USD","base_currency":"BTC","quote_currency":"USD","status":"online","trading_disabled":false},
             {"id":"XYZ-USD","base_currency":"XYZ","quote_currency":"USD","status":"delisted","trading_disabled":true}]""",
            MediaType.APPLICATION_JSON));

        Map<String, Market> markets = coinbase.usdMarkets();
        assertThat(markets).containsOnlyKeys("BTC");
        assertThat(markets.get("BTC").marketId()).isEqualTo("BTC-USD");
    }

    @Test
    void coinbaseLongRangesArePagedInBlocksOf300Days() {
        RestClient.Builder b = RestClient.builder();
        var server = MockRestServiceServer.bindTo(b).build();
        var coinbase = new CoinbaseClient(b, "https://cb.test", Duration.ZERO);
        // 2024-01-01..2024-10-27 is 301 days: 300 in the first request, 1 in the second.
        server.expect(requestTo("https://cb.test/products/BTC-USD/candles?granularity=86400"
                + "&start=2024-01-01T00%3A00%3A00Z&end=2024-10-26T00%3A00%3A00Z"))
            .andRespond(withSuccess("[[1729900800,1,3,2,2.5,10],[1704067200,1,3,2,2.5,10]]", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://cb.test/products/BTC-USD/candles?granularity=86400"
                + "&start=2024-10-27T00%3A00%3A00Z&end=2024-10-27T00%3A00%3A00Z"))
            .andRespond(withSuccess("[[1729987200,1,3,2,2.5,10]]", MediaType.APPLICATION_JSON));

        List<DailyCandle> c = coinbase.dailyCandles(new Market("BTC-USD", "BTC", "USD"), LocalDate.of(2024, 1, 1), LocalDate.of(2024, 10, 27));

        server.verify();
        assertThat(c).extracting(DailyCandle::day)
            .containsExactly(LocalDate.of(2024, 1, 1), LocalDate.of(2024, 10, 26), LocalDate.of(2024, 10, 27));
    }

    @Test
    void binanceLongRangesArePagedInBlocksOf1000Days() {
        RestClient.Builder b = RestClient.builder();
        var server = MockRestServiceServer.bindTo(b).build();
        var binance = new BinanceClient(b, "https://bn.test", Duration.ZERO);
        // 2020-01-01..2022-09-27 is 1001 days.
        server.expect(requestTo("https://bn.test/api/v3/klines?symbol=BTCUSDT&interval=1d"
                + "&startTime=1577836800000&endTime=1664236799999&limit=1000"))
            .andRespond(withSuccess("[[1577836800000,\"1\",\"2\",\"1\",\"1.5\",\"5\",1577923199999]]", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://bn.test/api/v3/klines?symbol=BTCUSDT&interval=1d"
                + "&startTime=1664236800000&endTime=1664323199999&limit=1000"))
            .andRespond(withSuccess("[[1664236800000,\"1\",\"2\",\"1\",\"1.5\",\"5\",1664323199999]]", MediaType.APPLICATION_JSON));

        List<DailyCandle> c = binance.dailyCandles(new Market("BTCUSDT", "BTC", "USDT"), LocalDate.of(2020, 1, 1), LocalDate.of(2022, 9, 27));

        server.verify();
        assertThat(c).extracting(DailyCandle::day).containsExactly(LocalDate.of(2020, 1, 1), LocalDate.of(2022, 9, 27));
    }
}
