package com.zenith.market;

import com.zenith.TestcontainersConfig;
import com.zenith.ingestion.provider.CandleProvider.DailyCandle;
import com.zenith.ingestion.provider.exchange.BinanceClient;
import com.zenith.ingestion.provider.exchange.CoinbaseClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Candle ingestion (M2.3) against real PostgreSQL with mocked exchanges. */
@SpringBootTest(properties = {"zenith.admin.username=admin", "zenith.admin.password=integration-test-password"})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Import(TestcontainersConfig.class)
class CandleIntegrationTest {

    // Real providerKey()/sourceName() (constants), stubbed network calls.
    @MockitoBean(answers = Answers.CALLS_REAL_METHODS) CoinbaseClient coinbase;
    @MockitoBean(answers = Answers.CALLS_REAL_METHODS) BinanceClient binance;
    @MockitoBean Clock clock;
    @Autowired CandleService service;
    @Autowired JdbcClient db;
    @Autowired MockMvc mvc;

    static final LocalDate TODAY = LocalDate.of(2026, 11, 29);
    Instant now = TODAY.atTime(1, 0).toInstant(ZoneOffset.UTC);
    long btc, eth;

    @BeforeEach
    void reset() {
        db.sql("truncate daily_candle, universe_membership, coin_provider_ref, coin, job_run restart identity cascade").update();
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        when(clock.instant()).thenAnswer(inv -> now);
        btc = coin("BTC", true);
        eth = coin("ETH", true);
        coin("OLD", false); // former member: never fetched
        ref(btc, "coinbase", "BTC-USD", "USD");
        ref(btc, "binance", "BTCUSDT", "USDT");
        ref(eth, "binance", "ETHUSDT", "USDT");
        ref(3, "coinbase", "OLD-USD", "USD");
        series(coinbase, "BTC-USD", 100);
        series(binance, "BTCUSDT", 100);
        series(binance, "ETHUSDT", 10);
    }

    private long coin(String symbol, boolean member) {
        long id = db.sql("insert into coin (symbol, name) values (?, ?) returning id").params(symbol, symbol).query(Long.class).single();
        db.sql("insert into universe_membership (coin_id, valid_from, valid_to, rule_version, reason) values (?, date '2026-01-01', ?, 'v3', 't')")
            .params(id, member ? null : LocalDate.of(2026, 6, 1)).update();
        return id;
    }

    private void ref(long coinId, String provider, String market, String quote) {
        db.sql("insert into coin_provider_ref (coin_id, provider, external_id, quote_asset, match_method) values (?, ?, ?, ?, 'EXCHANGE_VERIFIED')")
            .params(coinId, provider, market, quote).update();
    }

    /** The exchange returns a flat close for every requested day up to today, today's candle incomplete. */
    private void series(Object client, String marketId, double close) {
        var p = (com.zenith.ingestion.provider.CandleProvider) client;
        doAnswer(inv -> {
            LocalDate from = inv.getArgument(1), to = inv.getArgument(2);
            List<DailyCandle> out = new ArrayList<>();
            for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
                BigDecimal c = BigDecimal.valueOf(close);
                out.add(new DailyCandle(d, c, c.add(BigDecimal.ONE), c.subtract(BigDecimal.ONE), c, new BigDecimal("2"), d.isBefore(today())));
            }
            return out;
        }).when(p).dailyCandles(argThat(m -> m != null && m.marketId().equals(marketId)), any(), any());
    }

    private LocalDate today() {
        return LocalDate.ofInstant(now, ZoneOffset.UTC);
    }

    private long count(String sql, Object... params) {
        return db.sql(sql).params(params).query(Long.class).single();
    }

    @Test
    void backfillStoresCompleteValidatedCandlesForMemberMappingsOnly() {
        var report = service.ingest();

        assertThat(report.series()).isEqualTo(3);
        assertThat(report.stored()).isEqualTo(3 * 365);
        assertThat(report.failedSeries()).isZero();
        verify(coinbase).dailyCandles(argThat(m -> m.marketId().equals("BTC-USD")), eq(TODAY.minusDays(365)), eq(TODAY.minusDays(1)));
        verify(coinbase, never()).dailyCandles(argThat(m -> m.marketId().equals("OLD-USD")), any(), any());
        // Today's forming candle is never stored.
        assertThat(count("select count(*) from daily_candle where day >= ?", TODAY)).isZero();
        assertThat(db.sql("""
                select d.market_id || '/' || d.quote_asset || '/' || d.candle_kind || '/' || d.quality || '/' || d.volume_usd || '/'
                       || (d.open_time = d.day::timestamp at time zone 'UTC')
                from daily_candle d join source s on s.id = d.source_id where s.name = 'Coinbase' and d.day = ?""")
            .param(TODAY.minusDays(1)).query(String.class).single())
            .isEqualTo("BTC-USD/USD/VENUE/FULL/200.00/true"); // volume in quote units = 2 BTC x 100
        assertThat(count("select count(*) from coin_provider_ref where candles_from = ?", TODAY.minusDays(365))).isEqualTo(3);
        assertThat(db.sql("select status || '/' || items_ok || '/' || items_rejected from job_run where job_name = 'candle-ingest'")
            .query(String.class).single()).isEqualTo("SUCCEEDED/1095/0");
    }

    @Test
    void laterRunsRequestOnlyNewDaysAndSameDayRunsRequestNothing() {
        service.ingest();
        clearInvocations(coinbase, binance);
        assertThat(service.ingest().requested()).isZero();

        now = now.plus(Duration.ofDays(2));
        var report = service.ingest();

        assertThat(report.requested()).isEqualTo(3);
        assertThat(report.stored()).isEqualTo(3 * 2);
        verify(coinbase).dailyCandles(argThat(m -> m.marketId().equals("BTC-USD")), eq(TODAY), eq(TODAY.plusDays(1)));
    }

    @Test
    void aMarketListedAfterTheBackfillStartIsNotReRequestedForOlderDays() {
        doAnswer(inv -> List.of(new DailyCandle(TODAY.minusDays(3), BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ONE, true),
                new DailyCandle(TODAY.minusDays(2), BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ONE, true)))
            .when(binance).dailyCandles(argThat(m -> m != null && m.marketId().equals("ETHUSDT")), any(), any());
        service.ingest();
        clearInvocations(binance);
        now = now.plus(Duration.ofDays(1));

        service.ingest();

        verify(binance).dailyCandles(argThat(m -> m.marketId().equals("ETHUSDT")), eq(TODAY.minusDays(1)), eq(TODAY));
        verify(binance, never()).dailyCandles(argThat(m -> m.marketId().equals("ETHUSDT")), eq(TODAY.minusDays(364)), any());
    }

    @Test
    void invalidCandlesAreRejectedAndNotRepaired() {
        BigDecimal ten = BigDecimal.TEN;
        doAnswer(inv -> List.of(
                new DailyCandle(TODAY.minusDays(2), ten, new BigDecimal("9"), ten, ten, BigDecimal.ONE, true),  // high below open
                new DailyCandle(TODAY.minusDays(1), ten, ten, ten, ten, BigDecimal.ONE, true)))
            .when(binance).dailyCandles(argThat(m -> m != null && m.marketId().equals("ETHUSDT")), any(), any());

        var report = service.ingest();

        assertThat(report.rejected()).isEqualTo(1);
        assertThat(report.rejections().getFirst()).contains("ETH Binance " + TODAY.minusDays(2)).contains("high/low");
        assertThat(count("select count(*) from daily_candle where coin_id = ?", eth)).isEqualTo(1);
    }

    @Test
    void oneFailingSeriesNeverStopsTheOthersAndIsRetriedNextRun() {
        doThrow(new org.springframework.web.client.ResourceAccessException("timeout"))
            .when(coinbase).dailyCandles(argThat(m -> m != null && m.marketId().equals("BTC-USD")), any(), any());

        var report = service.ingest();

        assertThat(report.failedSeries()).isEqualTo(1);
        assertThat(report.failures().getFirst()).startsWith("BTC Coinbase BTC-USD: timeout");
        assertThat(report.stored()).isEqualTo(2 * 365);
        assertThat(db.sql("select status || '/' || items_rejected from job_run").query(String.class).single()).isEqualTo("SUCCEEDED/1");

        series(coinbase, "BTC-USD", 100);
        assertThat(service.ingest().stored()).isEqualTo(365);
    }

    @Test
    void closesMoreThan2PercentApartMarkBothSourcesDisagreement() {
        series(binance, "BTCUSDT", 103); // 3% above Coinbase every day

        var report = service.ingest();

        assertThat(report.disagreements()).isEqualTo(2 * 365);
        assertThat(count("select count(*) from daily_candle where coin_id = ? and quality = 'DISAGREEMENT'", btc)).isEqualTo(2 * 365);
        assertThat(count("select count(*) from daily_candle where coin_id = ? and quality = 'FULL'", eth)).isEqualTo(365);
    }

    @Test
    void closesWithin2PercentStayFull() {
        series(binance, "BTCUSDT", 101.5);
        assertThat(service.ingest().disagreements()).isZero();
    }

    @Test
    void apiServesThePrioritySourceUnlessAnotherIsNamedAndTheUniverseShowsTheLastDay() throws Exception {
        service.ingest();

        mvc.perform(get("/api/universe/" + btc + "/candles").param("from", TODAY.minusDays(2).toString()).with(user("admin")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(2))
            .andExpect(jsonPath("$[0].source").value("Coinbase"))
            .andExpect(jsonPath("$[1].day").value(TODAY.minusDays(1).toString()))
            .andExpect(jsonPath("$[1].quoteAsset").value("USD"));
        mvc.perform(get("/api/universe/" + btc + "/candles").param("source", "Binance").param("from", TODAY.minusDays(1).toString())
                .with(user("admin")))
            .andExpect(jsonPath("$[0].marketId").value("BTCUSDT"));
        mvc.perform(get("/api/universe/" + eth + "/candles").with(user("admin")))
            .andExpect(jsonPath("$.length()").value(365))
            .andExpect(jsonPath("$[0].source").value("Binance"));
    }

    @Test
    void tickRunsOncePerUtcDayAfter0045AndRetriesFailuresAfterAnHour() {
        now = TODAY.atTime(0, 30).toInstant(ZoneOffset.UTC);
        service.tick();
        assertThat(count("select count(*) from job_run")).isZero();

        now = TODAY.atTime(0, 50).toInstant(ZoneOffset.UTC);
        doThrow(new org.springframework.web.client.ResourceAccessException("timeout"))
            .when(coinbase).dailyCandles(argThat(m -> m != null && m.marketId().equals("BTC-USD")), any(), any());
        service.tick();
        service.tick();
        assertThat(count("select count(*) from job_run")).isEqualTo(1); // partial run: no retry within the hour

        series(coinbase, "BTC-USD", 100);
        now = now.plus(Duration.ofMinutes(61));
        service.tick();
        service.tick();
        assertThat(count("select count(*) from job_run")).isEqualTo(2); // clean run: done for the day
        assertThat(count("select count(*) from daily_candle where coin_id = ?", btc)).isEqualTo(2 * 365);
    }

    @Test
    void validationAcceptsBoundedCandlesOnly() {
        BigDecimal one = BigDecimal.ONE, two = new BigDecimal("2");
        assertThat(CandleService.validationError(new DailyCandle(TODAY, one, two, one, two, one, true))).isNull();
        assertThat(CandleService.validationError(new DailyCandle(TODAY, one, two, BigDecimal.ZERO, two, one, true))).isEqualTo("non-positive price");
        assertThat(CandleService.validationError(new DailyCandle(TODAY, one, two, one, two, one.negate(), true))).isEqualTo("negative volume");
        assertThat(CandleService.validationError(new DailyCandle(TODAY, two, two, one, new BigDecimal("0.5"), one, true)))
            .isEqualTo("high/low do not bound open/close");
        assertThat(CandleService.validationError(new DailyCandle(TODAY, null, two, one, two, one, true))).isEqualTo("missing field");
    }
}
