package com.zenith.research;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * One URL per article, whatever feed or campaign it arrived through: lower-case scheme and host, no {@code www.}, no
 * default port, no tracking parameters, remaining parameters sorted, no trailing slash. Rules that could merge distinct
 * pages are deliberately absent: AMP paths and {@code ref}/{@code amp} parameters are kept (they can be real path segments
 * or git refs), route fragments ({@code #/...}, {@code #!...}) are kept, and links to a bare site root are rejected.
 */
public final class UrlCanonicalizer {

    private static final Set<String> TRACKING = Set.of("fbclid", "gclid", "dclid", "msclkid", "mc_cid", "mc_eid", "ref_src",
        "_ga", "igshid", "cmpid", "ncid", "taid");

    private UrlCanonicalizer() {}

    /** Resolves {@code link} against {@code base} (feed URL) and canonicalises it. Throws for non-http(s) or malformed URLs. */
    public static String canonical(String link, String base) {
        URI u;
        try {
            u = base == null ? new URI(link.trim()) : new URI(base).resolve(link.trim());
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw new IllegalArgumentException("Malformed URL: " + UrlRedaction.redact(link), e);
        }
        String scheme = u.getScheme() == null ? null : u.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme) || u.getHost() == null) {
            throw new IllegalArgumentException("Not an http(s) URL: " + UrlRedaction.redact(link));
        }
        String host = u.getHost().toLowerCase(Locale.ROOT);
        if (host.startsWith("www.")) host = host.substring(4);
        int port = u.getPort();
        boolean defaultPort = port == -1 || port == 80 && "http".equals(scheme) || port == 443 && "https".equals(scheme);

        String path = u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath();
        if (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);

        List<String> params = new ArrayList<>();
        if (u.getRawQuery() != null) {
            for (String p : u.getRawQuery().split("&")) {
                if (p.isEmpty()) continue;
                String key = p.split("=", 2)[0].toLowerCase(Locale.ROOT);
                if (key.startsWith("utm_") || TRACKING.contains(key)) continue;
                params.add(p);
            }
        }
        Collections.sort(params);
        // A route fragment addresses a different page in single-page sites; any other fragment is an in-page anchor.
        String fragment = u.getRawFragment();
        String route = fragment != null && (fragment.startsWith("/") || fragment.startsWith("!")) ? "#" + fragment : "";
        if (path.equals("/") && params.isEmpty() && route.isEmpty()) {
            throw new IllegalArgumentException("Links to the site root, not to an article: " + UrlRedaction.redact(link));
        }
        // Scheme is folded to https: the same article is often linked over both.
        return "https://" + host + (defaultPort ? "" : ":" + port) + path + (params.isEmpty() ? "" : "?" + String.join("&", params)) + route;
    }

    public static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
