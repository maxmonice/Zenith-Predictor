package com.zenith.research;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Makes URLs safe for logs, stored errors and API messages: scheme, host, port and path stay; userinfo, query and fragment go. */
public final class UrlRedaction {

    private UrlRedaction() {}

    private static final Pattern URL_IN_TEXT = Pattern.compile("[A-Za-z][A-Za-z0-9+.-]*://[^\\s\"'<>]+");

    /** Pure string work (never throws, never resolves): safe on malformed input; null stays "null". */
    public static String redact(String url) {
        if (url == null) return "null";
        String s = url;
        int cut = indexOfAny(s, '#', '?'); // the first of the two ends the path; a '?' after '#' is fragment text
        if (cut >= 0) s = s.substring(0, cut);
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            int authEnd = s.indexOf('/', scheme + 3);
            if (authEnd < 0) authEnd = s.length();
            int at = s.lastIndexOf('@', authEnd - 1);
            if (at > scheme + 2) s = s.substring(0, scheme + 3) + s.substring(at + 1);
        }
        return s;
    }

    /** {@link #redact} for every URL inside free text such as an exception message. */
    public static String redactIn(String text) {
        if (text == null) return null;
        Matcher m = URL_IN_TEXT.matcher(text);
        return m.replaceAll(r -> Matcher.quoteReplacement(redact(r.group())));
    }

    private static int indexOfAny(String s, char a, char b) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == a || s.charAt(i) == b) return i;
        return -1;
    }
}
