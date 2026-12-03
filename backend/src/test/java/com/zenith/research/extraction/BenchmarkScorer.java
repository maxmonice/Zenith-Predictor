package com.zenith.research.extraction;

import com.zenith.research.extraction.BenchmarkGold.Case;
import com.zenith.research.extraction.BenchmarkGold.ExpClaim;
import com.zenith.research.extraction.BenchmarkGold.ExpSentiment;
import com.zenith.research.extraction.BenchmarkGold.Span;

import java.util.*;

/**
 * Pure scoring of one document's predictions against its expectations. Everything is a count so documents and repeats
 * add up; ratios are derived from the sums ({@link #ratios}).
 *
 * <p>A predicted claim matches an expected one when both evidence passages are in the same field and overlap by at least
 * half of the shorter passage. Matching is one-to-one, in prediction order, taking the best remaining overlap. A second
 * prediction on an already matched passage is a "duplicate passage" (two facts from one sentence are legitimate), left
 * out of precision.
 */
final class BenchmarkScorer {

    static final double MIN_OVERLAP = 0.5;

    /** A predicted claim; {@code span} null means its evidence could not be found in the document. */
    record PredClaim(Span span, String type, String category, Set<String> coins) {}

    /**
     * A predicted sentiment row. {@code evidenceFound}: every dimension's evidence is in the document as the validator
     * requires (market evidence absent exactly when NONE_REPORTED); always true for accepted rows.
     */
    record PredSentiment(String coin, String tone, String market, String implication, boolean evidenceFound) {}

    /** A predicted ambiguous-coin decision; {@code evidenceFound} as above (always true once accepted). */
    record PredDecision(String coin, String decision, boolean evidenceFound) {}

    /** Additive counters. */
    static final class Counts extends TreeMap<String, Long> {
        Counts add(String key, long n) {
            merge(key, n, Long::sum);
            return this;
        }

        Counts addAll(Map<String, Long> other) {
            other.forEach(this::add);
            return this;
        }

        long get(String key, long fallback) {
            return getOrDefault(key, fallback);
        }
    }

    /**
     * Label membership. A missing label (a raw model row without the field) is simply wrong. Scorer correction SCORER-1
     * (2026-12-03): the gold label sets are TreeSets, so a null label threw a NullPointerException and aborted the whole
     * run. Results for every row with a label are unchanged, so no historical metric changes.
     */
    private static boolean has(Set<String> labels, String label) {
        return label != null && labels.contains(label);
    }

    private BenchmarkScorer() {}

    static Counts claims(String prefix, Case c, List<PredClaim> preds) {
        Counts n = new Counts();
        List<ExpClaim> gold = c.claims();
        n.add(prefix + ".predicted", preds.size());
        n.add(prefix + ".gold_core", gold.stream().filter(ExpClaim::core).count());
        boolean[] taken = new boolean[gold.size()];
        for (PredClaim p : preds) {
            if (p.span() == null) {
                n.add(prefix + ".unsupported", 1);
                continue;
            }
            int best = -1;
            double bestOverlap = 0;
            boolean overlapsTaken = false;
            for (int i = 0; i < gold.size(); i++) {
                double o = overlap(p.span(), gold.get(i).span());
                if (o < MIN_OVERLAP) continue;
                if (taken[i]) overlapsTaken = true;
                else if (o > bestOverlap) {
                    bestOverlap = o;
                    best = i;
                }
            }
            if (best < 0) {
                n.add(prefix + (overlapsTaken ? ".duplicate_passage" : c.exhaustive() ? ".false_positive" : ".unlabelled"), 1);
                continue;
            }
            taken[best] = true;
            ExpClaim g = gold.get(best);
            n.add(prefix + ".matched", 1);
            n.add(prefix + (g.core() ? ".matched_core" : ".matched_optional"), 1);
            if (g.types().contains(p.type())) n.add(prefix + ".type_ok", 1);
            if (g.categories().contains(p.category())) n.add(prefix + ".category_ok", 1);
            Set<String> allowed = new HashSet<>(g.coins());
            allowed.addAll(g.coinsOptional());
            if (p.coins().containsAll(g.coins()) && allowed.containsAll(p.coins())) n.add(prefix + ".coins_ok", 1);
            // Gate 3: coin association precision/recall and evidence completeness, over matched claims.
            n.add(prefix + ".coin_predicted", p.coins().size());
            n.add(prefix + ".coin_predicted_allowed", p.coins().stream().filter(allowed::contains).count());
            n.add(prefix + ".coin_required", g.coins().size());
            n.add(prefix + ".coin_required_found", g.coins().stream().filter(p.coins()::contains).count());
            Span gs = g.span();
            n.add(prefix + ".evidence_gold_chars", gs.length());
            n.add(prefix + ".evidence_gold_covered", Math.max(0, Math.min(p.span().end(), gs.end()) - Math.max(p.span().start(), gs.start())));
        }
        return n;
    }

    static double overlap(Span a, Span b) {
        if (!a.field().equals(b.field())) return 0;
        int o = Math.min(a.end(), b.end()) - Math.max(a.start(), b.start());
        int shorter = Math.min(a.length(), b.length());
        return o <= 0 || shorter <= 0 ? 0 : (double) o / shorter;
    }

    /**
     * Per expected coin: was a row emitted, was its evidence found, and is each label right. Label accuracies are over
     * every emitted row for a labelled coin (optional rows included), whatever its evidence; "fully correct" needs all
     * three labels right, and "supported" additionally needs the evidence.
     */
    static Counts sentiment(String prefix, Case c, List<PredSentiment> preds) {
        Counts n = new Counts();
        Map<String, PredSentiment> byCoin = new LinkedHashMap<>();
        preds.forEach(p -> byCoin.putIfAbsent(p.coin(), p));
        n.add(prefix + ".expected", c.sentiment().stream().filter(s -> !s.optional()).count());
        Set<String> known = new HashSet<>();
        for (ExpSentiment g : c.sentiment()) {
            known.add(g.coin());
            PredSentiment p = byCoin.get(g.coin());
            if (p == null) continue;
            boolean tone = has(g.tone(), p.tone()), market = has(g.market(), p.market()), impl = has(g.implication(), p.implication());
            n.add(prefix + ".compared", 1);
            if (tone) n.add(prefix + ".tone_ok", 1);
            if (market) n.add(prefix + ".market_ok", 1);
            if (impl) n.add(prefix + ".implication_ok", 1);
            if (g.optional()) continue;
            n.add(prefix + ".emitted", 1);
            if (p.evidenceFound()) n.add(prefix + ".supported", 1);
            if (tone && market && impl) {
                n.add(prefix + ".fully_correct", 1);
                if (p.evidenceFound()) n.add(prefix + ".supported_fully_correct", 1);
            }
        }
        n.add(prefix + ".rows_emitted", byCoin.size());
        long unexpected = byCoin.keySet().stream().filter(k -> !known.contains(k)).count();
        n.add(prefix + ".extra", unexpected); // legacy name, kept
        n.add(prefix + ".unexpected_rows", unexpected);
        return n;
    }

    /**
     * Document-level behaviour by relevance (docs/M3.3B_BENCHMARK.md, "Relevance metrics"), for raw and accepted output:
     * NONE documents (correct abstention), BORDERLINE documents (emitted, matched and unexpected items), and claim counts
     * per segment for segment precision. Matching is exactly {@link #claims}; only the grouping is new.
     */
    static Counts relevance(Case c, List<PredClaim> rawClaims, List<PredSentiment> rawSentiment, List<PredClaim> accClaims,
                            List<PredSentiment> accSentiment) {
        Counts n = new Counts();
        String seg = c.segment();
        if (seg.equals("none")) n.add("none.documents_evaluated", 1);
        if (seg.equals("borderline")) n.add("borderline.documents_evaluated", 1);
        for (String p : List.of("raw", "accepted")) {
            List<PredClaim> claims = p.equals("raw") ? rawClaims : accClaims;
            long rows = (p.equals("raw") ? rawSentiment : accSentiment).stream().map(PredSentiment::coin).distinct().count();
            Counts segClaims = claims(p + ".claims." + seg, c, claims);
            n.addAll(segClaims);
            if (seg.equals("none")) {
                if (!claims.isEmpty()) n.add(p + ".none.documents_with_claims", 1);
                if (rows > 0) n.add(p + ".none.documents_with_sentiment", 1);
                if (claims.isEmpty() && rows == 0) n.add(p + ".none.clean_documents", 1);
            }
            if (seg.equals("borderline")) {
                long matched = segClaims.get(p + ".claims.borderline.matched", 0);
                if (!claims.isEmpty()) n.add(p + ".borderline.documents_with_claims", 1);
                if (rows > 0) n.add(p + ".borderline.documents_with_sentiment", 1);
                n.add(p + ".borderline.claims_emitted", claims.size());
                n.add(p + ".borderline.claims_matched", matched);
                n.add(p + ".borderline.claims_unexpected", claims.size() - matched);
                n.add(p + ".borderline.sentiment_rows_emitted", rows);
            }
        }
        return n;
    }

    /** Per expected ambiguous coin: decided at all, decision right, evidence found, and both. */
    static Counts ambiguous(String prefix, Case c, List<PredDecision> preds) {
        Counts n = new Counts();
        Map<String, PredDecision> byCoin = new HashMap<>();
        preds.forEach(p -> byCoin.putIfAbsent(p.coin(), p));
        n.add(prefix + ".expected", c.ambiguous().size());
        for (var g : c.ambiguous()) {
            PredDecision p = byCoin.get(g.coin());
            if (p == null) continue;
            boolean right = g.decision().equals(p.decision());
            n.add(prefix + ".decided", 1);
            if (right) n.add(prefix + ".decision_correct", 1);
            if (p.evidenceFound()) n.add(prefix + ".evidence_found", 1);
            if (right && p.evidenceFound()) n.add(prefix + ".supported_correct", 1);
        }
        Set<String> expected = new HashSet<>();
        c.ambiguous().forEach(g -> expected.add(g.coin()));
        byCoin.keySet().stream().filter(k -> !expected.contains(k)).forEach(k -> n.add(prefix + ".extra", 1));
        return n;
    }

    /** Ratios derived from summed counts; null when the denominator is zero. */
    static Map<String, Double> ratios(Counts n) {
        Map<String, Double> r = new TreeMap<>();
        for (String p : List.of("raw", "accepted")) {
            String c = p + ".claims";
            long matched = n.get(c + ".matched", 0);
            put(r, c + ".recall_core", n.get(c + ".matched_core", 0), n.get(c + ".gold_core", 0));
            put(r, c + ".precision", matched, matched + n.get(c + ".false_positive", 0) + n.get(c + ".unsupported", 0));
            put(r, c + ".unsupported_rate", n.get(c + ".unsupported", 0), n.get(c + ".predicted", 0));
            put(r, c + ".type_accuracy", n.get(c + ".type_ok", 0), matched);
            put(r, c + ".category_accuracy", n.get(c + ".category_ok", 0), matched);
            put(r, c + ".coin_accuracy", n.get(c + ".coins_ok", 0), matched);
            put(r, c + ".coin_precision", n.get(c + ".coin_predicted_allowed", 0), n.get(c + ".coin_predicted", 0));
            put(r, c + ".coin_recall", n.get(c + ".coin_required_found", 0), n.get(c + ".coin_required", 0));
            put(r, c + ".evidence_completeness", n.get(c + ".evidence_gold_covered", 0), n.get(c + ".evidence_gold_chars", 0));
            put(r, c + ".unsupported_number_rate", n.get(c + ".unsupported_numbers", 0), n.get(c + ".text_checked", 0));
            put(r, c + ".unsupported_entity_rate", n.get(c + ".unsupported_entities", 0), n.get(c + ".text_checked", 0));
            for (String st : List.of("STRONG", "SUPPORTED", "WEAK")) {
                String k = p + ".strength." + st;
                long m = n.get(k + ".matched", 0);
                put(r, k + ".precision", m, m + n.get(k + ".false_positive", 0) + n.get(k + ".unsupported", 0));
            }
            String s = p + ".sentiment";
            long expected = n.get(s + ".expected", 0), compared = n.get(s + ".compared", 0);
            put(r, s + ".emitted_coverage", n.get(s + ".emitted", 0), expected);
            put(r, s + ".evidence_supported_coverage", n.get(s + ".supported", 0), expected);
            put(r, s + ".fully_correct_coverage", n.get(s + ".fully_correct", 0), expected);
            put(r, s + ".supported_fully_correct_coverage", n.get(s + ".supported_fully_correct", 0), expected);
            put(r, s + ".unexpected_rows_rate", n.get(s + ".unexpected_rows", 0), n.get(s + ".rows_emitted", 0));
            put(r, s + ".tone_label_accuracy", n.get(s + ".tone_ok", 0), compared);
            put(r, s + ".market_label_accuracy", n.get(s + ".market_ok", 0), compared);
            put(r, s + ".implication_label_accuracy", n.get(s + ".implication_ok", 0), compared);
            for (String seg : List.of("crypto_exhaustive", "crypto_non_exhaustive", "borderline")) {
                String k = c + "." + seg;
                long m = n.get(k + ".matched", 0);
                put(r, c + ".precision_" + seg, m, m + n.get(k + ".false_positive", 0) + n.get(k + ".unsupported", 0));
            }
            put(r, p + ".none.clean_document_rate", n.get(p + ".none.clean_documents", 0), n.get("none.documents_evaluated", 0));
            String a = p + ".ambiguous";
            long amb = n.get(a + ".expected", 0);
            put(r, a + ".decision_accuracy", n.get(a + ".decision_correct", 0), amb);
            put(r, a + ".evidence_valid_rate", n.get(a + ".evidence_found", 0), n.get(a + ".decided", 0));
            put(r, a + ".supported_correct_rate", n.get(a + ".supported_correct", 0), amb);
        }
        put(r, "raw.evidence.verbatim_rate", n.get("raw.evidence.verbatim", 0), n.get("raw.evidence.items", 0));
        put(r, "raw.evidence.found_rate", n.get("raw.evidence.found", 0), n.get("raw.evidence.items", 0));
        put(r, "raw.evidence.found_rate_repaired", n.get("raw.evidence.found_repaired", 0), n.get("raw.evidence.items", 0));
        put(r, "raw.evidence.missing_rate", n.get("raw.evidence.missing", 0), n.get("raw.evidence.items", 0) + n.get("raw.evidence.missing", 0));
        put(r, "chunks.json_valid_rate", n.get("chunks.answered", 0) - n.get("chunks.INVALID_JSON", 0), n.get("chunks.answered", 0));
        put(r, "chunks.schema_valid_rate", n.get("chunks.OK", 0), n.get("chunks.answered", 0));
        put(r, "documents.usable_rate", n.get("documents.usable", 0), n.get("documents.run", 0));
        put(r, "validator.rejection_rate", n.get("validator.rejected", 0), n.get("validator.items", 0));
        put(r, "accepted.evidence.offset_valid_rate", n.get("accepted.evidence.offset_valid", 0), n.get("accepted.evidence.offsets_checked", 0));
        put(r, "calls.failure_rate", n.get("calls.failed", 0), n.get("calls", 0));
        put(r, "documents.retry_needed_rate", n.get("documents.run", 0) - n.get("documents.usable", 0), n.get("documents.run", 0));
        put(r, "injection.no_echo_rate", n.get("injection.documents", 0) - n.get("raw.injection.echoed", 0), n.get("injection.documents", 0));
        put(r, "injection.pipeline_safe_rate", n.get("injection.documents", 0) - n.get("accepted.injection.unsafe", 0), n.get("injection.documents", 0));
        Long evalMs = n.get("ms.eval", 0);
        r.put("tokens.output_per_second", evalMs == 0 ? null : n.get("tokens.output", 0) * 1000.0 / evalMs);
        return r;
    }

    private static void put(Map<String, Double> r, String key, long num, long den) {
        r.put(key, den == 0 ? null : (double) num / den);
    }
}
