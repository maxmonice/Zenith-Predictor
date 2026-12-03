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

    // ---- Phase 1 (F1, F2, F3, F4): address-class matrix from EDGE-CASE-MATRIX.md ----

    /** Literal-only resolver: a name lookup would be a real DNS query, so the test fails if one is attempted. */
    private static InetAddress[] literalOnly(String host) {
        try {
            if (!host.matches("[0-9.]+|[0-9a-fA-F:.]+")) throw new AssertionError("unexpected name lookup: " + host);
            return InetAddress.getAllByName(host);
        } catch (java.net.UnknownHostException e) {
            return null;
        }
    }

    private static void rejectsLiteral(String host) {
        assertThrows(IllegalArgumentException.class, () -> FeedUrlGuard.check("http://" + host + "/f", FeedUrlGuardTest::literalOnly), host);
        assertThrows(IllegalArgumentException.class,
            () -> FeedUrlGuard.validate("http://" + host + "/f", FeedHostPolicy.none(), FeedUrlGuardTest::literalOnly, FeedUrlGuard::blocked), host);
    }

    @Test
    void f1ClassifierRejectsEveryBlockedClassTableDriven() {
        for (String h : new String[] {
            "127.0.0.1", "[::1]", "[0:0:0:0:0:0:0:1]", "[::]", "0.0.0.0", "[::ffff:127.0.0.1]", "[::ffff:7f00:1]", "[::ffff:0.0.0.0]",
            "[::127.0.0.1]", "[::7f00:1]", "0.1.2.3", "0.255.255.255", "10.0.0.1", "172.16.0.1", "172.31.255.255", "192.168.0.1",
            "100.64.0.1", "100.127.255.254", "[::ffff:100.64.0.1]", "169.254.169.254", "169.254.0.1", "[::ffff:169.254.169.254]", "[fe80::1]",
            "192.0.0.1", "192.0.0.192", "192.0.2.1", "198.51.100.1", "203.0.113.1", "198.18.0.1", "198.19.255.255", "192.88.99.1",
            "240.0.0.1", "255.255.255.255", "224.0.0.1", "239.255.255.250", "[ff02::1]", "[fc00::1]", "[fd12:3456::1]", "[fec0::1]",
            "[2001:db8::1]", "[100::1]", "[2001::1]", "[64:ff9b::7f00:1]", "[64:ff9b::a00:1]", "[2002:7f00:1::]", "[2002:a00:1::]"}) {
            rejectsLiteral(h);
        }
    }

    @Test
    void f1ClassifierAllowsPublicAddresses() throws Exception {
        for (String h : new String[] {"8.8.8.8", "1.1.1.1", "172.32.0.1", "100.128.0.1", "100.63.255.255", "[2606:4700:4700::1111]", "[64:ff9b::808:808]", "[2002:808:808::]"}) {
            assertDoesNotThrow(() -> FeedUrlGuard.validate("https://" + h + "/f", FeedHostPolicy.none(), FeedUrlGuardTest::literalOnly, FeedUrlGuard::blocked), h);
        }
    }

    @Test
    void f4NonCanonicalNumericHostsAndOddFormsAreRejectedWithoutLookup() {
        for (String h : new String[] {"2130706433", "0177.0.0.1", "127.000.000.001", "0x7f000001", "017700000001", "127.1", "127.0.1", "0x7f.1",
            "0x7f.0x0.0x0.0x1", "10.1", "127.0.0.1.", "localhost.", "[fe80::1%25eth0]", "[fe80::1%25lo]", "example.123", "1.2.3.4.5"}) {
            assertThrows(IllegalArgumentException.class, () -> FeedUrlGuard.validate("http://" + h + "/f", FeedHostPolicy.none(),
                x -> { throw new AssertionError("lookup attempted for " + x); }, FeedUrlGuard::blocked), h);
        }
        for (String u : new String[] {"http://user@127.0.0.1/f", "http://127.0.0.1@evil.test/f", "http://127.0.0.1:80@evil.test/f", "http://127.0.0.1\\@evil.test/f",
            "http://evil.test /f", " http://8.8.8.8/f", "http://8.8.8.8/f ", "http://127.0.0.1:0/f", "http://8.8.8.8:99999/f", "//127.0.0.1/f", "jar:http://8.8.8.8/f", "http:///f"}) {
            assertThrows(IllegalArgumentException.class, () -> FeedUrlGuard.validate(u, FeedHostPolicy.none(), FeedUrlGuardTest::literalOnly, FeedUrlGuard::blocked), u);
        }
    }

    @Test
    void f2OneBadAddressAmongSeveralRejectsTheHostAtFetchTime() throws Exception {
        InetAddress pub = InetAddress.getByAddress(new byte[] {8, 8, 8, 8});
        InetAddress priv = InetAddress.getByAddress(new byte[] {100, 64, 0, 1});
        for (InetAddress[] set : new InetAddress[][] {{pub, priv}, {priv, pub}, {pub, pub, priv}}) {
            assertThrows(IllegalArgumentException.class, () -> FeedUrlGuard.validate("https://x.test/f", FeedHostPolicy.none(), h -> set, FeedUrlGuard::blocked));
        }
        assertDoesNotThrow(() -> FeedUrlGuard.validate("https://x.test/f", FeedHostPolicy.none(), h -> new InetAddress[] {pub, pub}, FeedUrlGuard::blocked));
    }

    @Test
    void f3UnresolvableIsAllowedAtAddTimeAndFailsClosedAtFetchTime() {
        assertDoesNotThrow(() -> FeedUrlGuard.check("https://x.test/f", h -> null));
        assertThrows(FeedUrlGuard.Unresolvable.class, () -> FeedUrlGuard.validate("https://x.test/f", FeedHostPolicy.none(), h -> null, FeedUrlGuard::blocked));
        assertThrows(FeedUrlGuard.Unresolvable.class, () -> FeedUrlGuard.validate("https://x.test/f", FeedHostPolicy.none(), h -> new InetAddress[0], FeedUrlGuard::blocked));
    }
}
