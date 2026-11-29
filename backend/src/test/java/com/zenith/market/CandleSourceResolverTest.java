package com.zenith.market;

import com.zenith.ingestion.provider.CandleProvider;
import com.zenith.ingestion.provider.MarketDataProvider.MarketRow;
import com.zenith.ingestion.provider.MarketDataProvider.Venue;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CandleSourceResolverTest {

    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-28T12:00:00Z"), ZoneOffset.UTC);

    /** In-memory exchange: base → (market, latest close), padded to a plausible size. */
    static final class FakeExchange implements CandleProvider {
        final String key;
        final Map<String, Market> markets = new HashMap<>();
        final Map<String, BigDecimal> closes = new HashMap<>();
        RuntimeException marketsError;

        FakeExchange(String key) {
            this.key = key;
            for (int i = 0; i < 30; i++) markets.put("PAD" + i, new Market("PAD" + i + "X", "PAD" + i, "USD"));
        }

        FakeExchange with(String base, String marketId, String quote, String close) {
            markets.put(base, new Market(marketId, base, quote));
            closes.put(marketId, new BigDecimal(close));
            return this;
        }

        @Override public String sourceName() { return key; }
        @Override public String providerKey() { return key; }
        @Override public Set<String> venueIds() { return Set.of(key); }
        @Override public Map<String, Market> usdMarkets() {
            if (marketsError != null) throw marketsError;
            return markets;
        }
        @Override public List<DailyCandle> dailyCandles(Market m, LocalDate from, LocalDate to) {
            BigDecimal c = closes.get(m.marketId());
            return List.of(new DailyCandle(to, c, c, c, c, BigDecimal.ONE, false));
        }
    }

    static MarketRow coin(String id, String symbol, String price) {
        return new MarketRow(id, symbol, symbol, new BigDecimal(price), null, null, null, 1, null, null, null, null, null, null, null, null);
    }

    static Venue listed(String exchangeId, String pair) {
        return new Venue(exchangeId, exchangeId, pair, BigDecimal.TEN, "high", true, false, null);
    }

    static CandleSourceResolver resolver(CandleProvider... order) {
        return new CandleSourceResolver(List.of(order), Arrays.stream(order).map(CandleProvider::providerKey).toList(), CLOCK);
    }

    @Test
    void acceptsMarketsListedByAggregatorAndWithinTwoPercentInPriorityOrder() {
        var coinbase = new FakeExchange("coinbase").with("BTC", "BTC-USD", "USD", "59400");
        var binance = new FakeExchange("binance").with("BTC", "BTCUSDT", "USDT", "59500");

        var r = resolver(coinbase, binance).resolve(List.of(coin("btc-bitcoin", "BTC", "59471")),
            Map.of("btc-bitcoin", List.of(listed("coinbase", "BTC/USD"), listed("binance", "BTC/USDT"))), Map.of())
            .get("btc-bitcoin");

        assertThat(r.verified()).extracting(CandleSourceResolver.Verified::providerKey).containsExactly("coinbase", "binance");
        assertThat(r.verified().getFirst().quoteAsset()).isEqualTo("USD");
        assertThat(r.summary()).contains("coinbase BTC-USD (USD) close 59400, 0.12% from reference; listed by aggregator");
    }

    @Test
    void binanceIsUsedWhenCoinbaseLacksAMarket() {
        var coinbase = new FakeExchange("coinbase");
        var binance = new FakeExchange("binance").with("SUI", "SUIUSDT", "USDT", "3.01");

        var r = resolver(coinbase, binance).resolve(List.of(coin("sui-sui", "SUI", "3.00")),
            Map.of("sui-sui", List.of(listed("binance", "SUI/USDT"))), Map.of()).get("sui-sui");

        assertThat(r.verified()).extracting(CandleSourceResolver.Verified::providerKey).containsExactly("binance");
        assertThat(r.rejected().get("coinbase")).isEqualTo("no USD/stablecoin market for SUI");
    }

    @Test
    void symbolAndPriceAloneAreNotEnoughWithoutAggregatorListing() {
        // Same ticker, plausible price, but the aggregator does not list this coin on Binance: likely a different asset.
        var binance = new FakeExchange("binance").with("ABC", "ABCUSDT", "USDT", "1.00");

        var r = resolver(binance).resolve(List.of(coin("abc-abc", "ABC", "1.00")),
            Map.of("abc-abc", List.of(listed("binance-us", "ABC/USDT"), listed("binance", "ABC/BTC"))), Map.of()).get("abc-abc");

        assertThat(r.verified()).isEmpty();
        assertThat(r.rejected().get("binance")).isEqualTo("aggregator does not list ABC/USDT on binance for this coin");
    }

    @Test
    void rejectsListedMarketsWithPriceMismatch() {
        var binance = new FakeExchange("binance").with("ABC", "ABCUSDT", "USDT", "1.20");
        var r = resolver(binance).resolve(List.of(coin("abc-abc", "ABC", "1.00")),
            Map.of("abc-abc", List.of(listed("binance", "ABC/USDT"))), Map.of()).get("abc-abc");
        assertThat(r.rejected().get("binance")).startsWith("price mismatch: ABCUSDT (USDT) close 1.2, 20.00%");
    }

    @Test
    void withoutFreshVenueEvidenceNothingNewIsLearned() {
        var binance = new FakeExchange("binance").with("BTC", "BTCUSDT", "USDT", "59500");
        var r = resolver(binance).resolve(List.of(coin("btc-bitcoin", "BTC", "59471")), Map.of(), Map.of()).get("btc-bitcoin");
        assertThat(r.verified()).isEmpty();
        assertThat(r.rejected()).isEmpty();                  // stored mapping is not deactivated
        assertThat(r.failed()).containsKey("binance");
    }

    @Test
    void aMarketBelongsToOneCoinOnly() {
        var binance = new FakeExchange("binance").with("DUP", "DUPUSDT", "USDT", "5");
        var venues = List.of(listed("binance", "DUP/USDT"));

        var result = resolver(binance).resolve(List.of(coin("dup-a", "DUP", "5"), coin("dup-b", "DUP", "5.01")),
            Map.of("dup-a", venues, "dup-b", venues), Map.of());

        assertThat(result.get("dup-a").verified()).hasSize(1);
        assertThat(result.get("dup-b").rejected().get("binance")).isEqualTo("DUPUSDT already claimed by dup-a");
    }

    @Test
    void providerOutageAndImplausibleMarketListsAreFailuresNotRejections() {
        var down = new FakeExchange("coinbase");
        down.marketsError = new IllegalStateException("connect timed out");
        var blockPage = new FakeExchange("binance");
        blockPage.markets.clear(); // e.g. a 200 OK geo-block page parsed as an empty list

        var r = resolver(down, blockPage).resolve(List.of(coin("btc-bitcoin", "BTC", "2")),
            Map.of("btc-bitcoin", List.of()), Map.of()).get("btc-bitcoin");

        assertThat(r.rejected()).isEmpty();
        assertThat(r.failed()).containsEntry("coinbase", "connect timed out")
            .containsEntry("binance", "implausible market list (0 USD markets)");
    }

    @Test
    void massRejectionOfExistingMappingsIsTreatedAsAnAnomaly() {
        var binance = new FakeExchange("binance"); // suddenly lists none of our coins
        List<MarketRow> coins = List.of(coin("a-a", "AAA", "1"), coin("b-b", "BBB", "1"), coin("c-c", "CCC", "1"));
        Map<String, Set<String>> mapped = Map.of("a-a", Set.of("binance"), "b-b", Set.of("binance"), "c-c", Set.of("binance"));

        var result = resolver(binance).resolve(coins, Map.of("a-a", List.of(), "b-b", List.of(), "c-c", List.of()), mapped);

        result.values().forEach(r -> {
            assertThat(r.rejected()).isEmpty();
            assertThat(r.failed().get("binance")).startsWith("mass rejection (3/3 existing mappings)");
        });
    }

    @Test
    void unknownProviderInConfigFailsFast() {
        assertThatThrownBy(() -> new CandleSourceResolver(List.of(new FakeExchange("binance")), List.of("kraken"), CLOCK))
            .hasMessageContaining("Unknown candle provider 'kraken'");
    }
}
