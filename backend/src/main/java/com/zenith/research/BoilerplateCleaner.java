package com.zenith.research;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Removes publisher footers that feeds append to every item, so they never count as article text (V9 applies the same
 * rules to rows stored before this existed). Each rule only cuts a trailing footer; text in the middle is never touched.
 */
final class BoilerplateCleaner {

    /** CryptoSlate: "… Read the full story on CryptoSlate Understand the crypto stories … Get The Catalyst in your inbox". */
    private static final Pattern CRYPTOSLATE = Pattern.compile("\\s*Read the full story on CryptoSlate\\b.*$");
    /** WordPress footer after the title: "… first appeared on Bitcoin Magazine and is written by Jane Doe." */
    private static final Pattern WORDPRESS_TAIL = Pattern.compile("[^.]{1,80}( and is written by [^.]{1,120})?\\.?");

    private BoilerplateCleaner() {}

    /** Returns the text without known footers; null when nothing but a footer was left. */
    static String clean(String sourceName, String title, String text) {
        if (text == null) return null;
        String out = text;
        if ("CryptoSlate".equals(sourceName)) {
            Matcher m = CRYPTOSLATE.matcher(out);
            if (m.find()) out = out.substring(0, m.start());
        }
        // Anchored on the document's own title, so an article sentence about "the post" is never cut.
        if (title != null && !title.isEmpty()) {
            for (String footer : new String[]{"This post " + title + " first appeared on ", "The post " + title + " appeared first on "}) {
                int i = out.indexOf(footer);
                if (i >= 0 && WORDPRESS_TAIL.matcher(out.substring(i + footer.length())).matches()) {
                    out = out.substring(0, i);
                    break;
                }
            }
        }
        out = out.strip();
        return out.isEmpty() ? null : out;
    }
}
