package com.zenith.market;

import com.zenith.ingestion.provider.MarketDataProvider.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** Builders for provider data used by rules and integration tests. */
public final class Fixtures {

    private Fixtures() {}

    public static MarketRow market(String id, String symbol, String name, int rank, long marketCap, String price) {
        return new MarketRow(id, symbol, name, new BigDecimal(price), BigDecimal.valueOf(marketCap), BigDecimal.valueOf(marketCap),
            new BigDecimal("50000000"), rank, new BigDecimal("1000"), new BigDecimal("1000"), new BigDecimal("2000"),
            Instant.parse("2026-11-28T00:00:00Z"), null, LocalDate.of(2020, 1, 1), null, Basis.REPORTED);
    }

    public static MarketRow market(String id, String symbol, int rank, long marketCap) {
        return market(id, symbol, id, rank, marketCap, "10");
    }

    public static MarketRow market(String id, int rank, long marketCap) {
        return market(id, id.toUpperCase(), rank, marketCap);
    }

    public static List<Venue> trustedVenues(int n) {
        List<Venue> v = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            v.add(new Venue("exchange-" + i, "Exchange " + i, "X/USDT", new BigDecimal("1000000"), "high", true, false, null));
        }
        return v;
    }

    public static CoinDetails details(List<String> categories, LocalDate listedSince, long avgVolume, int trustedVenues) {
        return new CoinDetails(categories, listedSince, BigDecimal.valueOf(avgVolume), trustedVenues(trustedVenues),
            "coin", List.of(), List.of());
    }

    /** Details as returned when the provider could not serve venues (quota/outage). */
    public static CoinDetails venuesUnavailable(List<String> categories, LocalDate listedSince, long avgVolume) {
        return new CoinDetails(categories, listedSince, BigDecimal.valueOf(avgVolume), null, "coin", List.of(),
            List.of("venues: 402 quota or plan limit"));
    }

    public static UniverseRules.Candidate eligible(String id, int rank, long marketCap, LocalDate today) {
        return new UniverseRules.Candidate(market(id, rank, marketCap),
            details(List.of("layer-1"), today.minusYears(3), 50_000_000, 5));
    }

    public static GlobalRow global() {
        return new GlobalRow(new BigDecimal("3000000000000"), new BigDecimal("100000000000"), new BigDecimal("55.5"),
            new BigDecimal("12.1"), new BigDecimal("250000000000"), Instant.parse("2026-11-28T00:00:00Z"));
    }
}
