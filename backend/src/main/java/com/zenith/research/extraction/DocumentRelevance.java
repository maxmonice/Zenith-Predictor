package com.zenith.research.extraction;

import com.zenith.research.extraction.ExtractionValidator.Candidate;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Document-level crypto relevance (M3.3b S3, rules {@value #RULES}) as an explicit three-way tier, kept apart from whether
 * a document has enough content to extract from: this never looks at how much text there is.
 *
 * <p><b>Scope: REGULATOR documents only</b> ({@link ExtractionValidator}). Every other source already needs a coin
 * candidate to be eligible ({@code ExtractionStore.ELIGIBLE}), so their relevance is established by the matcher and this
 * rule is not applied to them. Regulator documents are the only ones that reach the model with no coin at all.
 *
 * <p>Tiers: CRYPTO (accept as usual), BORDERLINE (accept, and label the run), NONE (no crypto signal at all: claims and
 * sentiment are rejected with an explicit relevance reason). Only NONE ever discards anything, so the lexicon errs
 * inclusive and the weak terms can keep a document but never discard one.
 *
 * <p>CRYPTO when any of: an OFFICIAL_FEED link; a strong term in the title; a text-matched LINKED coin in the title; at
 * least {@value #CRYPTO_OCCURRENCES} strong signals in all (strong-term occurrences in title and text, plus one per
 * distinct text-matched LINKED coin). BORDERLINE when not CRYPTO and any of: exactly one strong signal; at least one weak
 * term; a validated CONFIRM decision on an ambiguous coin. NONE otherwise. AMBIGUOUS candidates alone are not a signal.
 */
final class DocumentRelevance {

    /** Version of the term lists and the tier rule; bump with any change and replay before using it. */
    static final String RULES = "r1";
    static final int CRYPTO_OCCURRENCES = 2;
    /** The source type this rule is applied to. */
    static final String SCOPE = "REGULATOR";
    /** The reason recorded for every claim or sentiment row rejected because its document has no crypto signal. */
    static final String NONE_REASON = "document has no crypto-relevance signal";

    enum Tier { CRYPTO, BORDERLINE, NONE }

    /** A coin link of the document: status LINKED or AMBIGUOUS; method OFFICIAL_FEED or a text method (NAME, TICKER, ...). */
    record Link(String symbol, String status, String method, boolean inTitle) {
        boolean linked() {
            return status.equals("LINKED");
        }
    }

    record Result(Tier tier, List<String> reasons, int strongOccurrences, List<String> strongTerms, List<String> weakTerms) {}

    /** Terms that name crypto assets, markets or mechanisms on their own. "cryptography" and other crypto- compounds are excluded. */
    static final Pattern STRONG = Pattern.compile("(?<![\\p{L}\\p{N}])(?:crypto(?![\\p{L}\\p{N}])|cryptocurrenc(?:y|ies)|digital[- ]assets?"
        + "|virtual[- ](?:currenc(?:y|ies)|assets?)|bitcoins?|ethereum|stablecoins?|defi|nfts?|altcoins?|web3|on-chain|smart[- ]contracts?"
        + "|decentrali[sz]ed[- ]finance|rug[- ]pull|liquidity[- ]pools?|seed[- ]phrase)(?![\\p{L}\\p{N}])",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    /** Terms with an ordinary non-crypto sense ("token gesture", "wallet share"): they can keep a document, never discard it. */
    static final Pattern WEAK = Pattern.compile("(?<![\\p{L}\\p{N}])(?:blockchains?|tokens?|tokeni[sz](?:ed|ation|ing|e)|wallets?|custod(?:y|ial|ian)s?"
        + "|ledgers?|staking|ether|digital[- ]currenc(?:y|ies)|cbdcs?|mining|miners?|coins?|dapps?|airdrops?|dex(?:es)?|private[- ]keys?|hash[- ]?rate)"
        + "(?![\\p{L}\\p{N}])", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private DocumentRelevance() {}

    /** Whether the rule applies to documents of this source type. */
    static boolean appliesTo(String sourceType) {
        return SCOPE.equals(sourceType);
    }

    static Result assess(String title, String text, List<Link> links, boolean confirmedAmbiguous) {
        return assess(title, text, links, confirmedAmbiguous, STRONG, WEAK);
    }

    /** As above with other term patterns: used only to report what a lexicon change WOULD do, never to choose one. */
    static Result assess(String title, String text, List<Link> links, boolean confirmedAmbiguous, Pattern strongTerms, Pattern weakTerms) {
        String t = title == null ? "" : title, x = text == null ? "" : text;
        List<String> reasons = new ArrayList<>();
        List<String> strong = hits(strongTerms, t + "\n" + x), weak = hits(weakTerms, t + "\n" + x);
        boolean strongInTitle = strongTerms.matcher(t).find();
        List<Link> linked = links.stream().filter(Link::linked).toList();
        boolean official = linked.stream().anyMatch(l -> l.method().equals("OFFICIAL_FEED"));
        List<Link> textLinked = linked.stream().filter(l -> !l.method().equals("OFFICIAL_FEED")).toList();
        boolean linkedInTitle = textLinked.stream().anyMatch(Link::inTitle);
        int occurrences = strong.size() + textLinked.size();

        if (official) reasons.add("official feed link");
        if (strongInTitle) reasons.add("strong term in title");
        if (linkedInTitle) reasons.add("linked coin in title");
        if (occurrences >= CRYPTO_OCCURRENCES) reasons.add(occurrences + " strong signals");
        if (!reasons.isEmpty()) return new Result(Tier.CRYPTO, reasons, occurrences, strong, weak);

        if (occurrences == 1) reasons.add("one strong signal");
        if (!weak.isEmpty()) reasons.add("weak term(s) " + new TreeSet<>(weak));
        if (confirmedAmbiguous) reasons.add("validated CONFIRM on an ambiguous coin");
        if (!reasons.isEmpty()) return new Result(Tier.BORDERLINE, reasons, occurrences, strong, weak);
        return new Result(Tier.NONE, List.of("no crypto signal"), 0, strong, weak);
    }

    /**
     * The document's links as the validator knows them (it is not given the link method or the in-title flag, and
     * coin matching is not changed for this): a LINKED candidate without an evidence span is the official-feed link (the
     * matcher writes no span for it); any other LINKED candidate is a text match, in the title when its symbol or name is.
     */
    static List<Link> links(List<Candidate> candidates, String title) {
        String t = title == null ? "" : title;
        List<Link> out = new ArrayList<>();
        for (Candidate c : candidates) {
            boolean official = c.linked() && c.ambiguousSpan() == null;
            boolean inTitle = mentions(t, c.symbol()) || (c.name() != null && mentions(t, c.name()));
            out.add(new Link(c.symbol(), c.linked() ? "LINKED" : "AMBIGUOUS", official ? "OFFICIAL_FEED" : "NAME", inTitle));
        }
        return out;
    }

    private static boolean mentions(String text, String term) {
        return Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(term) + "(?![\\p{L}\\p{N}])", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
            .matcher(text).find();
    }

    /** Lower-cased matches, in order. */
    static List<String> hits(Pattern p, String s) {
        List<String> out = new ArrayList<>();
        Matcher m = p.matcher(s);
        while (m.find()) out.add(m.group().toLowerCase(Locale.ROOT));
        return out;
    }
}
