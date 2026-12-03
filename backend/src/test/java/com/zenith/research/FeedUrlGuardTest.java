package com.zenith.research;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FeedUrlGuardTest {

    private static void rejects(String url) {
        assertThrows(IllegalArgumentException.class, () -> FeedUrlGuard.check(url), url);
    }

    @Test
    void rejectsInternalLiteralsAndLocalhost() {
        for (String h : new String[] {"127.0.0.1", "localhost", "[::1]", "169.254.169.254", "10.0.0.5", "192.168.1.1", "172.16.0.1",
                "224.0.0.1", "0.0.0.0", "[fd00::1]", "[fe80::1]"}) {
            rejects("http://" + h + "/feed.xml");
        }
    }

    @Test
    void rejectsBadSchemeUserinfoAndNoHost() {
        rejects("ftp://8.8.8.8/feed");
        rejects("file:///etc/passwd");
        rejects("http://user:pw@8.8.8.8/feed");
        rejects("http:///feed");
        rejects("not a url");
    }

    @Test
    void allowsPublicLiteral() {
        assertDoesNotThrow(() -> FeedUrlGuard.check("https://8.8.8.8/feed.xml"));
    }

    @Test
    void checksEveryResolvedAddressAndUnresolvable() throws Exception {
        InetAddress pub = InetAddress.getByAddress(new byte[] {8, 8, 8, 8});
        InetAddress priv = InetAddress.getByAddress(new byte[] {10, 0, 0, 1});
        assertDoesNotThrow(() -> FeedUrlGuard.check("https://x.test/f", h -> new InetAddress[] {pub}));
        assertThrows(IllegalArgumentException.class, () -> FeedUrlGuard.check("https://x.test/f", h -> new InetAddress[] {pub, priv}));
        assertDoesNotThrow(() -> FeedUrlGuard.check("https://x.test/f", h -> null));
    }
}
