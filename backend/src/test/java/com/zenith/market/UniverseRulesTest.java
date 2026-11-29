package com.zenith.market;

import com.zenith.ingestion.provider.MarketDataProvider.CoinDetails;
import com.zenith.ingestion.provider.MarketDataProvider.MarketRow;
import com.zenith.ingestion.provider.MarketDataProvider.Venue;
import com.zenith.market.UniverseRules.Candidate;
import com.zenith.market.UniverseRules.Decision;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.zenith.market.Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

class UniverseRulesTest {

    static final LocalDate TODAY = LocalDate.of(2026, 11, 28);
    static final LocalDate OLD = TODAY.minusYears(3);

    private static Decision only(Candidate c) {
        return UniverseRules.decide(List.of(c), TODAY, Map.of()).getFirst();
    }

    private static Candidate coin(CoinDetails d) {
        return new Candidate(market("x", 10, 1_000_000_000L), d);
    }

    @Test
    void eligibleCoinIsIncludedWithEvidence() {
        Decision d = only(eligible("solana", 5, 80_000_000_000L, TODAY));
        assertThat(d.included()).isTrue();
        assertThat(d.reason()).contains("rank 5").contains("$50.0M").contains("5 trusted venues").contains("days listed");
    }

    @Test
    void stablecoinsWrappedAndStakingDerivativesAreExcludedForBothVendorsNamingStyles() {
        // CoinMarketCap tags (slugs) and CoinGecko category names
        for (String category : List.of("stablecoin", "usd-stablecoin", "wrapped-tokens", "liquid-staking-derivatives",
                                       "liquid-restaking-tokens", "tokenized-gold", "Stablecoins", "Bridged-Tokens",
                                       "Liquid Staking Tokens")) {
            Decision d = only(coin(details(List.of(category), OLD, 900_000_000, 10)));
            assertThat(d.included()).as(category).isFalse();
            assertThat(d.reason()).isEqualTo("excluded category: " + category);
        }
    }

    @Test
    void lowVolumeIsExcluded() {
        assertThat(only(coin(details(List.of(), OLD, 19_999_999, 10))).reason()).isEqualTo("30d avg volume $19.9M < $20M");
    }

    @Test
    void tooLittleVolumeHistoryIsExcluded() {
        CoinDetails d = new CoinDetails(List.of(), OLD, null, trustedVenues(5), "coin", List.of(), List.of());
        assertThat(only(coin(d)).reason()).isEqualTo("fewer than 30 days of volume data");
    }

    @Test
    void shortHistoryIsExcluded() {
        assertThat(only(coin(details(List.of(), TODAY.minusDays(200), 900_000_000, 10))).reason()).isEqualTo("history 201 days < 365");
        assertThat(only(coin(details(List.of(), null, 900_000_000, 10))).reason()).isEqualTo("history 0 days < 365");
    }

    @Test
    void historyCountsDaysCoveredThroughToday() {
        assertThat(UniverseRules.historyDays(TODAY.minusDays(364), TODAY)).isEqualTo(365);
    }

    @Test
    void venuesNeedTrustAndAtLeastOnePercentShare() {
        List<Venue> venues = new ArrayList<>();
        venues.add(new Venue("big", "big", "X/USDT", new BigDecimal("900"), null, true, false, null));
        venues.add(new Venue("mid", "mid", "X/USDT", new BigDecimal("80"), null, true, false, null));
        venues.add(new Venue("mid", "mid", "X/USDC", new BigDecimal("10"), null, true, false, null));  // same exchange summed
        venues.add(new Venue("tiny", "tiny", "X/USDT", new BigDecimal("5"), null, true, false, null));   // 0.5% share: not counted
        venues.add(new Venue("outlier", "outlier", "X/USD", new BigDecimal("5000"), null, false, true, null)); // untrusted: ignored
        assertThat(UniverseRules.trustedVenues(venues)).isEqualTo(2);
        Decision d = only(coin(new CoinDetails(List.of(), OLD, new BigDecimal("900000000"), venues, "coin", List.of(), List.of())));
        assertThat(d.reason()).isEqualTo("trusted venues 2 < 3");
    }

    @Test
    void rankBeyondCandidateLimitIsExcluded() {
        assertThat(only(eligible("x", 61, 1_000_000L, TODAY)).reason()).isEqualTo("rank 61 > 60");
    }

    @Test
    void invalidMarketDataIsExcludedEvenForBitcoin() {
        MarketRow bad = new MarketRow("1", "BTC", "Bitcoin", BigDecimal.ZERO, null, null, null, 1, null, null, null, null, null, null, null, null);
        Decision d = only(new Candidate(bad, null));
        assertThat(d.included()).isFalse();
        assertThat(d.reason()).isEqualTo("invalid market data: price missing or not positive");
    }

    @Test
    void supplyOrderingIsValidatedWithTolerance() {
        MarketRow ok = new MarketRow("x", "x", "x", BigDecimal.ONE, null, null, null, 1,
            new BigDecimal("1005"), new BigDecimal("1000"), null, null, null, null, null, null);
        MarketRow bad = new MarketRow("x", "x", "x", BigDecimal.ONE, null, null, null, 1,
            new BigDecimal("1020"), new BigDecimal("1000"), null, null, null, null, null, null);
        assertThat(ok.validationError()).isNull();
        assertThat(bad.validationError()).contains("supply ordering");
    }

    @Test
    void derivedCirculatingSupplyAboveAStaleReportedTotalIsNotInvalid() {
        // Live 2026-11-29: ETH/DOGE market_cap / price exceeded CoinPaprika's total_supply; ETH was wrongly rejected.
        var derived = new com.zenith.ingestion.provider.MarketDataProvider.Basis("DERIVED", "DERIVED_TOTAL_SUPPLY", "test");
        MarketRow eth = new MarketRow("eth-ethereum", "ETH", "Ethereum", new BigDecimal("1650"), null, null, null, 2,
            new BigDecimal("121000000"), new BigDecimal("120000000"), BigDecimal.ZERO, null, null, null, null, derived);
        assertThat(eth.validationError()).isNull();
        MarketRow overMax = new MarketRow("x", "X", "X", BigDecimal.ONE, null, null, null, 2,
            null, new BigDecimal("30000000"), new BigDecimal("21000000"), null, null, null, null, derived);
        assertThat(overMax.validationError()).contains("supply ordering"); // reported total > reported max still invalid
    }

    @Test
    void btcAndEthAreAlwaysIncludedBySymbolWhenRanked() {
        Candidate btc = new Candidate(market("1", "BTC", 1, 2_000_000_000_000L), details(List.of(), null, 0, 0));
        assertThat(only(btc).reason()).isEqualTo("always included");
        // A look-alike "BTC" token outside the ranked candidates does not get a free pass.
        Candidate fake = new Candidate(market("999", "BTC", 61, 1_000L), details(List.of(), OLD, 900_000_000, 9));
        assertThat(only(fake).included()).isFalse();
    }

    @Test
    void topThirtyByMarketCapWithForcedCoinsCounted() {
        List<Candidate> all = new ArrayList<>();
        all.add(new Candidate(market("1", "BTC", 1, 2_000_000_000_000L), details(List.of(), OLD, 1, 9)));
        all.add(new Candidate(market("1027", "ETH", 2, 500_000_000_000L), details(List.of(), OLD, 1, 9)));
        for (int i = 0; i < 35; i++) all.add(eligible("coin" + i, i + 3, 1_000_000_000L * (40 - i), TODAY));

        List<Decision> decisions = UniverseRules.decide(all, TODAY, Map.of());

        assertThat(decisions).hasSize(37);
        assertThat(decisions.stream().filter(Decision::included)).hasSize(30);
        assertThat(decisions.get(2 + 27).included()).isTrue();
        assertThat(decisions.get(2 + 28).reason()).isEqualTo("eligible but outside top 30");
    }

    @Test
    void memberConfirmedRecentlyIsPreservedWhenVenuesAreUnavailable() {
        Candidate c = new Candidate(market("sol-solana", "SOL", 5, 80_000_000_000L), venuesUnavailable(List.of("layer-1"), OLD, 900_000_000));
        Decision d = UniverseRules.decide(List.of(c), TODAY, Map.of("sol-solana", TODAY.minusDays(35))).getFirst();
        assertThat(d.included()).isTrue();
        assertThat(d.confirmed()).isFalse(); // stale evidence never refreshes the confirmation date
        assertThat(d.reason()).startsWith("unverified; membership preserved; last fully confirmed 2026-10-24 (venues:");
    }

    @Test
    void memberUnconfirmedForMoreThan35DaysIsKeptButLabelledStale() {
        Candidate c = new Candidate(market("sol-solana", "SOL", 5, 80_000_000_000L), venuesUnavailable(List.of(), OLD, 900_000_000));
        Decision d = UniverseRules.decide(List.of(c), TODAY, Map.of("sol-solana", TODAY.minusDays(36))).getFirst();
        assertThat(d.included()).isTrue();   // incomplete enrichment never removes a member
        assertThat(d.confirmed()).isFalse(); // and never counts as verified
        assertThat(d.reason()).startsWith("UNVERIFIED (stale 36 days); membership preserved; last fully confirmed 2026-10-23");
    }

    @Test
    void nonMemberCannotJoinOnIncompleteEvidence() {
        Candidate c = new Candidate(market("new-coin", "NEW", 5, 80_000_000_000L), venuesUnavailable(List.of(), OLD, 900_000_000));
        Decision d = UniverseRules.decide(List.of(c), TODAY, Map.of()).getFirst();
        assertThat(d.included()).isFalse();
        assertThat(d.reason()).startsWith("cannot join while evidence is unavailable");
    }

    @Test
    void freshFailingEvidenceStillRemovesAMemberDespiteOtherGaps() {
        // Volume is fresh and too low: that is a real answer, so the member leaves even though venues are unavailable.
        Candidate c = new Candidate(market("x-x", "X", 5, 1_000_000_000L), venuesUnavailable(List.of(), OLD, 1_000));
        Decision d = UniverseRules.decide(List.of(c), TODAY, Map.of("x-x", TODAY)).getFirst();
        assertThat(d.included()).isFalse();
        assertThat(d.reason()).startsWith("30d avg volume");
    }

    @Test
    void profileMappingWorksForCmcTagsAndCoinGeckoCategories() {
        assertThat(Profile.ofCoin("BTC", List.of("memes"))).isEqualTo(Profile.MAJOR);
        assertThat(Profile.ofCoin("DOGE", List.of("layer-1", "memes"))).isEqualTo(Profile.MEME);
        assertThat(Profile.ofCoin("SOL", List.of("layer-1", "solana-ecosystem"))).isEqualTo(Profile.PLATFORM);
        assertThat(Profile.ofCoin("SOL", List.of("Smart Contract Platform"))).isEqualTo(Profile.PLATFORM);
        assertThat(Profile.ofCoin("UNI", List.of("decentralized-exchange-dex-token", "defi"))).isEqualTo(Profile.DEFI);
        assertThat(Profile.ofCoin("LINK", List.of("oracles"))).isEqualTo(Profile.INFRA);
        assertThat(Profile.ofCoin("X", List.of("gaming"))).isEqualTo(Profile.OTHER);
        assertThat(Profile.ofCoin("ADA", List.of("layer-1-l1", "proof-of-stake"))).isEqualTo(Profile.PLATFORM); // CoinPaprika tag
    }
}
