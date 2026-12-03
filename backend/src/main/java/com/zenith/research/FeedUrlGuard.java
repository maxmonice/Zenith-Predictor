package com.zenith.research;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.function.Function;

/** Rejects feed URLs that point at internal hosts (SSRF) when a feed is created through the API. Messages are safe to show to clients. */
public final class FeedUrlGuard {

    private FeedUrlGuard() {}

    public static void check(String url) {
        check(url, host -> {
            try {
                return InetAddress.getAllByName(host);
            } catch (UnknownHostException e) {
                return null;
            }
        });
    }

    /** resolver returns null when the host does not resolve (allowed). */
    static void check(String url, Function<String, InetAddress[]> resolver) {
        URI u;
        try {
            u = new URI(url.trim());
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
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        InetAddress[] addrs = resolver.apply(host);
        if (addrs == null) return; // unresolvable hosts cannot be fetched, so they are no SSRF risk
        for (InetAddress a : addrs) {
            if (internal(a)) throw new IllegalArgumentException("Feed URL host is a private or internal address");
        }
    }

    private static boolean internal(InetAddress a) {
        if (a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress() || a.isMulticastAddress() || a.isAnyLocalAddress()) {
            return true;
        }
        byte[] b = a.getAddress();
        return b.length == 16 && (b[0] & 0xFE) == 0xFC; // fc00::/7 unique-local
    }
}
