package com.zenith.research;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic text similarity for deduplication and event clustering (docs/PHASE3_DESIGN.md §6): a 64-bit SimHash
 * for near-duplicate text, and title-token Jaccard for "same story, different words". No model, no dependency.
 */
public final class TextFingerprint {

    /** Hamming distance at or below which two documents from different publishers are the same text. */
    public static final int NEAR_DUPLICATE_BITS = 3;
    /** Title-token Jaccard at or above which two documents sharing a coin are the same story. */
    public static final double SAME_STORY_JACCARD = 0.4;
    static final int SIMHASH_TEXT_CHARS = 600;

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final Set<String> STOP = Set.of("a", "an", "and", "are", "as", "at", "be", "by", "for", "from", "has", "have",
        "in", "into", "is", "it", "its", "of", "on", "or", "over", "says", "say", "that", "the", "their", "this", "to", "up",
        "was", "were", "will", "with", "after", "amid", "new", "now", "just", "how", "why", "what", "here", "s");

    private TextFingerprint() {}

    static List<String> words(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        Matcher m = WORD.matcher(s.toLowerCase(Locale.ROOT));
        while (m.find()) out.add(m.group());
        return out;
    }

    /** SimHash over word unigrams and bigrams of the title plus the first {@value #SIMHASH_TEXT_CHARS} characters of text. */
    public static long simhash(String title, String text) {
        String body = text == null ? "" : text.substring(0, Math.min(text.length(), SIMHASH_TEXT_CHARS));
        List<String> w = words((title == null ? "" : title) + " " + body);
        int[] v = new int[64];
        for (int i = 0; i < w.size(); i++) {
            add(v, fnv1a64(w.get(i)));
            if (i + 1 < w.size()) add(v, fnv1a64(w.get(i) + " " + w.get(i + 1)));
        }
        long h = 0;
        for (int b = 0; b < 64; b++) if (v[b] > 0) h |= 1L << b;
        return h;
    }

    private static void add(int[] v, long hash) {
        for (int b = 0; b < 64; b++) v[b] += ((hash >>> b) & 1) == 1 ? 1 : -1;
    }

    static long fnv1a64(String s) {
        long h = 0xcbf29ce484222325L;
        for (byte x : s.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            h ^= x & 0xff;
            h *= 0x100000001b3L;
        }
        return h;
    }

    public static int distance(long a, long b) {
        return Long.bitCount(a ^ b);
    }

    /** Distinct meaningful title tokens: lower-case words of 2+ characters and all numbers, stop-words removed. */
    public static Set<String> titleTokens(String title) {
        Set<String> out = new LinkedHashSet<>();
        for (String w : words(title)) if ((w.length() >= 2 || Character.isDigit(w.charAt(0))) && !STOP.contains(w)) out.add(w);
        return out;
    }

    public static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        Set<String> inter = new HashSet<>(a);
        inter.retainAll(b);
        return (double) inter.size() / (a.size() + b.size() - inter.size());
    }
}
