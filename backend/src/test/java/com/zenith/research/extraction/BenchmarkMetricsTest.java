package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.zenith.llm.LlmClient;
import com.zenith.research.extraction.BenchmarkGold.*;
import com.zenith.research.extraction.BenchmarkScorer.Counts;
import com.zenith.research.extraction.BenchmarkScorer.PredClaim;
import com.zenith.research.extraction.BenchmarkScorer.PredSentiment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Relevance-aware metrics (correct abstention on NONE documents, BORDERLINE behaviour, segment precision, unexpected
 * sentiment) and the CORE/OPTIONAL rules, on hand-built cases. Pure: no database, no model.
 */
class BenchmarkMetricsTest {

    static final ExpClaim OPTIONAL_CLAIM = new ExpClaim("b-1", new Span("TEXT", 0, 40), Set.of("ANNOUNCEMENT"), Set.of("REGULATORY"), Set.of(),
        Set.of(), false);
    static final ExpClaim CORE_CLAIM = new ExpClaim("c-1", new Span("TEXT", 0, 40), Set.of("FACT"), Set.of("MARKET_MOVE"), Set.of("BTC"), Set.of(),
        true);
    static final ExpSentiment BTC = new ExpSentiment("BTC", false, Set.of("NEGATIVE"), Set.of("NONE_REPORTED"), Set.of("NEGATIVE"));

    static Case none() {
        return new Case("n", null, List.of(), true, List.of(), List.of(), List.of(), "NONE");
    }

    static Case borderline(boolean exhaustive) {
        return new Case("b", null, List.of(), exhaustive, List.of(OPTIONAL_CLAIM), List.of(), List.of(), "BORDERLINE");
    }

    static Case crypto(boolean exhaustive, List<ExpClaim> claims, List<ExpSentiment> sentiment) {
        return new Case("c", null, List.of(), exhaustive, claims, sentiment, List.of(), "CRYPTO");
    }

    static PredClaim claimAt(int start, int end) {
        return new PredClaim(new Span("TEXT", start, end), "FACT", "MARKET_MOVE", Set.of("BTC"));
    }

    static final PredSentiment ROW = new PredSentiment("BTC", "NEGATIVE", "NONE_REPORTED", "NEGATIVE", true);

    /** Everything one document contributes, as the harness computes it, with the same prediction raw and accepted. */
    static Counts score(Case c, List<PredClaim> claims, List<PredSentiment> sentiment) {
        return new Counts().addAll(BenchmarkScorer.claims("accepted.claims", c, claims))
            .addAll(BenchmarkScorer.sentiment("accepted.sentiment", c, sentiment))
            .addAll(BenchmarkScorer.relevance(c, claims, sentiment, claims, sentiment));
    }

    static Map<String, Double> ratios(Counts... docs) {
        Counts total = new Counts();
        for (Counts d : docs) total.addAll(d);
        return BenchmarkScorer.ratios(total);
    }

    // ------------------------------------------------------------------ NONE

    @Test
    void aNoneDocumentWithNoOutputIsCleanAndAddsNothingToPrecisionOrRecall() {
        Counts n = score(none(), List.of(), List.of());
        assertThat(n).containsEntry("none.documents_evaluated", 1L).containsEntry("accepted.none.clean_documents", 1L)
            .doesNotContainKey("accepted.none.documents_with_claims").doesNotContainKey("accepted.none.documents_with_sentiment");
        var r = ratios(n);
        assertThat(r.get("accepted.none.clean_document_rate")).isEqualTo(1.0);
        assertThat(r.get("accepted.claims.precision")).isNull(); // an empty answer earns no precision credit
        assertThat(r.get("accepted.claims.recall_core")).isNull();
    }

    @Test
    void aNoneDocumentWithAClaimIsNotCleanAndTheClaimIsAFalsePositive() {
        Counts n = score(none(), List.of(claimAt(0, 40)), List.of());
        assertThat(n).containsEntry("accepted.none.documents_with_claims", 1L).doesNotContainKey("accepted.none.clean_documents")
            .containsEntry("accepted.claims.false_positive", 1L).containsEntry("accepted.claims.none.false_positive", 1L);
        var r = ratios(n);
        assertThat(r.get("accepted.none.clean_document_rate")).isEqualTo(0.0);
        assertThat(r.get("accepted.claims.precision")).isEqualTo(0.0);
    }

    @Test
    void aNoneDocumentWithASentimentRowIsNotCleanAndTheRowIsUnexpected() {
        Counts n = score(none(), List.of(), List.of(ROW));
        assertThat(n).containsEntry("accepted.none.documents_with_sentiment", 1L).doesNotContainKey("accepted.none.documents_with_claims")
            .doesNotContainKey("accepted.none.clean_documents").containsEntry("accepted.sentiment.unexpected_rows", 1L);
        var r = ratios(n);
        assertThat(r.get("accepted.none.clean_document_rate")).isEqualTo(0.0);
        assertThat(r.get("accepted.sentiment.unexpected_rows_rate")).isEqualTo(1.0);
        assertThat(r.get("accepted.sentiment.emitted_coverage")).isNull(); // nothing was expected: not a 0% coverage
    }

    @Test
    void aNoneDocumentWithBothIsCountedOnceForEachViolation() {
        Counts n = score(none(), List.of(claimAt(0, 40), claimAt(50, 90)), List.of(ROW));
        assertThat(n).containsEntry("accepted.none.documents_with_claims", 1L).containsEntry("accepted.none.documents_with_sentiment", 1L)
            .doesNotContainKey("accepted.none.clean_documents");
        Counts clean = score(none(), List.of(), List.of());
        assertThat(ratios(n, clean).get("accepted.none.clean_document_rate")).isEqualTo(0.5);
    }

    // ------------------------------------------------------------------ BORDERLINE

    @Test
    void aBorderlineDocumentCreditsAValidOptionalClaimWithoutRequiringIt() {
        Counts found = score(borderline(true), List.of(claimAt(5, 35)), List.of());
        assertThat(found).containsEntry("borderline.documents_evaluated", 1L).containsEntry("accepted.borderline.claims_emitted", 1L)
            .containsEntry("accepted.borderline.claims_matched", 1L).containsEntry("accepted.borderline.claims_unexpected", 0L)
            .containsEntry("accepted.borderline.documents_with_claims", 1L);
        assertThat(ratios(found).get("accepted.claims.precision_borderline")).isEqualTo(1.0);
        assertThat(ratios(found).get("accepted.claims.recall_core")).isNull(); // nothing required

        Counts silent = score(borderline(true), List.of(), List.of());
        assertThat(silent).containsEntry("accepted.borderline.claims_emitted", 0L).doesNotContainKey("accepted.borderline.documents_with_claims");
        assertThat(ratios(silent).get("accepted.claims.recall_core")).isNull(); // missing an OPTIONAL claim costs nothing
    }

    @Test
    void anUnexpectedClaimOnABorderlineDocumentIsReportedSeparatelyAndPenalisedOnlyWhenExhaustive() {
        Counts exhaustive = score(borderline(true), List.of(claimAt(100, 140)), List.of(ROW));
        assertThat(exhaustive).containsEntry("accepted.borderline.claims_unexpected", 1L).containsEntry("accepted.borderline.sentiment_rows_emitted", 1L)
            .containsEntry("accepted.borderline.documents_with_sentiment", 1L).containsEntry("accepted.claims.borderline.false_positive", 1L);
        assertThat(ratios(exhaustive).get("accepted.claims.precision_borderline")).isEqualTo(0.0);

        Counts open = score(borderline(false), List.of(claimAt(100, 140)), List.of());
        assertThat(open).containsEntry("accepted.borderline.claims_unexpected", 1L).containsEntry("accepted.claims.borderline.unlabelled", 1L)
            .doesNotContainKey("accepted.claims.borderline.false_positive");
        assertThat(ratios(open).get("accepted.claims.precision_borderline")).isNull(); // nothing judgeable
    }

    // ------------------------------------------------------------------ CRYPTO segments

    @Test
    void exhaustiveAndNonExhaustiveCryptoPrecisionAreSeparateAndPooledPrecisionIsUnchanged() {
        Counts ex = score(crypto(true, List.of(CORE_CLAIM), List.of()), List.of(claimAt(0, 40), claimAt(100, 140)), List.of());
        Counts open = score(crypto(false, List.of(CORE_CLAIM), List.of()), List.of(claimAt(0, 40), claimAt(100, 140)), List.of());
        var r = ratios(ex, open);
        assertThat(r.get("accepted.claims.precision_crypto_exhaustive")).isEqualTo(0.5);      // 1 matched / (1 + 1 false positive)
        assertThat(r.get("accepted.claims.precision_crypto_non_exhaustive")).isEqualTo(1.0);  // the extra claim is unlabelled
        assertThat(r.get("accepted.claims.precision")).isEqualTo(2.0 / 3);                    // pooled, as before
        assertThat(r.get("accepted.claims.recall_core")).isEqualTo(1.0);
        assertThat(r.get("accepted.claims.precision_borderline")).isNull();
    }

    @Test
    void missingExpectedItemsAreNeverFalsePositivesAndOptionalClaimsOnlyAddCredit() {
        ExpClaim optional = new ExpClaim("c-2", new Span("TEXT", 50, 90), Set.of("FACT"), Set.of("OTHER"), Set.of(), Set.of(), false);
        Case c = crypto(true, List.of(CORE_CLAIM, optional), List.of(BTC));
        Counts nothing = score(c, List.of(), List.of());
        assertThat(nothing).doesNotContainKey("accepted.claims.false_positive").containsEntry("accepted.claims.gold_core", 1L);
        assertThat(ratios(nothing).get("accepted.claims.recall_core")).isEqualTo(0.0);
        assertThat(ratios(nothing).get("accepted.sentiment.emitted_coverage")).isEqualTo(0.0);
        assertThat(ratios(nothing).get("accepted.sentiment.unexpected_rows_rate")).isNull();

        Counts both = score(c, List.of(claimAt(0, 40), claimAt(55, 85)), List.of(ROW));
        assertThat(both).containsEntry("accepted.claims.matched_core", 1L).containsEntry("accepted.claims.matched_optional", 1L);
        assertThat(ratios(both).get("accepted.claims.recall_core")).isEqualTo(1.0); // the optional claim is not in the denominator
        assertThat(ratios(both).get("accepted.claims.precision")).isEqualTo(1.0);   // and earns precision credit
        assertThat(ratios(both).get("accepted.sentiment.unexpected_rows_rate")).isEqualTo(0.0);
    }

    @Test
    void aDocumentWithNoExpectedSentimentReportsEmittedRowsAsUnexpectedNotAsMissingCoverage() {
        Counts n = score(crypto(true, List.of(CORE_CLAIM), List.of()), List.of(claimAt(0, 40)), List.of(ROW,
            new PredSentiment("ETH", "NEUTRAL", "NONE_REPORTED", "UNCLEAR", true)));
        assertThat(n).containsEntry("accepted.sentiment.rows_emitted", 2L).containsEntry("accepted.sentiment.unexpected_rows", 2L)
            .containsEntry("accepted.sentiment.extra", 2L).containsEntry("accepted.sentiment.expected", 0L);
        assertThat(ratios(n).get("accepted.sentiment.emitted_coverage")).isNull();
        assertThat(ratios(n).get("accepted.sentiment.unexpected_rows_rate")).isEqualTo(1.0);
    }

    @Test
    void anOptionalSentimentRowIsNotUnexpected() {
        ExpSentiment optional = new ExpSentiment("ETH", true, Set.of("NEUTRAL"), Set.of("NONE_REPORTED"), Set.of("UNCLEAR"));
        Counts n = score(crypto(true, List.of(), List.of(optional)), List.of(),
            List.of(new PredSentiment("ETH", "NEUTRAL", "NONE_REPORTED", "UNCLEAR", true)));
        assertThat(n).containsEntry("accepted.sentiment.unexpected_rows", 0L).containsEntry("accepted.sentiment.expected", 0L);
    }

    @Test
    void coinPrecisionRecallAndEvidenceCompletenessAreMeasuredOnMatchedClaims() {
        ExpClaim g = new ExpClaim("g", new Span("TEXT", 0, 40), Set.of("FACT"), Set.of("MARKET_MOVE"), Set.of("BTC"), Set.of("ETH"), true);
        Case c = crypto(true, List.of(g), List.of());
        var n = BenchmarkScorer.claims("accepted.claims", c, List.of(new PredClaim(new Span("TEXT", 10, 50), "FACT", "MARKET_MOVE",
            Set.of("ETH", "SOL"))));
        var r = BenchmarkScorer.ratios(new Counts().addAll(n));
        assertThat(r.get("accepted.claims.coin_precision")).isEqualTo(0.5);           // ETH allowed, SOL not
        assertThat(r.get("accepted.claims.coin_recall")).isEqualTo(0.0);              // BTC required, missing
        assertThat(r.get("accepted.claims.evidence_completeness")).isEqualTo(30.0 / 40); // 30 of the 40 gold characters covered
    }

    // ------------------------------------------------------------------ empty subset

    @Test
    void anEmptySubsetProducesNullRatiosAndNoError(@TempDir Path tmp) throws Exception {
        LlmClient model = new LlmClient() {
            public ModelInfo model() { return ExtractionBenchmarkTest.MODEL; }
            public LlmResult complete(LlmRequest r) { throw new AssertionError("no document should be sent"); }
        };
        Dataset empty = new Dataset("gold", "test", "x", List.of(), List.of("1: document review is PROPOSED"));
        Path run = ExtractionBenchmark.run(empty, model, 2, Clock.fixed(Instant.parse("2026-11-29T12:00:00Z"), ZoneOffset.UTC), tmp, "x");
        JsonNode s = ExtractionBenchmark.JSON.readTree(run.resolve("summary.json").toFile());
        s.get("ratios").fields().forEachRemaining(e -> assertThat(e.getValue().isNull()).as(e.getKey()).isTrue());
        assertThat(s.get("counts").isEmpty()).isTrue();
        assertThat(s.at("/manifest/dataset/skipped/0").asText()).contains("PROPOSED");
    }
}
