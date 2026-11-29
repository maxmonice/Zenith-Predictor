package com.zenith.ingestion.provider;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;

/**
 * Aggregated crypto market data from one vendor. Exactly one implementation is active, chosen by
 * {@code zenith.providers.market}: CoinPaprika (default, keyless); CoinMarketCap and CoinGecko are optional.
 * Values are raw as reported, except supply/FDV the vendor omits, which are derived and labelled via {@link Basis}.
 */
public interface MarketDataProvider {

    /** Must equal a {@code source.name} row. */
    String sourceName();

    /** Key used in {@code coin_provider_ref.provider}. */
    String providerKey();

    List<MarketRow> topByMarketCap(int limit);

    List<MarketRow> markets(Collection<String> externalIds);

    /*
     * Enrichment: one call each, called separately so progress is resumable under tight quotas. Each throws
     * ProviderUnavailableException (quota/block) or a RestClientException; nothing is guessed.
     */

    /** Tags/categories, asset type, contract addresses. */
    CoinMetadata metadata(MarketRow row);

    /** Spot trading venues with the vendor's trust verdict. */
    List<Venue> venues(MarketRow row);

    /** Mean daily volume of the last 30 completed UTC days; null if the vendor has fewer than 30. */
    BigDecimal avgVolume30d(MarketRow row);

    GlobalRow global();

    /** Persistent request budget for quota-limited providers; workers check it before scheduling calls. */
    default java.util.Optional<RequestBudget> budget() {
        return java.util.Optional.empty();
    }

    /** How circulating supply and FDV were obtained. */
    record Basis(String circulating, String fdv, String derivation) {
        public static final Basis REPORTED = new Basis("REPORTED", "REPORTED", null);
    }

    /**
     * Tags, listedSince and avgVolume30dUsd are filled when the vendor's listing already carries them; otherwise
     * null and supplied by {@link #details}.
     */
    record MarketRow(String externalId, String symbol, String name, BigDecimal priceUsd, BigDecimal marketCapUsd,
                     BigDecimal fdvUsd, BigDecimal volume24hUsd, Integer rank, BigDecimal circulatingSupply,
                     BigDecimal totalSupply, BigDecimal maxSupply, Instant providerUpdatedAt,
                     List<String> tags, LocalDate listedSince, BigDecimal avgVolume30dUsd, Basis basis) {

        private static final BigDecimal SUPPLY_TOLERANCE = new BigDecimal("1.01");

        /** Null when the row is usable; otherwise why it is rejected. */
        public String validationError() {
            if (priceUsd == null || priceUsd.signum() <= 0) return "price missing or not positive";
            if (negative(marketCapUsd) || negative(fdvUsd) || negative(volume24hUsd)
                || negative(circulatingSupply) || negative(totalSupply) || negative(maxSupply)) return "negative value";
            if (rank != null && rank <= 0) return "invalid rank";
            // A derived circulating supply (market cap / price) is our calculation, not the vendor's claim: when it exceeds
            // the vendor's total supply that total is stale, which is not a reason to reject the row.
            boolean derivedCirculating = basis != null && "DERIVED".equals(basis.circulating());
            if ((!derivedCirculating && exceeds(circulatingSupply, totalSupply)) || exceeds(totalSupply, maxSupply)) {
                return "supply ordering violated (circulating <= total <= max)";
            }
            return null;
        }

        private static boolean negative(BigDecimal v) { return v != null && v.signum() < 0; }

        // 1% tolerance: vendors round supplies independently, so tiny overshoots are not data errors.
        private static boolean exceeds(BigDecimal a, BigDecimal b) {
            return a != null && b != null && b.signum() > 0 && a.compareTo(b.multiply(SUPPLY_TOLERANCE)) > 0;
        }
    }

    record CoinMetadata(List<String> categories, String assetType, List<Contract> contracts) {}

    /**
     * Rule input assembled from stored evidence. categories/venues/avgVolume30dUsd are null when not available for the
     * current cycle (named in {@code unavailable}); missing evidence is never treated as verified.
     * listedSince: first date the vendor has data. contracts: token addresses per network (empty for native coins).
     */
    record CoinDetails(List<String> categories, LocalDate listedSince, BigDecimal avgVolume30dUsd, List<Venue> venues,
                       String assetType, List<Contract> contracts, List<String> unavailable) {}

    record Contract(String platform, String address) {}

    /**
     * {@code trusted} is the vendor's own quality verdict. exchangeId is the vendor's exchange id (e.g. 'binance');
     * pair is BASE/QUOTE.
     */
    record Venue(String exchangeId, String exchange, String pair, BigDecimal volumeUsd, String trustScore,
                 boolean trusted, Boolean outlier, BigDecimal volumeShare) {}

    record GlobalRow(BigDecimal totalMcapUsd, BigDecimal totalVolumeUsd, BigDecimal btcDominance,
                     BigDecimal ethDominance, BigDecimal stablecoinMcapUsd, Instant providerUpdatedAt) {

        public String validationError() {
            if (totalMcapUsd == null || totalMcapUsd.signum() <= 0) return "total market cap missing";
            if (outOfPercent(btcDominance) || outOfPercent(ethDominance)) return "dominance outside 0-100";
            return null;
        }

        private static boolean outOfPercent(BigDecimal v) {
            return v != null && (v.signum() < 0 || v.compareTo(BigDecimal.valueOf(100)) > 0);
        }
    }
}
