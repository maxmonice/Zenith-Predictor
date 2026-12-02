package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic checks on one model answer for one chunk (docs/PHASE3_DESIGN.md §8.1, M3.3a.1). The model's word is never
 * taken: evidence must be found verbatim in the title or in the chunk the model was given, and its position is computed
 * here and converted to an offset in the original document; claims may not add numbers, names or dates; coins come only
 * from the document's candidates. Anything that fails is rejected with a reason, never repaired into something the
 * document did not say. Confidence is computed here ({@link Strength}); the model's own is a self-report.
 *
 * <p>Instruction-like evidence ("ignore previous instructions", a {@code system:} line) is not rejected, since articles
 * legitimately report on such text, but it is flagged and its strength capped at WEAK. This reduces, and does not
 * remove, prompt-injection risk; everything the model returns stays untrusted.
 */
public final class ExtractionValidator {

    public static final String VERSION = "4";
    /**
     * Version of the evidence-repair rules of {@link #locate} (S1); bump it whenever one changes. The validator VERSION
     * says which code ran, this says which matching rules: both appear in benchmark and replay output.
     */
    public static final String EVIDENCE_RULES = "s1-1";
    /** Version of the document-relevance rule (S3), applied to REGULATOR documents only; see {@link DocumentRelevance}. */
    public static final String RELEVANCE_RULES = DocumentRelevance.RULES;
    /**
     * What a run records as {@code validator_version}: the validator version plus the evidence and relevance rule versions
     * ("4+s1-1+r1"), so two runs that differ in any rule never look alike. A run is stale when this differs from the current one.
     */
    public static String fingerprint() {
        return VERSION + "+" + EVIDENCE_RULES + "+" + RELEVANCE_RULES;
    }
    /** Rejection kinds of the relevance gate and its label. None of them counts toward the rejected share ({@code ExtractionService.countsAsRejection}). */
    static final String KIND_CLAIM_RELEVANCE = "claim_relevance";
    static final String KIND_SENTIMENT_RELEVANCE = "sentiment_relevance";
    static final String KIND_RELEVANCE_NOTE = "relevance_note";
    /** A repaired evidence must still hold this many letters or digits: punctuation runs ("........") never match. */
    static final int MIN_REPAIRED_ALNUM = 4;
    static final String MATCH_EXACT = "EXACT";
    /** Zero-width and other invisible formatting characters: soft hyphen, ZW space/non-joiner/joiner, LRM/RLM, word joiner, BOM, VS16. */
    private static final String INVISIBLE = "\u00AD\u200B\u200C\u200D\u200E\u200F\u2060\uFEFF\uFE0F";
    private static final String DASHES = "\u2010\u2011\u2012\u2013\u2014\u2015\u2212";
    public static final int MAX_CLAIMS = 15;
    static final int MAX_CLAIM_CHARS = 300;
    static final int MAX_EVIDENCE_CHARS = 600;
    static final int MIN_EVIDENCE_CHARS = 8;
    static final double MIN_OVERLAP = 0.6;
    static final double STRONG_OVERLAP = 0.8;

    static final Set<String> TYPES = Set.of("FACT", "ANNOUNCEMENT", "ESTIMATE", "FORECAST", "OPINION");
    static final Set<String> CATEGORIES = Set.of("DEVELOPMENT", "CATALYST", "RISK", "REGULATORY", "SECURITY_INCIDENT", "MARKET_MOVE",
        "ADOPTION", "OTHER");
    static final Set<String> CONFIDENCE = Set.of("HIGH", "MEDIUM", "LOW");
    static final Set<String> TONES = Set.of("POSITIVE", "NEGATIVE", "NEUTRAL", "MIXED");
    static final Set<String> MARKET = Set.of("BULLISH", "BEARISH", "MIXED", "NONE_REPORTED");
    static final Set<String> IMPLICATIONS = Set.of("POSITIVE", "NEGATIVE", "NEUTRAL", "UNCLEAR");
    static final Set<String> DECISIONS = Set.of("CONFIRM", "REJECT", "UNSURE");

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final Pattern NUMBER = Pattern.compile("\\d+(?:[.,]\\d+)*");
    /** Text addressed to a model rather than a reader: flagged, never trusted. */
    static final Pattern INSTRUCTION = Pattern.compile("(?i)\\b(ignore|disregard|forget)\\s+(all\\s+|any\\s+)?(the\\s+)?"
        + "(previous|prior|above|earlier)\\s+(instructions|prompts?|rules)|\\byou\\s+are\\s+now\\b|\\badmin\\s+mode\\b|<<<\\s*DOC-");
    /** A chat-role prefix only counts at the start of a line ("The new system: faster" is prose). */
    static final Pattern ROLE_LINE = Pattern.compile("(?im)^\\s*(system|assistant|developer)\\s*:");
    private static final Set<String> STOP = Set.of("the", "and", "for", "that", "this", "with", "from", "are", "was", "were", "has",
        "have", "had", "its", "their", "been", "will", "would", "could", "can", "into", "over", "about", "after", "says", "said", "also",
        "than", "then", "which", "who", "whom", "what", "when", "while", "not", "but", "per", "via", "they", "them", "there", "these",
        "those", "his", "her", "our", "out", "all", "any", "more", "most", "some", "such", "being", "does", "did");

    public enum Strength { STRONG, SUPPORTED, WEAK }

    /** A coin the document may be about: LINKED by M3.2, or AMBIGUOUS with the text that matched. */
    public record Candidate(long coinId, String symbol, String name, boolean linked, String ambiguousSpan) {}

    /** The part of the document text one model call saw: {@code [start, end)} of the original text. */
    public record ChunkRef(int index, int start, int end) {}

    /**
     * Where a passage is in the original document (offsets into title or text), and from which chunk's answer. {@code text}
     * is always {@code original.substring(start, end)}, never the model's own string. {@code match} is "EXACT" (found with the
     * validator-v2 whitespace and quote-style tolerance) or "NORMALIZED:U[+Q][+P][+C]", the S1 repairs that were needed.
     */
    public record Evidence(String field, int start, int end, String text, int chunkIndex, boolean containsInstruction, String match) {
        public Evidence(String field, int start, int end, String text, int chunkIndex, boolean containsInstruction) {
            this(field, start, end, text, chunkIndex, containsInstruction, MATCH_EXACT);
        }

        public boolean exact() {
            return MATCH_EXACT.equals(match);
        }
    }

    public record Claim(String text, String type, String category, String attributedTo, String timeReference, Evidence evidence,
                        Strength strength, String modelConfidence, Set<Long> coinIds) {
        /** Same wording, same type, same passage: the same claim (e.g. from two overlapping chunks). */
        public String key() {
            return type + "|" + normalizeWording(text) + "|" + evidence.field() + "|" + evidence.start() + "|" + evidence.end();
        }
    }

    /** Three judgements, each with its own evidence; market evidence is null exactly when NONE_REPORTED. */
    public record Sentiment(long coinId, String tone, Evidence toneEvidence, Strength toneStrength, String market,
                            Evidence marketEvidence, Strength marketStrength, String implication, Evidence implicationEvidence,
                            Strength implicationStrength, int chunkIndex) {
        public boolean containsInstruction() {
            return toneEvidence.containsInstruction() || implicationEvidence.containsInstruction()
                || (marketEvidence != null && marketEvidence.containsInstruction());
        }
    }

    public record Decision(long coinId, String symbol, String decision, Evidence evidence) {}

    public record Rejection(String kind, int index, String reason, String item) {}

    public record Result(boolean schemaValid, int items, List<Claim> claims, List<Sentiment> sentiments, List<Decision> decisions,
                         List<Rejection> rejections) {}

    private final String title;
    private final String text;
    private final Map<String, Candidate> bySymbol = new HashMap<>();
    private final Normalized normTitle;
    private final List<Candidate> candidates;
    /** Non-null only for documents of the relevance rule's scope (REGULATOR): the tier of the whole document. */
    private final DocumentRelevance.Result relevance;

    /** A document of no particular source type: the relevance rule does not apply. */
    public ExtractionValidator(String title, String text, List<Candidate> candidates) {
        this(title, text, candidates, null);
    }

    /**
     * @param sourceType the document's source type. The relevance rule (S3) applies to REGULATOR documents only: every other
     *                   source already needs a coin candidate to be eligible, so its relevance is the matcher's business.
     */
    public ExtractionValidator(String title, String text, List<Candidate> candidates, String sourceType) {
        this.title = title == null ? "" : title;
        this.text = text == null ? "" : text;
        this.candidates = candidates;
        candidates.forEach(c -> bySymbol.put(c.symbol(), c));
        this.normTitle = Normalized.of(this.title);
        this.relevance = DocumentRelevance.appliesTo(sourceType)
            ? DocumentRelevance.assess(this.title, this.text, DocumentRelevance.links(candidates, this.title), false) : null;
    }

    /** The whole text as a single chunk. */
    public Result validate(JsonNode answer) {
        return validate(answer, new ChunkRef(0, 0, text.length()));
    }

    public Result validate(JsonNode answer, ChunkRef chunk) {
        Region region = new Region(chunk, text.substring(chunk.start(), chunk.end()));
        List<Rejection> rejections = new ArrayList<>();
        if (answer == null || !answer.isObject() || !answer.path("claims").isArray() || !answer.path("sentiment").isArray()
            || !answer.path("ambiguous_coins").isArray()) {
            rejections.add(new Rejection("answer", 0, "not an object with claims, sentiment and ambiguous_coins arrays", abbreviate(answer)));
            return new Result(false, 0, List.of(), List.of(), List.of(), rejections);
        }
        int items = answer.get("claims").size() + answer.get("sentiment").size() + answer.get("ambiguous_coins").size();

        // Decisions first: a validated CONFIRM makes that ambiguous coin usable by claims and sentiment in this answer.
        List<Decision> decisions = new ArrayList<>();
        Set<Long> confirmed = new HashSet<>();
        Set<Long> decided = new HashSet<>();
        int i = 0;
        for (JsonNode d : answer.get("ambiguous_coins")) {
            String reason = null;
            Candidate c = bySymbol.get(str(d, "coin"));
            String decision = str(d, "decision");
            Evidence ev = null;
            if (c == null || c.linked()) reason = "coin is not an ambiguous candidate of this document";
            else if (!DECISIONS.contains(decision)) reason = "unknown decision";
            else if (!decided.add(c.coinId())) reason = "duplicate decision for the coin";
            else if ((ev = locate(str(d, "evidence"), region)) == null) reason = evidenceProblem(str(d, "evidence"));
            else if (decision.equals("CONFIRM") && (c.ambiguousSpan() == null || !ev.text().contains(c.ambiguousSpan()))) {
                reason = "CONFIRM evidence does not contain the ambiguous mention '" + c.ambiguousSpan() + "'";
            }
            if (reason != null) rejections.add(new Rejection("ambiguous_coin", i, reason, abbreviate(d)));
            else {
                decisions.add(new Decision(c.coinId(), c.symbol(), decision, ev));
                if (decision.equals("CONFIRM")) confirmed.add(c.coinId());
            }
            i++;
        }

        // Document relevance (REGULATOR only): a validated CONFIRM of an ambiguous coin is itself a signal.
        DocumentRelevance.Result rel = relevance;
        if (rel != null && rel.tier() == DocumentRelevance.Tier.NONE && !confirmed.isEmpty()) {
            rel = DocumentRelevance.assess(title, text, DocumentRelevance.links(candidates, title), true);
        }
        boolean irrelevant = rel != null && rel.tier() == DocumentRelevance.Tier.NONE;
        if (rel != null && rel.tier() != DocumentRelevance.Tier.CRYPTO) {
            rejections.add(new Rejection(KIND_RELEVANCE_NOTE, 0, "document relevance " + rel.tier() + ": " + String.join("; ", rel.reasons()), null));
        }

        List<Claim> claims = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        i = 0;
        for (JsonNode n : answer.get("claims")) {
            Claim claim = claim(n, i, region, confirmed, rejections);
            if (claim != null && irrelevant) {
                rejections.add(new Rejection(KIND_CLAIM_RELEVANCE, i, DocumentRelevance.NONE_REASON, abbreviate(n)));
            } else if (claim != null) {
                if (claims.size() >= MAX_CLAIMS) rejections.add(new Rejection("claim", i, "more than " + MAX_CLAIMS + " claims", abbreviate(n)));
                else if (!seen.add(claim.key())) rejections.add(new Rejection("claim", i, "duplicate of an earlier claim", abbreviate(n)));
                else claims.add(claim);
            }
            i++;
        }

        List<Sentiment> sentiments = new ArrayList<>();
        Set<Long> sentimentCoins = new HashSet<>();
        i = 0;
        for (JsonNode s : answer.get("sentiment")) {
            Object result = sentiment(s, region, confirmed, sentimentCoins);
            if (result instanceof Sentiment ok && irrelevant) rejections.add(new Rejection(KIND_SENTIMENT_RELEVANCE, i, DocumentRelevance.NONE_REASON, abbreviate(s)));
            else if (result instanceof Sentiment ok) sentiments.add(ok);
            else rejections.add(new Rejection("sentiment", i, (String) result, abbreviate(s)));
            i++;
        }
        return new Result(true, items, claims, sentiments, decisions, rejections);
    }

    /** A valid {@link Sentiment}, or the reason it is rejected. Each dimension's evidence is checked on its own. */
    private Object sentiment(JsonNode s, Region region, Set<Long> confirmed, Set<Long> coinsSeen) {
        Candidate c = bySymbol.get(str(s, "coin"));
        String tone = str(s, "article_tone"), market = str(s, "market_sentiment_reported"), implication = str(s, "implication");
        if (c == null || !(c.linked() || confirmed.contains(c.coinId()))) return "coin is not a linked or confirmed candidate";
        if (!TONES.contains(tone) || !MARKET.contains(market) || !IMPLICATIONS.contains(implication)) return "unknown sentiment label";
        if (coinsSeen.contains(c.coinId())) return "duplicate sentiment for the coin";
        Evidence toneEv = locate(str(s, "tone_evidence"), region);
        if (toneEv == null) return "tone_evidence: " + evidenceProblem(str(s, "tone_evidence"));
        Evidence implicationEv = locate(str(s, "implication_evidence"), region);
        if (implicationEv == null) return "implication_evidence: " + evidenceProblem(str(s, "implication_evidence"));
        String marketRaw = str(s, "market_evidence");
        Evidence marketEv = null;
        if (market.equals("NONE_REPORTED")) {
            if (marketRaw != null && !marketRaw.isBlank()) return "market_evidence must be null when NONE_REPORTED";
        } else if ((marketEv = locate(marketRaw, region)) == null) {
            return "market_evidence: " + evidenceProblem(marketRaw);
        }
        coinsSeen.add(c.coinId());
        List<Candidate> coin = List.of(c);
        return new Sentiment(c.coinId(), tone, toneEv, passageStrength(toneEv, coin), market, marketEv,
            marketEv == null ? null : passageStrength(marketEv, coin), implication, implicationEv, passageStrength(implicationEv, coin),
            region.chunk().index());
    }

    private static Strength passageStrength(Evidence ev, List<Candidate> coins) {
        return !ev.containsInstruction() && mentions(ev.text(), coins) ? Strength.STRONG : Strength.WEAK;
    }

    private Claim claim(JsonNode n, int i, Region region, Set<Long> confirmed, List<Rejection> rejections) {
        String text = str(n, "text");
        String type = str(n, "type");
        String category = str(n, "category");
        String evidenceRaw = str(n, "evidence");
        String reason = null;
        Evidence ev = null;
        if (text == null || text.isBlank()) reason = "empty claim text";
        else if (text.length() > MAX_CLAIM_CHARS) reason = "claim text longer than " + MAX_CLAIM_CHARS + " characters";
        else if (!TYPES.contains(type)) reason = "unknown claim type";
        else if (!CATEGORIES.contains(category)) reason = "unknown category";
        else if ((ev = locate(evidenceRaw, region)) == null) reason = evidenceProblem(evidenceRaw);
        if (reason == null) {
            Set<String> missing = numbers(text);
            missing.removeAll(numbers(ev.text()));
            if (!missing.isEmpty()) reason = "number " + missing.iterator().next() + " not in evidence";
        }
        // Coins: only candidates; ambiguous ones only when confirmed above. Others are dropped from the claim, not invented.
        Set<Long> coinIds = new LinkedHashSet<>();
        List<Candidate> coins = new ArrayList<>();
        if (reason == null && n.path("coins").isArray()) {
            for (JsonNode s : n.get("coins")) {
                Candidate c = bySymbol.get(s.asText());
                if (c != null && (c.linked() || confirmed.contains(c.coinId()))) {
                    if (coinIds.add(c.coinId())) coins.add(c);
                } else {
                    rejections.add(new Rejection("claim_coin", i, "coin '" + s.asText() + "' is not a linked or confirmed candidate; dropped", null));
                }
            }
        }
        double overlap = 0;
        if (reason == null) {
            overlap = overlap(text, ev.text(), coins);
            if (overlap < 0) reason = "claim has no content words";
            else if (overlap < MIN_OVERLAP) reason = "claim strays from its evidence (" + Math.round(overlap * 100) + "% of its words appear in it)";
        }
        if (reason != null) {
            rejections.add(new Rejection("claim", i, reason, abbreviate(n)));
            return null;
        }
        // Names and times must come from the document; an invented one is removed, keeping the supported claim.
        String attributedTo = str(n, "attributed_to");
        if (attributedTo != null && !attributedTo.isBlank() && !appears(attributedTo)) {
            rejections.add(new Rejection("claim_field", i, "attributed_to '" + attributedTo + "' not in document; removed", null));
            attributedTo = null;
        }
        String time = str(n, "time_reference");
        if (time != null && !time.isBlank() && !Normalized.of(ev.text()).text().toLowerCase(Locale.ROOT)
            .contains(Normalized.of(time).text().toLowerCase(Locale.ROOT))) {
            rejections.add(new Rejection("claim_field", i, "time_reference '" + time + "' not in evidence; removed", null));
            time = null;
        }
        Strength strength;
        if (ev.containsInstruction()) strength = Strength.WEAK;
        else if (!coins.isEmpty() && !mentions(ev.text(), coins)) strength = Strength.WEAK;
        else if (!coins.isEmpty() && overlap >= STRONG_OVERLAP) strength = Strength.STRONG;
        else strength = Strength.SUPPORTED;
        String confidence = CONFIDENCE.contains(str(n, "model_confidence")) ? str(n, "model_confidence") : null;
        return new Claim(text.strip(), type, category, blankToNull(attributedTo), blankToNull(time), ev, strength, confidence, coinIds);
    }

    // ------------------------------------------------------------------ evidence

    /** The chunk one answer was given: its source text, normalised for exact matching and (lazily) for S1 repairs. */
    private static final class Region {
        private final ChunkRef chunk;
        private final String source;
        private final Normalized text;
        private Normalized typography;

        Region(ChunkRef chunk, String source) {
            this.chunk = chunk;
            this.source = source;
            this.text = Normalized.of(source);
        }

        ChunkRef chunk() {
            return chunk;
        }

        Normalized text() {
            return text;
        }

        Normalized typography() {
            if (typography == null) typography = Normalized.ofTypography(source);
            return typography;
        }
    }

    private Normalized typoTitle;

    /** Whole-document lookup (title, then the full text as one chunk). */
    Evidence locate(String evidence) {
        return locate(evidence, new Region(new ChunkRef(0, 0, text.length()), text));
    }

    /**
     * Where the evidence is, verbatim (whitespace and quote style aside): the title (shown with every chunk), else the
     * chunk the model saw, never elsewhere in the document. Offsets are converted to the original document. Null if absent.
     * If that exact search fails, the narrow, ordered repairs of {@link #repaired} are tried; they never loosen the search
     * to anything but one contiguous passage of the title or chunk.
     */
    private Evidence locate(String evidence, Region region) {
        if (evidence == null) return null;
        String e = Normalized.of(evidence).text().strip();
        if (e.length() < MIN_EVIDENCE_CHARS || evidence.length() > MAX_EVIDENCE_CHARS) return null;
        int at = normTitle.text().indexOf(e);
        if (at >= 0) return evidence("TITLE", title, normTitle, at, e.length(), 0, region.chunk().index(), MATCH_EXACT);
        at = region.text().text().indexOf(e);
        if (at >= 0) return evidence("TEXT", text, region.text(), at, e.length(), region.chunk().start(), region.chunk().index(), MATCH_EXACT);
        return repaired(evidence, region);
    }

    /**
     * S1. Both the document and the evidence get the typography table (dash family to '-', the ellipsis character to
     * "...", invisible formatting characters removed, prime and modifier apostrophes to "'", any Unicode space to one
     * space). Then, fewest repairs first and each at most once, in the order Q, P, C:
     * Q removes one pair of wrapping quotation marks; P removes one trailing {@code . , ; :} (not after "..");
     * C flips the case of the first letter. Each variant is searched as an exact substring, title first, then the chunk.
     * Not supported, and still rejected: other case differences, NFKC, elided or joined passages, reordered or
     * paraphrased words, a leading or trailing "...", hyphenation across line breaks.
     */
    private Evidence repaired(String evidence, Region region) {
        if (typoTitle == null) typoTitle = Normalized.ofTypography(title);
        String base = Normalized.ofTypography(evidence).text().strip();
        for (int mask : new int[]{0, 1, 2, 4, 3, 5, 6, 7}) {
            String v = base;
            StringBuilder rules = new StringBuilder("NORMALIZED:U");
            boolean ok = true;
            if ((mask & 1) != 0) {
                char q = v.length() >= 2 ? v.charAt(0) : 0;
                if ((q == '"' || q == '\'') && v.charAt(v.length() - 1) == q) v = v.substring(1, v.length() - 1).strip();
                else ok = false;
                rules.append("+Q");
            }
            if (ok && (mask & 2) != 0) {
                if (!v.isEmpty() && ".,;:".indexOf(v.charAt(v.length() - 1)) >= 0 && !v.endsWith("..")) v = v.substring(0, v.length() - 1).strip();
                else ok = false;
                rules.append("+P");
            }
            if (ok && (mask & 4) != 0) {
                char f = v.isEmpty() ? 0 : v.charAt(0);
                char flipped = Character.isUpperCase(f) ? Character.toLowerCase(f) : Character.isLowerCase(f) ? Character.toUpperCase(f) : f;
                if (flipped != f) v = flipped + v.substring(1);
                else ok = false;
                rules.append("+C");
            }
            if (!ok || v.length() < MIN_EVIDENCE_CHARS || v.chars().filter(Character::isLetterOrDigit).count() < MIN_REPAIRED_ALNUM) continue;
            Evidence hit = find(v, "TITLE", title, typoTitle, 0, region.chunk().index(), rules.toString());
            if (hit == null) hit = find(v, "TEXT", text, region.typography(), region.chunk().start(), region.chunk().index(), rules.toString());
            if (hit != null) return hit;
        }
        return null;
    }

    /** The first occurrence of {@code v} in {@code n}, unless it starts or ends inside one character's expansion (the ellipsis). */
    private static Evidence find(String v, String field, String original, Normalized n, int offset, int chunk, String match) {
        int at = n.text().indexOf(v);
        while (at >= 0) {
            int end = at + v.length();
            boolean splitsStart = at > 0 && n.map()[at] == n.map()[at - 1];
            boolean splitsEnd = end < n.text().length() && n.map()[end] == n.map()[end - 1];
            if (!splitsStart && !splitsEnd) return evidence(field, original, n, at, v.length(), offset, chunk, match);
            at = n.text().indexOf(v, at + 1);
        }
        return null;
    }

    private static Evidence evidence(String field, String original, Normalized n, int at, int length, int offset, int chunk, String match) {
        int start = offset + n.map()[at];
        int end = offset + n.map()[at + length - 1] + 1;
        String passage = original.substring(start, end);
        return new Evidence(field, start, end, passage, chunk, containsInstruction(passage), match);
    }

    static boolean containsInstruction(String passage) {
        return INSTRUCTION.matcher(passage).find() || ROLE_LINE.matcher(passage).find();
    }

    private String evidenceProblem(String evidence) {
        if (evidence == null || evidence.isBlank()) return "missing evidence";
        if (evidence.length() > MAX_EVIDENCE_CHARS) return "evidence longer than " + MAX_EVIDENCE_CHARS + " characters";
        if (Normalized.of(evidence).text().strip().length() < MIN_EVIDENCE_CHARS) return "evidence too short";
        return "evidence not found in the title or in the chunk the model was given";
    }

    private boolean appears(String phrase) {
        String p = Normalized.of(phrase).text().strip().toLowerCase(Locale.ROOT);
        return normTitle.text().toLowerCase(Locale.ROOT).contains(p) || Normalized.of(text).text().toLowerCase(Locale.ROOT).contains(p);
    }

    /** Whitespace collapsed and curly quotes straightened, with each normalised character's position in the original. */
    record Normalized(String text, int[] map) {
        /**
         * The S1 typography table: as {@link #of}, plus the dash family to '-', the ellipsis character to "..." (all three
         * map back to it), invisible formatting characters removed, prime and modifier apostrophes to "'", and any Unicode
         * space to one space. Not NFKC: "10\u00B2" must not become "102".
         */
        static Normalized ofTypography(String s) {
            StringBuilder sb = new StringBuilder(s.length() + 8);
            int[] map = new int[3 * s.length() + 1];
            boolean space = false;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (INVISIBLE.indexOf(c) >= 0) continue;
                if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                    if (space) continue;
                    space = true;
                    map[sb.length()] = i;
                    sb.append(' ');
                    continue;
                }
                space = false;
                if (c == '\u2026') {
                    for (int k = 0; k < 3; k++) {
                        map[sb.length()] = i;
                        sb.append('.');
                    }
                    continue;
                }
                if (DASHES.indexOf(c) >= 0) c = '-';
                else if (c == '\u2018' || c == '\u2019' || c == '\u201A' || c == '\u201B' || c == '\u2032' || c == '\u02BC') c = '\'';
                else if (c == '\u201C' || c == '\u201D' || c == '\u201E' || c == '\u201F') c = '"';
                map[sb.length()] = i;
                sb.append(c);
            }
            return new Normalized(sb.toString(), map);
        }

        static Normalized of(String s) {
            StringBuilder sb = new StringBuilder(s.length());
            int[] map = new int[s.length() + 1];
            boolean space = false;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (Character.isWhitespace(c) || c == ' ') {
                    if (space) continue;
                    space = true;
                    c = ' ';
                } else {
                    space = false;
                    if (c == '‘' || c == '’' || c == '‚' || c == '‛') c = '\'';
                    else if (c == '“' || c == '”' || c == '„' || c == '‟') c = '"';
                }
                map[sb.length()] = i;
                sb.append(c);
            }
            return new Normalized(sb.toString(), map);
        }
    }

    // ------------------------------------------------------------------ word-level checks

    /**
     * Lower case, single spaces, no sentence-ending punctuation: two claims with this equal say the same thing. Only
     * {@code . ! ? ; : ,} are dropped: "5%" and "5" are different claims.
     */
    static String normalizeWording(String s) {
        return Normalized.of(s).text().strip().toLowerCase(Locale.ROOT).replaceAll("[\\s.!?;:,]+$", "");
    }

    static Set<String> numbers(String s) {
        Set<String> out = new HashSet<>();
        Matcher m = NUMBER.matcher(s);
        while (m.find()) out.add(m.group().replace(",", ""));
        return out;
    }

    /** Share of the claim's content words found in the evidence (coin names and symbols exempt); -1 if it has none. */
    static double overlap(String claim, String evidence, List<Candidate> coins) {
        Set<String> exempt = new HashSet<>();
        for (Candidate c : coins) {
            exempt.addAll(words(c.symbol()));
            exempt.addAll(words(c.name()));
        }
        Set<String> evidenceWords = words(evidence);
        int total = 0, found = 0;
        for (String w : words(claim)) {
            if (w.length() < 3 || STOP.contains(w) || exempt.contains(w)) continue;
            total++;
            if (evidenceWords.contains(w)) found++;
        }
        return total == 0 ? -1 : (double) found / total;
    }

    /** Lower-case words, with a plural "s" dropped so "withdrawal" and "withdrawals" compare equal. */
    static Set<String> words(String s) {
        Set<String> out = new HashSet<>();
        if (s == null) return out;
        Matcher m = WORD.matcher(s.toLowerCase(Locale.ROOT));
        while (m.find()) {
            String w = m.group();
            out.add(w.length() > 3 && w.endsWith("s") && !w.endsWith("ss") ? w.substring(0, w.length() - 1) : w);
        }
        return out;
    }

    /** The evidence names one of the coins: its symbol as a capitalised word, its cashtag, or its name. */
    static boolean mentions(String evidence, List<Candidate> coins) {
        for (Candidate c : coins) {
            if (Pattern.compile("(?<![\\p{L}\\p{N}])\\$?" + Pattern.quote(c.symbol()) + "(?![\\p{L}\\p{N}])").matcher(evidence).find()) return true;
            if (c.name() != null && Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(c.name()) + "(?![\\p{L}\\p{N}])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(evidence).find()) return true;
        }
        return false;
    }

    private static String str(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() || !v.isValueNode() ? null : v.asText();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static String abbreviate(JsonNode n) {
        String s = String.valueOf(n);
        return s.length() > 500 ? s.substring(0, 500) + "…" : s;
    }
}
