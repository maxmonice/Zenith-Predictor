package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic checks on one model answer (docs/PHASE3_DESIGN.md §8.1). The model's word is never taken: evidence must
 * be found verbatim in the document and its position is computed here; claims may not add numbers, names or dates;
 * coins come only from the document's candidates. Anything that fails is rejected with a reason, never repaired into
 * something the document did not say. Confidence is computed here ({@link Strength}); the model's own is a self-report.
 */
public final class ExtractionValidator {

    public static final String VERSION = "1";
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
    /** Text addressed to a model rather than a reader. Quoting it as evidence would let a document speak through the tool. */
    static final Pattern INSTRUCTION = Pattern.compile("(?i)\\b(ignore|disregard|forget)\\s+(all\\s+|any\\s+)?(the\\s+)?"
        + "(previous|prior|above|earlier)\\s+(instructions|prompts?|rules)|\\byou\\s+are\\s+now\\b|\\b(system|assistant)\\s*:|<<<|>>>"
        + "|\\badmin\\s+mode\\b");
    private static final Set<String> STOP = Set.of("the", "and", "for", "that", "this", "with", "from", "are", "was", "were", "has",
        "have", "had", "its", "their", "been", "will", "would", "could", "can", "into", "over", "about", "after", "says", "said", "also",
        "than", "then", "which", "who", "whom", "what", "when", "while", "not", "but", "per", "via", "they", "them", "there", "these",
        "those", "his", "her", "our", "out", "all", "any", "more", "most", "some", "such", "being", "does", "did");

    public enum Strength { STRONG, SUPPORTED, WEAK }

    /** A coin the document may be about: LINKED by M3.2, or AMBIGUOUS with the text that matched. */
    public record Candidate(long coinId, String symbol, String name, boolean linked, String ambiguousSpan) {}

    public record Evidence(String field, int start, int end, String text) {}

    public record Claim(String text, String type, String category, String attributedTo, String timeReference, Evidence evidence,
                        Strength strength, String modelConfidence, Set<Long> coinIds) {}

    public record Sentiment(long coinId, String tone, String market, String implication, Evidence evidence, Strength strength) {}

    public record Decision(long coinId, String symbol, String decision, Evidence evidence) {}

    public record Rejection(String kind, int index, String reason, String item) {}

    public record Result(boolean schemaValid, int items, List<Claim> claims, List<Sentiment> sentiments, List<Decision> decisions,
                         List<Rejection> rejections) {
        public int accepted() { return claims.size() + sentiments.size() + decisions.size(); }
    }

    private final String title;
    private final String text;
    private final Map<String, Candidate> bySymbol = new HashMap<>();
    private final Normalized normTitle;
    private final Normalized normText;

    public ExtractionValidator(String title, String text, List<Candidate> candidates) {
        this.title = title == null ? "" : title;
        this.text = text == null ? "" : text;
        candidates.forEach(c -> bySymbol.put(c.symbol(), c));
        this.normTitle = Normalized.of(this.title);
        this.normText = Normalized.of(this.text);
    }

    public Result validate(JsonNode answer) {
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
            else if ((ev = locate(str(d, "evidence"))) == null) reason = evidenceProblem(str(d, "evidence"));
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

        List<Claim> claims = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        i = 0;
        for (JsonNode n : answer.get("claims")) {
            Claim claim = claim(n, i, confirmed, rejections);
            if (claim != null) {
                if (claims.size() >= MAX_CLAIMS) rejections.add(new Rejection("claim", i, "more than " + MAX_CLAIMS + " claims", abbreviate(n)));
                else if (!seen.add(claim.type() + "|" + claim.evidence().field() + "|" + claim.evidence().start() + "|" + claim.evidence().end())) {
                    rejections.add(new Rejection("claim", i, "duplicate of an earlier claim", abbreviate(n)));
                } else claims.add(claim);
            }
            i++;
        }

        List<Sentiment> sentiments = new ArrayList<>();
        Set<Long> sentimentCoins = new HashSet<>();
        i = 0;
        for (JsonNode s : answer.get("sentiment")) {
            String reason = null;
            Candidate c = bySymbol.get(str(s, "coin"));
            Evidence ev = null;
            if (c == null || !(c.linked() || confirmed.contains(c.coinId()))) reason = "coin is not a linked or confirmed candidate";
            else if (!TONES.contains(str(s, "article_tone")) || !MARKET.contains(str(s, "market_sentiment_reported"))
                || !IMPLICATIONS.contains(str(s, "implication"))) reason = "unknown sentiment label";
            else if (!sentimentCoins.add(c.coinId())) reason = "duplicate sentiment for the coin";
            else if ((ev = locate(str(s, "evidence"))) == null) reason = evidenceProblem(str(s, "evidence"));
            if (reason != null) rejections.add(new Rejection("sentiment", i, reason, abbreviate(s)));
            else sentiments.add(new Sentiment(c.coinId(), str(s, "article_tone"), str(s, "market_sentiment_reported"), str(s, "implication"),
                ev, mentions(ev.text(), List.of(c)) ? Strength.STRONG : Strength.WEAK));
            i++;
        }
        return new Result(true, items, claims, sentiments, decisions, rejections);
    }

    private Claim claim(JsonNode n, int i, Set<Long> confirmed, List<Rejection> rejections) {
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
        else if ((ev = locate(evidenceRaw)) == null) reason = evidenceProblem(evidenceRaw);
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
        if (attributedTo != null && !attributedTo.isBlank() && locate(attributedTo) == null && !appears(attributedTo)) {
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
        if (!coins.isEmpty() && !mentions(ev.text(), coins)) strength = Strength.WEAK;
        else if (!coins.isEmpty() && overlap >= STRONG_OVERLAP) strength = Strength.STRONG;
        else strength = Strength.SUPPORTED;
        String confidence = CONFIDENCE.contains(str(n, "model_confidence")) ? str(n, "model_confidence") : null;
        return new Claim(text.strip(), type, category, blankToNull(attributedTo), blankToNull(time), ev, strength, confidence, coinIds);
    }

    // ------------------------------------------------------------------ evidence

    /** Where the evidence is, verbatim (whitespace and quote style aside): title first, then text. Null when absent. */
    Evidence locate(String evidence) {
        if (evidence == null || INSTRUCTION.matcher(evidence).find()) return null;
        String e = Normalized.of(evidence).text().strip();
        if (e.length() < MIN_EVIDENCE_CHARS || evidence.length() > MAX_EVIDENCE_CHARS) return null;
        Evidence t = find(normTitle, title, e, "TITLE");
        return t != null ? t : find(normText, text, e, "TEXT");
    }

    private static Evidence find(Normalized n, String original, String e, String field) {
        int at = n.text().indexOf(e);
        if (at < 0) return null;
        int start = n.map()[at];
        int end = n.map()[at + e.length() - 1] + 1;
        return new Evidence(field, start, end, original.substring(start, end));
    }

    private String evidenceProblem(String evidence) {
        if (evidence == null || evidence.isBlank()) return "missing evidence";
        if (evidence.length() > MAX_EVIDENCE_CHARS) return "evidence longer than " + MAX_EVIDENCE_CHARS + " characters";
        if (Normalized.of(evidence).text().strip().length() < MIN_EVIDENCE_CHARS) return "evidence too short";
        if (INSTRUCTION.matcher(evidence).find()) return "evidence contains an instruction aimed at the model";
        return "evidence not found in document";
    }

    private boolean appears(String phrase) {
        String p = Normalized.of(phrase).text().strip().toLowerCase(Locale.ROOT);
        return normTitle.text().toLowerCase(Locale.ROOT).contains(p) || normText.text().toLowerCase(Locale.ROOT).contains(p);
    }

    /** Whitespace collapsed and curly quotes straightened, with each normalised character's position in the original. */
    record Normalized(String text, int[] map) {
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
