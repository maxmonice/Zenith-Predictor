package com.zenith.market;

import com.zenith.ingestion.provider.MarketDataProvider.CoinDetails;
import com.zenith.ingestion.provider.MarketDataProvider.MarketRow;
import com.zenith.ingestion.provider.MarketDataProvider.Venue;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Rule-based asset universe, decision D4 (docs/ARCHITECTURE.md §7). Provider-neutral and pure: no I/O.
 * Evidence that is missing (not yet enriched, provider unavailable) is never guessed: nobody joins on incomplete evidence,
 * and a current member is never removed because of it. Such a member is kept but unverified (decision.confirmed = false);
 * beyond {@link #MAX_UNCONFIRMED_DAYS} it is labelled stale. Removal needs fresh evidence (failed rule, rank, top-N).
 */
public final class UniverseRules {

    public static final String VERSION = "v3";
    public static final int CANDIDATE_RANK_MAX = 60;
    public static final int UNIVERSE_SIZE = 30;
    public static final int MIN_TRUSTED_VENUES = 3;
    /** Each counted venue must carry at least this share of the coin's trusted volume. */
    public static final BigDecimal MIN_VENUE_SHARE = new BigDecimal("0.01");
    public static final int MIN_HISTORY_DAYS = 365;
    public static final int MAX_UNCONFIRMED_DAYS = 35;
    public static final BigDecimal MIN_AVG_VOLUME_USD = new BigDecimal("20000000");
    /** By symbol, and only within the ranked candidates, so look-alike tokens cannot qualify. */
    public static final Set<String> ALWAYS_INCLUDED = Set.of("BTC", "ETH");
    /** Fragments of category/tag names (normalised: lower case, '-' as space) that disqualify a coin. */
    public static final List<String> EXCLUDED_CATEGORY_MARKERS =
        List.of("stablecoin", "wrapped", "bridged", "liquid staking", "liquid restaking", "tokenized");

    private UniverseRules() {}

    /** details is null when the market row was invalid and nothing else was fetched. */
    public record Candidate(MarketRow market, CoinDetails details) {
        List<String> gaps() {
            return details == null || details.unavailable() == null ? List.of() : details.unavailable();
        }
    }

    /** confirmed: every rule was evaluated on fresh data (resets the member's last_confirmed date). */
    public record Decision(Candidate candidate, boolean included, String reason, boolean confirmed) {}

    public static String normalise(String categoryOrTag) {
        return categoryOrTag.toLowerCase(Locale.ROOT).replace('-', ' ');
    }

    public static boolean alwaysIncluded(MarketRow m) {
        return m.symbol() != null && ALWAYS_INCLUDED.contains(m.symbol().toUpperCase(Locale.ROOT));
    }

    /**
     * One decision per candidate, in input order.
     * @param lastConfirmed current members (primary-provider external id → last full confirmation date)
     */
    public static List<Decision> decide(List<Candidate> candidates, LocalDate today, Map<String, LocalDate> lastConfirmed) {
        Map<Candidate, String> excluded = new HashMap<>();
        Map<Candidate, String> preserved = new HashMap<>();
        List<Candidate> forced = new ArrayList<>();
        List<Candidate> selectable = new ArrayList<>();
        for (Candidate c : candidates) {
            String invalid = c.market().validationError();
            if (invalid != null) { excluded.put(c, "invalid market data: " + invalid); continue; }
            if (alwaysIncluded(c.market()) && c.market().rank() != null && c.market().rank() <= CANDIDATE_RANK_MAX) {
                forced.add(c);
                continue;
            }
            String why = ineligibility(c, today);
            if (why != null) { excluded.put(c, why); continue; }
            if (c.gaps().isEmpty()) { selectable.add(c); continue; }

            String gaps = String.join("; ", c.gaps());
            LocalDate confirmed = lastConfirmed.get(c.market().externalId());
            if (confirmed == null) {
                excluded.put(c, "cannot join while evidence is unavailable (" + gaps + ")");
            } else {
                long age = ChronoUnit.DAYS.between(confirmed, today);
                preserved.put(c, (age > MAX_UNCONFIRMED_DAYS ? "UNVERIFIED (stale " + age + " days); " : "unverified; ")
                    + "membership preserved; last fully confirmed " + confirmed + " (" + gaps + ")");
                selectable.add(c);
            }
        }
        selectable.sort(Comparator.comparing((Candidate c) -> c.market().marketCapUsd(),
            Comparator.nullsLast(Comparator.reverseOrder())));
        Set<Candidate> selected = new HashSet<>(forced);
        selectable.stream().limit(Math.max(0, UNIVERSE_SIZE - forced.size())).forEach(selected::add);

        List<Decision> out = new ArrayList<>();
        for (Candidate c : candidates) {
            if (excluded.containsKey(c)) out.add(new Decision(c, false, excluded.get(c), false));
            else if (!selected.contains(c)) out.add(new Decision(c, false, "eligible but outside top " + UNIVERSE_SIZE, false));
            else if (forced.contains(c)) out.add(new Decision(c, true, "always included", true));
            else if (preserved.containsKey(c)) out.add(new Decision(c, true, preserved.get(c), false));
            else out.add(new Decision(c, true, summary(c, today), true));
        }
        return out;
    }

    /** Null when every rule that has evidence passes; rules without evidence are skipped (reported as gaps). */
    static String ineligibility(Candidate c, LocalDate today) {
        MarketRow m = c.market();
        CoinDetails d = c.details();
        if (m.rank() == null || m.rank() > CANDIDATE_RANK_MAX) return "rank " + m.rank() + " > " + CANDIDATE_RANK_MAX;
        if (d.categories() != null) {
            for (String category : d.categories()) {
                String n = normalise(category);
                if (EXCLUDED_CATEGORY_MARKERS.stream().anyMatch(n::contains)) return "excluded category: " + category;
            }
        }
        long days = historyDays(d.listedSince(), today);
        if (days < MIN_HISTORY_DAYS) return "history " + days + " days < " + MIN_HISTORY_DAYS;
        if (d.avgVolume30dUsd() != null && d.avgVolume30dUsd().compareTo(MIN_AVG_VOLUME_USD) < 0) {
            return "30d avg volume $" + millions(d.avgVolume30dUsd()) + "M < $20M";
        }
        if (d.avgVolume30dUsd() == null && !hasGap(c, "volume history")) return "fewer than 30 days of volume data";
        if (d.venues() != null) {
            long venues = trustedVenues(d.venues());
            if (venues < MIN_TRUSTED_VENUES) return "trusted venues " + venues + " < " + MIN_TRUSTED_VENUES;
        }
        return null;
    }

    private static boolean hasGap(Candidate c, String prefix) {
        return c.gaps().stream().anyMatch(g -> g.startsWith(prefix));
    }

    /** Days covered from the first date the vendor has data for, through today, inclusive. */
    static long historyDays(LocalDate listedSince, LocalDate today) {
        return listedSince == null ? 0 : ChronoUnit.DAYS.between(listedSince, today) + 1;
    }

    /** Distinct exchanges the vendor trusts, each holding at least {@link #MIN_VENUE_SHARE} of trusted volume. */
    static long trustedVenues(List<Venue> venues) {
        Map<String, BigDecimal> byExchange = venues.stream()
            .filter(v -> v.trusted() && v.volumeUsd() != null && v.volumeUsd().signum() > 0)
            .collect(Collectors.toMap(v -> v.exchangeId() != null ? v.exchangeId() : v.exchange(), Venue::volumeUsd, BigDecimal::add));
        BigDecimal total = byExchange.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        if (total.signum() == 0) return 0;
        BigDecimal floor = total.multiply(MIN_VENUE_SHARE);
        return byExchange.values().stream().filter(v -> v.compareTo(floor) >= 0).count();
    }

    private static String summary(Candidate c, LocalDate today) {
        return "rank " + c.market().rank() + ", 30d avg volume $" + millions(c.details().avgVolume30dUsd())
            + "M, " + trustedVenues(c.details().venues()) + " trusted venues, "
            + historyDays(c.details().listedSince(), today) + " days listed";
    }

    // DOWN: never shows a failing value as "$20.0M".
    private static String millions(BigDecimal v) {
        return v.divide(BigDecimal.valueOf(1_000_000), 1, RoundingMode.DOWN).toPlainString();
    }
}
