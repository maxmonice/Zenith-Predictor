package com.zenith.research;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Synthetic stories (no publisher text in the repository). */
class TextFingerprintTest {

    static final String BODY = "The exchange said on Tuesday that it had halted withdrawals for several hours after detecting unusual "
        + "activity in one of its hot wallets. Customer balances were not affected, according to a statement, and trading resumed "
        + "later in the day. Analysts said the incident was the third such pause this year and that regulators were likely to ask "
        + "for a detailed report on the cause, the response time and the controls that failed.";

    @Test
    void syndicatedCopiesAreNearDuplicates() {
        long original = TextFingerprint.simhash("Exchange halts withdrawals after hot wallet alert", BODY);
        long copy = TextFingerprint.simhash("Exchange halts withdrawals after hot wallet alert", BODY);
        long lightlyEdited = TextFingerprint.simhash("Exchange Halts Withdrawals After Hot-Wallet Alert", BODY.replace("Tuesday", "Tuesday,"));
        assertThat(TextFingerprint.distance(original, copy)).isZero();
        assertThat(TextFingerprint.distance(original, lightlyEdited)).isLessThanOrEqualTo(TextFingerprint.NEAR_DUPLICATE_BITS);
    }

    @Test
    void differentStoriesAreFarApart() {
        long a = TextFingerprint.simhash("Exchange halts withdrawals after hot wallet alert", BODY);
        long b = TextFingerprint.simhash("Central bank publishes stablecoin consultation",
            "The consultation asks banks and payment firms how reserve assets should be held, how often they should be audited and "
            + "what disclosures holders should receive. Responses are due in the spring, and final rules are expected next year.");
        assertThat(TextFingerprint.distance(a, b)).isGreaterThan(10);
    }

    @Test
    void sameStoryDifferentWordsClearsTheTitleThresholdAndUnrelatedTitlesDoNot() {
        var a = TextFingerprint.titleTokens("Exchange halts withdrawals after hot wallet alert");
        var b = TextFingerprint.titleTokens("Exchange halts withdrawals as hot wallet alert triggers pause");
        var c = TextFingerprint.titleTokens("Exchange lists new perpetual futures for altcoins");
        assertThat(TextFingerprint.jaccard(a, b)).isGreaterThanOrEqualTo(TextFingerprint.SAME_STORY_JACCARD);
        assertThat(TextFingerprint.jaccard(a, c)).isLessThan(TextFingerprint.SAME_STORY_JACCARD);
        assertThat(TextFingerprint.titleTokens("The ETF is up 5% on the day")).containsExactly("etf", "5", "day");
        assertThat(TextFingerprint.jaccard(a, java.util.Set.of())).isZero();
    }
}
