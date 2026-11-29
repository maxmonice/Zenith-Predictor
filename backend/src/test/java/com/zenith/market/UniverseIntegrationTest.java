package com.zenith.market;

import com.zenith.TestcontainersConfig;
import com.zenith.ingestion.provider.CrossCheckProvider;
import com.zenith.ingestion.provider.CrossCheckProvider.CrossCheckRow;
import com.zenith.ingestion.provider.MarketDataProvider;
import com.zenith.ingestion.provider.MarketDataProvider.*;
import com.zenith.ingestion.provider.ProviderUnavailableException;
import com.zenith.ingestion.provider.RequestBudget;
import com.zenith.market.CandleSourceResolver.Resolution;
import com.zenith.market.CandleSourceResolver.Verified;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static com.zenith.market.Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Staged ingestion against real PostgreSQL with mocked providers: discovery, resumable enrichment, evaluation. */
@SpringBootTest(properties = {"zenith.admin.username=admin", "zenith.admin.password=integration-test-password"})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Import(TestcontainersConfig.class)
class UniverseIntegrationTest {

    static final Instant DAY1 = Instant.parse("2026-11-01T01:00:00Z");
    static final Basis DERIVED = new Basis("DERIVED", "DERIVED_MAX_SUPPLY", "coinpaprika-derivation-v1: test");

    @MockitoBean MarketDataProvider provider;
    @MockitoBean CrossCheckProvider crossCheck;
    @MockitoBean CandleSourceResolver candles;
    @MockitoBean Clock clock;
    @Autowired UniverseService service;
    @Autowired JdbcClient db;
    @Autowired MockMvc mvc;
    @Autowired EnrichmentStore enrichment;
    @Autowired MarketStore store;
    @Autowired TransactionTemplate tx;

    final Map<String, CoinMetadata> metadata = new HashMap<>();
    Instant now = DAY1;

    @BeforeEach
    void reset() {
        db.sql("truncate asset_enrichment, universe_cycle, provider_request_log, provider_quota, universe_membership, exchange_volume, "
            + "market_snapshot, global_snapshot, coin_category, category, coin_contract, identity_review, coin_provider_ref, coin, "
            + "job_run restart identity cascade").update();
        when(provider.sourceName()).thenReturn("CoinPaprika");
        when(provider.providerKey()).thenReturn("coinpaprika");
        when(provider.global()).thenReturn(global());
        when(provider.metadata(any())).thenAnswer(inv -> inv.getArgument(0) == null ? null : metadata.get(inv.<MarketRow>getArgument(0).externalId()));
        when(provider.venues(any())).thenReturn(trustedVenues(5));
        when(provider.avgVolume30d(any())).thenReturn(BigDecimal.valueOf(50_000_000));
        when(crossCheck.sourceName()).thenReturn("CoinLore");
        when(crossCheck.providerKey()).thenReturn("coinlore");
        when(crossCheck.top(anyInt())).thenReturn(List.of(
            new CrossCheckRow("90", "BTC", "Bitcoin", "bitcoin", new BigDecimal("10.01"), new BigDecimal("1000"))));
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        when(clock.instant()).thenAnswer(inv -> now);
        when(candles.resolve(anyList(), anyMap(), anyMap())).thenAnswer(inv -> {
            Map<String, Resolution> out = new LinkedHashMap<>();
            for (MarketRow m : inv.<List<MarketRow>>getArgument(0)) {
                out.put(m.externalId(), m.symbol().equals("BTC")
                    ? new Resolution(List.of(new Verified("coinbase", "BTC-USD", "USD", new BigDecimal("10.01"), new BigDecimal("0.001"))),
                        new HashMap<>(), new HashMap<>())
                    : new Resolution(List.of(), new HashMap<>(), new HashMap<>()));
            }
            return out;
        });
        listing(List.of("btc-bitcoin:BTC:Bitcoin", "eth-ethereum:ETH:Ethereum", "sol-solana:SOL:Solana", "usdt-tether:USDT:Tether"));
    }

    /** "id:SYMBOL:Name" in rank order. USDT is tagged stablecoin; others layer-1 native coins. */
    private void listing(List<String> coins) {
        List<MarketRow> rows = new ArrayList<>();
        for (int i = 0; i < coins.size(); i++) {
            String[] c = coins.get(i).split(":");
            MarketRow r = Fixtures.market(c[0], c[1], c[2], i + 1, 1_000_000_000_000L / (i + 1), "10");
            rows.add(new MarketRow(r.externalId(), r.symbol(), r.name(), r.priceUsd(), r.marketCapUsd(), r.fdvUsd(), r.volume24hUsd(),
                r.rank(), r.circulatingSupply(), r.totalSupply(), r.maxSupply(), r.providerUpdatedAt(), null,
                LocalDate.of(2018, 1, 1), null, DERIVED));
            metadata.putIfAbsent(c[0], new CoinMetadata(c[1].equals("USDT") ? List.of("stablecoin") : List.of("layer-1-l1"), "coin", List.of()));
        }
        when(provider.topByMarketCap(anyInt())).thenReturn(rows);
        when(provider.markets(any())).thenReturn(rows);
    }

    private List<String> members() {
        return db.sql("select c.symbol from universe_membership m join coin c on c.id = m.coin_id where m.valid_to is null order by c.symbol")
            .query(String.class).list();
    }

    private String parts(String symbol) {
        return db.sql("select metadata_status || '/' || venues_status || '/' || volume_status from asset_enrichment where symbol = ?")
            .param(symbol).query(String.class).single();
    }

    private long count(String sql) {
        return db.sql(sql).query(Long.class).single();
    }

    private void budget(int perHour) {
        when(provider.budget()).thenReturn(Optional.of(new RequestBudget("coinpaprika", perHour, db, clock)));
        // the mocked provider does not spend the budget itself; count calls the way CoinPaprikaClient does
        Answer spend = inv -> { if (!provider.budget().get().tryAcquire()) throw new ProviderUnavailableException("budget", null); };
        doAnswer(inv -> { spend.run(inv); return metadata.get(inv.<MarketRow>getArgument(0).externalId()); }).when(provider).metadata(any());
        doAnswer(inv -> { spend.run(inv); return trustedVenues(5); }).when(provider).venues(any());
        doAnswer(inv -> { spend.run(inv); return BigDecimal.valueOf(50_000_000); }).when(provider).avgVolume30d(any());
    }

    @FunctionalInterface interface Answer { void run(org.mockito.invocation.InvocationOnMock inv) throws Throwable; }

    // ------------------------------------------------------------------ discovery

    @Test
    void discoveryUsesOnlyTheListingAndAdmitsOnlyBtcAndEth() throws Exception {
        var report = service.discover();

        verify(provider).topByMarketCap(60);
        verify(provider).global();
        verify(provider, never()).metadata(any());
        verify(provider, never()).venues(any());
        verify(provider, never()).avgVolume30d(any());
        assertThat(report.listed()).isEqualTo(4);
        assertThat(report.enrolled()).isEqualTo(4);
        assertThat(members()).containsExactly("BTC", "ETH");
        assertThat(report.decisions()).filteredOn(d -> d.symbol().equals("SOL")).singleElement()
            .extracting(UniverseService.DecisionView::reason).asString().startsWith("cannot join while evidence is unavailable");

        // Listing facts stored with provenance and derivation basis; enrichment queued in priority order.
        assertThat(count("select count(*) from market_snapshot where circulating_supply_basis = 'DERIVED' and derived_at is not null")).isEqualTo(4);
        assertThat(db.sql("select symbol from asset_enrichment order by priority").query(String.class).list())
            .containsExactly("BTC", "ETH", "SOL", "USDT");
        assertThat(parts("SOL")).isEqualTo("PENDING/PENDING/PENDING");
        assertThat(db.sql("select cross_check_status from market_snapshot ms join coin c on c.id = ms.coin_id where c.symbol = 'BTC'")
            .query(String.class).single()).isEqualTo("OK");
    }

    @Test
    void listingOnlyRulesExcludeYoungCoinsAtDiscoveryWithoutEnrichment() {
        List<MarketRow> rows = new ArrayList<>(provider.topByMarketCap(60));
        MarketRow sol = rows.get(2);
        rows.set(2, new MarketRow(sol.externalId(), sol.symbol(), sol.name(), sol.priceUsd(), sol.marketCapUsd(), null, null,
            sol.rank(), null, null, null, null, null, LocalDate.of(2026, 9, 1), null, DERIVED));
        when(provider.topByMarketCap(anyInt())).thenReturn(rows);

        var report = service.discover();
        service.enrich();

        assertThat(report.excludedAtDiscovery()).isEqualTo(1);
        assertThat(parts("SOL")).isEqualTo("NOT_NEEDED/NOT_NEEDED/NOT_NEEDED");
        verify(provider, never()).metadata(argThat(r -> r != null && r.externalId().equals("sol-solana")));
    }

    // ------------------------------------------------------------------ enrichment

    @Test
    void enrichmentRunsInPriorityOrderAndAdmitsVerifiedCoins() throws Exception {
        service.discover();
        var report = service.enrich();

        InOrder order = inOrder(provider);
        order.verify(provider).metadata(argThat(r -> r != null && r.symbol().equals("BTC")));
        order.verify(provider).metadata(argThat(r -> r != null && r.symbol().equals("ETH")));
        order.verify(provider).metadata(argThat(r -> r != null && r.symbol().equals("SOL")));
        order.verify(provider).metadata(argThat(r -> r != null && r.symbol().equals("USDT")));
        // Stablecoin: excluded after one call, its venues and volume are never fetched.
        verify(provider, never()).venues(argThat(r -> r != null && r.symbol().equals("USDT")));
        assertThat(parts("USDT")).isEqualTo("DONE/NOT_NEEDED/NOT_NEEDED");

        assertThat(members()).containsExactly("BTC", "ETH", "SOL");
        assertThat(report.progress().pending()).isZero();
        assertThat(db.sql("select status from universe_cycle").query(String.class).single()).isEqualTo("COMPLETE");
        assertThat(db.sql("select volume_method from asset_enrichment where symbol = 'SOL'").query(String.class).single())
            .isEqualTo("PROVIDER_HISTORY");
        // Candle sources resolved for verified members with fresh venues.
        assertThat(db.sql("select external_id from coin_provider_ref where provider = 'coinbase'").query(String.class).single())
            .isEqualTo("BTC-USD");

        mvc.perform(get("/api/universe").with(user("admin")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(3))
            .andExpect(jsonPath("$[0].symbol").value("BTC"))
            .andExpect(jsonPath("$[0].verified").value(true))
            .andExpect(jsonPath("$[0].circulatingSupplyBasis").value("DERIVED"))
            .andExpect(jsonPath("$[0].candleSources[0]").value("coinbase:BTC-USD (USD)"));
        mvc.perform(get("/api/universe/enrichment").with(user("admin")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.progress.complete").value(4)) // USDT: complete after 1 call (excluded category)
            .andExpect(jsonPath("$.assets.length()").value(4));
    }

    @Test
    void hourlyBudgetStopsAPassAndTheNextPassResumesWithoutRepeatingRequests() {
        budget(7); // discovery's 2 listing calls are not routed through this mock budget; enrichment gets 7
        service.discover();

        var first = service.enrich();
        assertThat(first.stoppedBecause()).isEqualTo("provider unavailable: budget");
        assertThat(parts("BTC")).isEqualTo("DONE/DONE/DONE");
        assertThat(parts("ETH")).isEqualTo("DONE/DONE/DONE");
        assertThat(parts("SOL")).isEqualTo("DONE/PENDING/PENDING");
        assertThat(count("select count(*) from asset_enrichment where attempts > 0")).isZero(); // budget stops are not failures

        now = now.plus(Duration.ofMinutes(61)); // rolling hour has passed
        service.enrich();
        assertThat(parts("SOL")).isEqualTo("DONE/DONE/DONE");
        verify(provider, times(1)).metadata(argThat(r -> r != null && r.symbol().equals("SOL"))); // not repeated
        assertThat(members()).containsExactly("BTC", "ETH", "SOL");
    }

    @Test
    void aFailedPartIsRetriedAloneAfterBackoff() {
        service.discover();
        doThrow(new org.springframework.web.client.ResourceAccessException("connection reset"))
            .doReturn(trustedVenues(5))
            .when(provider).venues(argThat(r -> r != null && r.symbol().equals("SOL")));

        var first = service.enrich();
        assertThat(first.partsFailed()).isEqualTo(1);
        assertThat(parts("SOL")).isEqualTo("DONE/FAILED/PENDING");
        assertThat(db.sql("select next_attempt_at from asset_enrichment where symbol = 'SOL'").query(OffsetDateTime.class).single().toInstant())
            .isEqualTo(now.plus(Duration.ofMinutes(15)));
        assertThat(members()).containsExactly("BTC", "ETH"); // SOL not admitted on incomplete evidence

        now = now.plus(Duration.ofMinutes(16));
        service.enrich();
        assertThat(parts("SOL")).isEqualTo("DONE/DONE/DONE");
        verify(provider, times(1)).metadata(argThat(r -> r != null && r.symbol().equals("SOL")));
        assertThat(members()).containsExactly("BTC", "ETH", "SOL");
    }

    @Test
    void providerBlockStopsThePassWithoutMarkingFailures() {
        service.discover();
        doThrow(new ProviderUnavailableException("402 quota", new RuntimeException(), Duration.ofHours(1)))
            .when(provider).venues(argThat(r -> r != null && r.symbol().equals("ETH")));

        var report = service.enrich();

        assertThat(report.stoppedBecause()).startsWith("provider unavailable: 402 quota");
        assertThat(parts("ETH")).isEqualTo("DONE/PENDING/PENDING");
        assertThat(parts("SOL")).isEqualTo("PENDING/PENDING/PENDING");
        assertThat(count("select count(*) from asset_enrichment where 'FAILED' in (metadata_status, venues_status, volume_status)")).isZero();
    }

    // ------------------------------------------------------------------ safety

    @Test
    void incompleteEnrichmentInANewCycleNeverRemovesMembers() throws Exception {
        service.discover();
        service.enrich();
        assertThat(members()).containsExactly("BTC", "ETH", "SOL");

        now = now.plus(Duration.ofDays(40)); // new monthly cycle, enrichment not started yet
        service.discover();

        assertThat(members()).containsExactly("BTC", "ETH", "SOL");
        assertThat(db.sql("select last_confirmed from universe_membership m join coin c on c.id = m.coin_id where c.symbol = 'SOL'")
            .query(LocalDate.class).single()).isEqualTo(LocalDate.of(2026, 11, 1));
        mvc.perform(get("/api/universe").with(user("admin")))
            .andExpect(jsonPath("$[2].symbol").value("SOL"))
            .andExpect(jsonPath("$[2].verified").value(false))
            .andExpect(jsonPath("$[2].reason").value(org.hamcrest.Matchers.startsWith("rank 3")));
        // Metadata is reused (younger than 90 days): the new cycle only needs venues and volume.
        assertThat(parts("SOL")).isEqualTo("DONE/PENDING/PENDING");
        assertThat(count("select count(*) from coin_category")).isPositive(); // never wiped
    }

    @Test
    void rediscoveryWithinAWeekReusesFreshEvidenceWithoutNewCalls() throws Exception {
        service.discover();
        service.enrich();
        clearInvocations(provider);

        now = now.plus(Duration.ofDays(1));
        service.discover();
        service.enrich();

        verify(provider, never()).metadata(any());
        verify(provider, never()).venues(any());
        verify(provider, never()).avgVolume30d(any());
        assertThat(parts("SOL")).isEqualTo("DONE/DONE/DONE");
        assertThat(members()).containsExactly("BTC", "ETH", "SOL");
        mvc.perform(get("/api/universe").with(user("admin")))
            .andExpect(jsonPath("$[2].symbol").value("SOL"))
            .andExpect(jsonPath("$[2].verified").value(true)); // re-confirmed on fresh (≤7 days) evidence
    }

    @Test
    void ambiguousIdentityIsDeferredAtDiscoveryAndReviewedAtEnrichmentNeverDuplicated() {
        db.sql("insert into coin (symbol, name, asset_type) values ('SOL', 'Solana', 'coin')").update(); // e.g. from an earlier provider
        db.sql("insert into source (name, type) values ('Old', 'DATA_PROVIDER') on conflict (name) do nothing").update();
        db.sql("insert into market_snapshot (coin_id, captured_at, price_usd, source_id, retrieved_at) "
            + "values (1, now(), 15, (select id from source where name = 'Old'), now())").update(); // price 50% away

        service.discover();
        assertThat(parts("SOL")).isEqualTo("PENDING/PENDING/PENDING"); // identity deferred, nothing linked
        assertThat(count("select count(*) from identity_review")).isZero();

        service.enrich();
        assertThat(count("select count(*) from coin where symbol = 'SOL'")).isEqualTo(1);
        assertThat(db.sql("select reason from identity_review where external_id = 'sol-solana'").query(String.class).single())
            .startsWith("same symbol and name, but no shared contract");
        assertThat(parts("SOL")).isEqualTo("NOT_NEEDED/NOT_NEEDED/NOT_NEEDED");
        assertThat(members()).containsExactly("BTC", "ETH");
    }

    @Test
    void earlyStopSkipsCandidatesThatCannotReachTheTop30() {
        List<String> coins = new ArrayList<>(List.of("btc-bitcoin:BTC:Bitcoin", "eth-ethereum:ETH:Ethereum"));
        for (int i = 0; i < 34; i++) coins.add("c" + i + "-coin:C" + i + ":Coin " + i);
        listing(coins);

        service.discover();
        service.enrich();

        assertThat(count("select count(*) from universe_membership where valid_to is null")).isEqualTo(30);
        // 28 non-forced members fill the slots; candidates ranked below them are never fetched.
        assertThat(parts("C33")).isEqualTo("NOT_NEEDED/NOT_NEEDED/NOT_NEEDED");
        verify(provider, never()).metadata(argThat(r -> r != null && r.symbol().equals("C33")));
        assertThat(db.sql("select last_error from asset_enrichment where symbol = 'C33'").query(String.class).single())
            .startsWith("outside top 30");
    }

    @Test
    void coinLoreAnnotationsNeverInfluenceDecisions() {
        var normal = service.discover().decisions();
        reset();
        when(crossCheck.top(anyInt())).thenReturn(List.of(
            new CrossCheckRow("90", "BTC", "Bitcoin", "bitcoin", new BigDecimal("99999"), BigDecimal.ONE),
            new CrossCheckRow("48543", "SOL", "Solana", "solana", BigDecimal.ZERO, BigDecimal.ZERO)));
        var withNonsense = service.discover().decisions();

        assertThat(withNonsense).isEqualTo(normal);
        assertThat(count("select count(*) from market_snapshot where cross_check_status = 'MISMATCH'")).isEqualTo(2);
    }

    @Test
    void dailySnapshotRecordsOnlyMembers() {
        service.discover();
        service.enrich();
        now = now.plus(Duration.ofDays(1));

        var report = service.snapshot();

        verify(provider).markets(argThat(ids -> Set.copyOf(ids).equals(Set.of("btc-bitcoin", "eth-ethereum", "sol-solana"))));
        assertThat(report.saved()).isEqualTo(3);
    }

    @Test
    void tickDiscoversThenEnrichesWithoutManualSteps() {
        service.tick();
        assertThat(count("select count(*) from universe_cycle")).isEqualTo(1);
        assertThat(members()).containsExactly("BTC", "ETH", "SOL");
    }

    // ------------------------------------------------------------------ M2.2 cleanup: cycle lifecycle

    private List<String> cycles() {
        return db.sql("select id || ':' || status || ':' || (superseded_at is not null) from universe_cycle order by id").query(String.class).list();
    }

    @Test
    void aNewCycleSupersedesTheOpenOneAndCompletionNeverRevivesIt() {
        service.discover();
        now = now.plus(Duration.ofHours(1));
        service.discover();

        assertThat(cycles()).containsExactly("1:SUPERSEDED:true", "2:ENRICHING:false");
        enrichment.completeCycle(1, now); // a late pass of the old cycle must not mark it COMPLETE
        service.enrich();
        assertThat(cycles()).containsExactly("1:SUPERSEDED:true", "2:COMPLETE:false");
        assertThat(members()).containsExactly("BTC", "ETH", "SOL");
    }

    @Test
    void theDatabaseRejectsASecondActiveCycle() {
        service.discover();
        assertThatThrownBy(() -> db.sql(
                "insert into universe_cycle (provider, started_at, candidates, status) values ('coinpaprika', now(), 1, 'ENRICHING')").update())
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void concurrentCycleStartsLeaveExactlyOneActiveCycle() throws Exception {
        int threads = 6;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<Long>> ids = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            ids.add(pool.submit(() -> { start.await(); return tx.execute(st -> enrichment.createCycle("coinpaprika", Instant.now(), 1)); }));
        }
        start.countDown();
        for (Future<Long> f : ids) f.get(30, TimeUnit.SECONDS); // none fails on the unique index
        pool.shutdown();

        assertThat(count("select count(*) from universe_cycle")).isEqualTo(threads);
        assertThat(count("select count(*) from universe_cycle where status = 'ENRICHING'")).isEqualTo(1);
        assertThat(count("select count(*) from universe_cycle where status = 'SUPERSEDED' and superseded_at is not null")).isEqualTo(threads - 1);
    }

    // ------------------------------------------------------------------ M2.2 cleanup: price-data status

    private String membership() {
        return db.sql("select string_agg(coin_id || '/' || valid_from || '/' || last_confirmed, ',' order by coin_id) from universe_membership")
            .query(String.class).single();
    }

    @Test
    void membersWithoutACandleSourceStayVerifiedWithPriceDataUnavailable() throws Exception {
        service.discover();
        service.enrich(); // the mocked resolver maps only BTC

        mvc.perform(get("/api/universe").with(user("admin")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[?(@.symbol == 'BTC')].priceDataStatus").value("AVAILABLE"))
            .andExpect(jsonPath("$[?(@.symbol == 'ETH')].priceDataStatus").value("UNAVAILABLE"))
            .andExpect(jsonPath("$[?(@.symbol == 'ETH')].verified").value(true));
        assertThat(count("select count(*) from coin_provider_ref where provider in ('coinbase', 'binance')")).isEqualTo(1);

        // A later resolution (as M2.3 will retry) makes it AVAILABLE without touching membership.
        long eth = db.sql("select id from coin where symbol = 'ETH'").query(Long.class).single();
        String before = membership();
        tx.executeWithoutResult(st -> store.applyCandleSources(eth,
            new Resolution(List.of(new Verified("coinbase", "ETH-USD", "USD", new BigDecimal("10"), BigDecimal.ZERO)), new HashMap<>(), new HashMap<>()),
            now));
        mvc.perform(get("/api/universe").with(user("admin")))
            .andExpect(jsonPath("$[?(@.symbol == 'ETH')].priceDataStatus").value("AVAILABLE"));
        assertThat(membership()).isEqualTo(before);
    }

    // ------------------------------------------------------------------ M2.2 cleanup: supply provenance

    private static MarketRow withBasis(MarketRow r, Basis basis) {
        return new MarketRow(r.externalId(), r.symbol(), r.name(), r.priceUsd(), r.marketCapUsd(), r.fdvUsd(), r.volume24hUsd(),
            r.rank(), r.circulatingSupply(), r.totalSupply(), r.maxSupply(), r.providerUpdatedAt(), null, r.listedSince(), null, basis);
    }

    @Test
    void supplyBasisIsPersistedAndSerializedAndNeverDefaultsToReported() throws Exception {
        List<MarketRow> rows = new ArrayList<>(provider.topByMarketCap(60));
        rows.set(1, withBasis(rows.get(1), Basis.REPORTED));
        rows.set(2, withBasis(rows.get(2), null));
        when(provider.topByMarketCap(anyInt())).thenReturn(rows);
        service.discover();
        service.enrich();

        assertThat(db.sql("""
                select string_agg(c.symbol || '=' || coalesce(s.circulating_supply_basis, 'null') || '/' || (s.derivation is not null)
                       || '/' || (s.derived_at is not null), ',' order by c.symbol)
                from market_snapshot s join coin c on c.id = s.coin_id where c.symbol in ('BTC', 'ETH', 'SOL')""").query(String.class).single())
            .isEqualTo("BTC=DERIVED/true/true,ETH=REPORTED/false/false,SOL=null/false/false");
        mvc.perform(get("/api/universe").with(user("admin")))
            .andExpect(jsonPath("$[?(@.symbol == 'BTC')].circulatingSupplyBasis").value("DERIVED"))
            .andExpect(jsonPath("$[?(@.symbol == 'BTC')].derivation").value("coinpaprika-derivation-v1: test"))
            .andExpect(jsonPath("$[?(@.symbol == 'BTC')].derivedAt").isNotEmpty())
            .andExpect(jsonPath("$[?(@.symbol == 'ETH')].circulatingSupplyBasis").value("REPORTED"));
    }

    // ------------------------------------------------------------------ M2.2 cleanup: CoinLore isolation

    @Test
    void coinLoreFailureNeverBreaksDiscoveryAndAnnotationsKeepSourceAndTime() throws Exception {
        var normal = service.discover().decisions();
        assertThat(db.sql("""
                select string_agg(distinct x.name || '/' || (s.cross_check_at = s.retrieved_at), ',') from market_snapshot s
                join source x on x.id = s.cross_check_source_id""").query(String.class).single()).isEqualTo("CoinLore/true");

        reset();
        when(crossCheck.top(anyInt())).thenThrow(new ProviderUnavailableException("CoinLore down", null));
        var report = service.discover();

        assertThat(report.decisions()).isEqualTo(normal);
        assertThat(report.crossCheck()).containsExactly(Map.entry("UNAVAILABLE", 4));
        assertThat(count("select count(*) from market_snapshot where cross_check_status = 'UNAVAILABLE' and cross_check_note = 'CoinLore down' "
            + "and cross_check_source_id is not null and cross_check_at is not null")).isEqualTo(4);
        mvc.perform(get("/api/universe").with(user("admin")))
            .andExpect(jsonPath("$[0].crossCheckSource").value("CoinLore"))
            .andExpect(jsonPath("$[0].crossCheckStatus").value("UNAVAILABLE"));
    }

    // ------------------------------------------------------------------ M2.4: global panel

    @Test
    void globalPanelServesReportedFiguresAndDerivesOnlyMissingEthDominance() throws Exception {
        mvc.perform(get("/api/universe/global").with(user("admin"))).andExpect(status().isNoContent());

        service.discover();
        mvc.perform(get("/api/universe/global").with(user("admin")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.btcDominance").value(55.5))
            .andExpect(jsonPath("$.ethDominance").value(12.1))
            .andExpect(jsonPath("$.ethDominanceBasis").value("REPORTED"))
            .andExpect(jsonPath("$.source").value("CoinPaprika"));

        now = now.plus(Duration.ofHours(1));
        var g = global();
        when(provider.global()).thenReturn(new GlobalRow(g.totalMcapUsd(), g.totalVolumeUsd(), g.btcDominance(), null, null, g.providerUpdatedAt()));
        service.discover();
        // ETH market cap 5e11 of 3e12 total in the same capture.
        mvc.perform(get("/api/universe/global").with(user("admin")))
            .andExpect(jsonPath("$.ethDominance").value(16.6667))
            .andExpect(jsonPath("$.ethDominanceBasis").value("DERIVED"))
            .andExpect(jsonPath("$.stablecoinMcapUsd").isEmpty());
    }
}
