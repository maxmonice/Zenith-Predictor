package com.zenith.research;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The single fail-closed feed-address check, used when a feed is added, when it is fetched and on every redirect hop.
 * Messages are safe to show to clients. The string that is checked is the string that is fetched (no trimming here).
 */
public final class FeedUrlGuard {

    private FeedUrlGuard() {}

    /** The host did not resolve. Tolerated at add time, a failure at fetch time. */
    public static final class Unresolvable extends IllegalArgumentException {
        Unresolvable() { super("Feed URL host does not resolve"); }
    }

    /** A validated URL: every address the host resolved to passed (or the host is allowlisted / the bypass flag is set). */
    public record Checked(URI uri, int port, InetAddress[] addresses) {}

    private static final Pattern DOTTED = Pattern.compile("(?:(?:0|[1-9][0-9]{0,2})[.]){3}(?:0|[1-9][0-9]{0,2})");
    private static final Pattern NUMERIC_LOOKING = Pattern.compile(".*[.](?:[0-9]+|0[xX][0-9a-fA-F]*)|(?:[0-9]+|0[xX][0-9a-fA-F]*)");

    static Function<String, InetAddress[]> systemResolver() {
        return host -> {
            try {
                return InetAddress.getAllByName(host);
            } catch (UnknownHostException e) {
                return null;
            }
        };
    }

    /** Add-time check with the system resolver and no allowlist. */
    public static void check(String url) {
        check(url, FeedHostPolicy.none());
    }

    /** Add-time check: unresolvable hosts are allowed (they cannot be fetched; the fetch fails closed). */
    public static void check(String url, FeedHostPolicy policy) {
        try {
            validate(url, policy, systemResolver(), FeedUrlGuard::blocked);
        } catch (Unresolvable ignored) {
            // allowed at add time
        }
    }

    /** resolver returns null when the host does not resolve (allowed at add time). */
    static void check(String url, Function<String, InetAddress[]> resolver) {
        try {
            validate(url, FeedHostPolicy.none(), resolver, FeedUrlGuard::blocked);
        } catch (Unresolvable ignored) {
            // allowed at add time
        }
    }

    /** Fetch-time validation (fail closed): returns the addresses to pin, throws {@link Unresolvable} or IllegalArgumentException. */
    public static Checked validate(String url, FeedHostPolicy policy, Function<String, InetAddress[]> resolver,
                                   Predicate<InetAddress> blocked) {
        URI u;
        try {
            u = new URI(url);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Feed URL is malformed");
        }
        String scheme = u.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("Feed URL must be http or https");
        }
        if (u.getRawUserInfo() != null) throw new IllegalArgumentException("Feed URL must not contain credentials");
        String host = u.getHost();
        if (host == null || host.isBlank()) throw new IllegalArgumentException("Feed URL has no host");
        boolean v6 = host.startsWith("[");
        if (v6) host = host.substring(1, host.length() - 1);
        if (host.contains("%")) throw new IllegalArgumentException("Feed URL host must not carry a zone id");
        if (!v6) {
            if (host.endsWith(".")) throw new IllegalArgumentException("Feed URL host must not end with a dot");
            if (NUMERIC_LOOKING.matcher(host).matches() && !DOTTED.matcher(host).matches()) {
                throw new IllegalArgumentException("Feed URL host looks like a non-canonical IP literal");
            }
        }
        int port = u.getPort() != -1 ? u.getPort() : scheme.equalsIgnoreCase("https") ? 443 : 80;
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Feed URL port out of range");
        InetAddress[] addrs = resolver.apply(host);
        if (addrs == null || addrs.length == 0) throw new Unresolvable();
        if (!policy.permits(host.toLowerCase(Locale.ROOT), port)) {
            for (InetAddress a : addrs) {
                if (blocked.test(a)) throw new IllegalArgumentException("Feed URL host is a private or internal address");
            }
        }
        return new Checked(u, port, addrs);
    }

    /** True for every address a feed fetch must never reach (loopback, private, link-local, special-use, embedded-IPv4 forms). */
    public static boolean blocked(InetAddress a) {
        if (a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress() || a.isMulticastAddress() || a.isAnyLocalAddress()) {
            return true;
        }
        byte[] b = a.getAddress();
        if (b.length == 4) return blocked4(b[0] & 255, b[1] & 255, b[2] & 255);
        boolean zero12 = true;
        for (int i = 0; i < 12; i++) zero12 &= b[i] == 0;
        if (zero12) return true;                                                          // ::/96 (compatible, loopback, unspecified)
        boolean mapped = true;
        for (int i = 0; i < 10; i++) mapped &= b[i] == 0;
        if (mapped && (b[10] & 255) == 255 && (b[11] & 255) == 255) return blocked4(b[12] & 255, b[13] & 255, b[14] & 255); // ::ffff:0:0/96
        if ((b[0] & 0xFE) == 0xFC) return true;                                            // fc00::/7
        if (b[0] == 0 && b[1] == 0x64 && (b[2] & 255) == 0xFF && (b[3] & 255) == 0x9B) {   // 64:ff9b::/96 NAT64
            return blocked4(b[12] & 255, b[13] & 255, b[14] & 255);
        }
        if (b[0] == 0x20 && b[1] == 0x02) return blocked4(b[2] & 255, b[3] & 255, b[4] & 255); // 2002::/16 6to4
        if (b[0] == 0x20 && b[1] == 0x01 && b[2] == 0 && b[3] == 0) return true;           // 2001::/32 Teredo
        if (b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0D && (b[3] & 255) == 0xB8) return true; // 2001:db8::/32 documentation
        return b[0] == 0x01 && b[1] == 0 && b[2] == 0 && b[3] == 0 && b[4] == 0 && b[5] == 0 && b[6] == 0 && b[7] == 0; // 100::/64
    }

    private static boolean blocked4(int a, int b, int c) {
        return a == 0 || a == 10 || a >= 240                                               // 0/8, 10/8, 240/4 incl. broadcast
            || (a == 100 && (b & 0xC0) == 64)                                              // 100.64/10 CGNAT
            || a == 127 || (a == 169 && b == 254) || (a == 172 && (b & 0xF0) == 16) || (a == 192 && b == 168)
            || (a == 192 && b == 0 && (c == 0 || c == 2))                                  // 192.0.0/24, 192.0.2/24
            || (a == 192 && b == 88 && c == 99) || (a == 198 && (b & 0xFE) == 18)          // 6to4 relay, 198.18/15
            || (a == 198 && b == 51 && c == 100) || (a == 203 && b == 0 && c == 113);      // documentation
    }
}
