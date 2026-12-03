package com.zenith.research.extraction;

import com.zenith.research.extraction.BenchmarkGold.Case;
import com.zenith.research.extraction.BenchmarkGold.ExpSentiment;
import com.zenith.research.extraction.BenchmarkScorer.Counts;
import com.zenith.research.extraction.BenchmarkScorer.PredSentiment;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Gold-v2 scoring semantics of {@link BenchmarkScorer#sentiment}, on hand-built cases. Pure: no database, no model.
 * How a gold disposition reaches the scorer (BenchmarkGold.included): KEEP is an item with optional=false, MAKE OPTIONAL
 * an item with optional=true, and REMOVE and REJECTED are both left out of the case entirely, so an emitted row for such
 * a coin is an "unexpected row". REMOVE and REJECTED therefore score identically (the difference is provenance only).
 */
class ScorerDispositionTest {

    static final ExpSentiment KEEP = new ExpSentiment("BTC", false, Set.of("NEGATIVE"), Set.of("NONE_REPORTED"), Set.of("NEGATIVE"));
    static final ExpSentiment OPTIONAL = new ExpSentiment("ETH", true, Set.of("NEUTRAL"), Set.of("NONE_REPORTED"), Set.of("UNCLEAR"));
    /** XRP stands for a REMOVE row and SOL for a REJECTED row: neither is in the case. */
    static final Case CASE = new Case("d", null, List.of(), true, List.of(), List.of(KEEP, OPTIONAL), List.of(), "CRYPTO");

    static PredSentiment p(String coin, String tone, String market, String impl) {
        return new PredSentiment(coin, tone, market, impl, true);
    }

    static final PredSentiment BTC_RIGHT = p("BTC", "NEGATIVE", "NONE_REPORTED", "NEGATIVE");

    static Counts score(PredSentiment... preds) {
        return BenchmarkScorer.sentiment("s", CASE, List.of(preds));
    }

    @Test
    void keepEmittedCorrectly() {
        Counts c = score(BTC_RIGHT);
        assertThat(c.get("s.expected", 0)).isEqualTo(1);
        assertThat(c.get("s.emitted", 0)).isEqualTo(1);
        assertThat(c.get("s.fully_correct", 0)).isEqualTo(1);
        assertThat(c.get("s.unexpected_rows", 0)).isZero();
    }

    @Test
    void keepRequiredButMissing() {
        Counts c = score();
        assertThat(c.get("s.expected", 0)).isEqualTo(1);
        assertThat(c.get("s.emitted", 0)).isZero();
        assertThat(c.get("s.fully_correct", 0)).isZero();
        assertThat(c.get("s.rows_emitted", 0)).isZero();
    }

    @Test
    void keepEmittedWithWrongLabel() {
        Counts c = score(p("BTC", "POSITIVE", "NONE_REPORTED", "NEGATIVE"));
        assertThat(c.get("s.emitted", 0)).isEqualTo(1);
        assertThat(c.get("s.tone_ok", 0)).isZero();
        assertThat(c.get("s.market_ok", 0)).isEqualTo(1);
        assertThat(c.get("s.fully_correct", 0)).isZero();
    }

    @Test
    void optionalEmittedIsNeitherRequiredNorPenalised() {
        Counts c = score(BTC_RIGHT, p("ETH", "POSITIVE", "BULLISH", "POSITIVE"));
        assertThat(c.get("s.expected", 0)).isEqualTo(1); // only the KEEP row is required
        assertThat(c.get("s.emitted", 0)).isEqualTo(1);  // an optional row is not counted as emitted
        assertThat(c.get("s.unexpected_rows", 0)).isZero();
        assertThat(c.get("s.compared", 0)).isEqualTo(2); // but its labels are compared (documented in the scorer)
        assertThat(c.get("s.fully_correct", 0)).isEqualTo(1); // a wrong optional row never lowers it
    }

    @Test
    void optionalNotEmittedCostsNothing() {
        Counts c = score(BTC_RIGHT);
        assertThat(c.get("s.compared", 0)).isEqualTo(1);
        assertThat(c.get("s.unexpected_rows", 0)).isZero();
    }

    @Test
    void removedAndRejectedRowsAreUnexpectedWhenEmitted() {
        Counts removed = score(BTC_RIGHT, p("XRP", "NEUTRAL", "NONE_REPORTED", "UNCLEAR"));
        Counts rejected = score(BTC_RIGHT, p("SOL", "NEUTRAL", "NONE_REPORTED", "UNCLEAR"));
        assertThat(removed.get("s.unexpected_rows", 0)).isEqualTo(1);
        assertThat(removed.get("s.extra", 0)).isEqualTo(1);
        assertThat(rejected).isEqualTo(removed); // identical scoring: removal is provenance, not a different penalty
        assertThat(removed.get("s.rows_emitted", 0)).isEqualTo(2);
    }

    @Test
    void duplicatePredictionsCountOnceAndTheFirstWins() {
        Counts c = score(p("BTC", "POSITIVE", "NONE_REPORTED", "NEGATIVE"), BTC_RIGHT);
        assertThat(c.get("s.rows_emitted", 0)).isEqualTo(1);
        assertThat(c.get("s.compared", 0)).isEqualTo(1);
        assertThat(c.get("s.fully_correct", 0)).isZero(); // the correct second row is ignored
        Counts unexpectedTwice = score(BTC_RIGHT, p("XRP", "NEUTRAL", "NONE_REPORTED", "UNCLEAR"), p("XRP", "NEGATIVE", "NONE_REPORTED", "UNCLEAR"));
        assertThat(unexpectedTwice.get("s.unexpected_rows", 0)).isEqualTo(1);
    }

    @Test
    void invalidLabelsAreWrongNotErrors() {
        Counts c = score(p("BTC", "BOGUS", "NOPE", null));
        assertThat(c.get("s.compared", 0)).isEqualTo(1);
        assertThat(c.get("s.tone_ok", 0)).isZero();
        assertThat(c.get("s.market_ok", 0)).isZero();
        assertThat(c.get("s.implication_ok", 0)).isZero();
        assertThat(c.get("s.fully_correct", 0)).isZero();
    }

    @Test
    void unknownCoinsAreUnexpectedRows() {
        Counts c = score(BTC_RIGHT, p("ZZZ", "NEUTRAL", "NONE_REPORTED", "UNCLEAR"), p(null, "NEUTRAL", "NONE_REPORTED", "UNCLEAR"));
        assertThat(c.get("s.unexpected_rows", 0)).isEqualTo(2); // an unresolvable coin id maps to a null symbol
        assertThat(c.get("s.rows_emitted", 0)).isEqualTo(3);
    }

    @Test
    void documentWithNoGoldRowsPenalisesEveryEmittedRow() {
        Case none = new Case("n", null, List.of(), true, List.of(), List.of(), List.of(), "CRYPTO");
        Counts c = BenchmarkScorer.sentiment("s", none, List.of(BTC_RIGHT));
        assertThat(c.get("s.expected", 0)).isZero();
        assertThat(c.get("s.unexpected_rows", 0)).isEqualTo(1);
    }
}
