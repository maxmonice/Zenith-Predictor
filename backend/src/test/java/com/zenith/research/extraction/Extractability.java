package com.zenith.research.extraction;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * REPORT ONLY (test sources): whether a text holds enough running prose to extract claims from. It is a different
 * question from document relevance and gates nothing. The threshold is a placeholder validated on one positive example
 * (doc 9, a bot commit trailer) and wrongly flags short teasers that do carry gold claims (docs 17, 37, 50).
 */
final class Extractability {

    static final int MIN_WORDS = 15;

    private Extractability() {}

    /** Words are runs of three or more letters in the text (the title is not counted: it is shown with every chunk). */
    static boolean sufficientContent(String text) {
        Matcher m = Pattern.compile("\\p{L}{3,}").matcher(text == null ? "" : text);
        int n = 0;
        while (m.find()) n++;
        return n >= MIN_WORDS;
    }
}
