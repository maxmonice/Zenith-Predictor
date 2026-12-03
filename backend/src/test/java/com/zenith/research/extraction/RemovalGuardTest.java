package com.zenith.research.extraction;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The removal guard's arithmetic: exact decimal comparison, so a share exactly on the bound passes and one claim over does not. */
class RemovalGuardTest {

    @Test
    void aShareExactlyOnTheBoundIsAllowedAndOneClaimOverIsNot() {
        assertThat(ExtractionService.exceedsRemovalShare(1, 10, 0.10)).isFalse();
        assertThat(ExtractionService.exceedsRemovalShare(2, 10, 0.10)).isTrue();
        assertThat(ExtractionService.exceedsRemovalShare(3, 30, 0.10)).isFalse();
        assertThat(ExtractionService.exceedsRemovalShare(4, 30, 0.10)).isTrue();
        assertThat(ExtractionService.exceedsRemovalShare(7, 70, 0.1)).isFalse();
        assertThat(ExtractionService.exceedsRemovalShare(5, 10, 0.5)).isFalse();
        assertThat(ExtractionService.exceedsRemovalShare(6, 10, 0.5)).isTrue();
    }

    @Test
    void everyDecimalBoundOnAnExactMultipleIsAllowedForManyDenominators() {
        // Floating point multiplication (0.1 * 30 = 3.0000000000000004) must never turn "exactly on the bound" into a trip, or the reverse.
        for (double bound : new double[]{0.01, 0.05, 0.1, 0.15, 0.2, 0.25, 0.3, 0.7, 0.9}) {
            for (int before = 1; before <= 2000; before++) {
                java.math.BigDecimal exact = java.math.BigDecimal.valueOf(bound).multiply(java.math.BigDecimal.valueOf(before));
                if (exact.stripTrailingZeros().scale() > 0) continue; // not a whole number of claims
                int removed = exact.intValueExact();
                assertThat(ExtractionService.exceedsRemovalShare(removed, before, bound)).as(removed + "/" + before + " at " + bound).isFalse();
                assertThat(ExtractionService.exceedsRemovalShare(removed + 1, before, bound)).as((removed + 1) + "/" + before + " at " + bound).isTrue();
            }
        }
    }

    @Test
    void theExtremesAndAnEmptyBatchBehave() {
        assertThat(ExtractionService.exceedsRemovalShare(0, 0, 0)).isFalse();
        assertThat(ExtractionService.exceedsRemovalShare(0, 100, 0)).isFalse();
        assertThat(ExtractionService.exceedsRemovalShare(1, 100, 0)).isTrue();
        assertThat(ExtractionService.exceedsRemovalShare(100, 100, 1.0)).isFalse();
    }

    @Test
    void theGuardIsBatchWideSoADocumentLosingEverythingCanPassInALargeBatch() {
        // Documented limitation (docs/M3.3B_REEXTRACTION.md): 1 removed claim of 20 in the batch is 5%, under a 10% bound, even if that
        // one claim was all a document had. The dry run reports claimsBefore/claimsAfter and the removed claims per document for this reason.
        assertThat(ExtractionService.exceedsRemovalShare(1, 20, 0.10)).isFalse();
    }
}
