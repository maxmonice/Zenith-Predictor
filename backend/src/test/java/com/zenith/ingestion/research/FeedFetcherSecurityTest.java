package com.zenith.ingestion.research;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import com.zenith.research.FeedHostPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Feed fetch security (Phase 1 + address pinning) on loopback JDK servers only. 127.0.0.2 plays the "public" address (the test classifier
 * blocks only 127.0.0.1), the name "localhost" is resolved by a stub resolver, so no DNS query leaves the machine.
 */
class FeedFetcherSecurityTest {

    static final InetAddress PUB = addr(127, 0, 0, 2), INTERNAL = addr(127, 0, 0, 1);
    static final Predicate<InetAddress> ONLY_127_0_0_1_BLOCKED = a -> a.equals(INTERNAL);
    /** Never resolvable by DNS: it can only be reached through the pin. The JVM address cache is shared with other tests, so "localhost" is not usable. */
    static final String HOST = "feed-pin.invalid";
    static final String RSS = "<rss><channel><item><title>x</title></item></channel></rss>";

    private final List<HttpServer> servers = new ArrayList<>();

    @AfterEach
    void stop() {
        servers.forEach(s -> s.stop(0));
    }

    static InetAddress addr(int... b) {
        try {
            return InetAddress.getByAddress(new byte[] {(byte) b[0], (byte) b[1], (byte) b[2], (byte) b[3]});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Stub: HOST -> 127.0.0.2; literals resolve to themselves; anything else must not be looked up. */
    static Function<String, InetAddress[]> resolver() {
        return h -> {
            try {
                if (h.equals(HOST)) return new InetAddress[] {PUB};
                if (!h.matches("[0-9.]+")) throw new AssertionError("unexpected lookup " + h);
                return InetAddress.getAllByName(h);
            } catch (java.net.UnknownHostException e) {
                return null;
            }
        };
    }

    FeedFetcher fetcher(FeedHostPolicy policy, int maxBytes, Duration read, Duration wall) {
        return new FeedFetcher(policy, Duration.ZERO, maxBytes, Duration.ofSeconds(5), read, wall, Duration.ofMillis(10),
            resolver(), ONLY_127_0_0_1_BLOCKED, null);
    }

    FeedFetcher fetcher() {
        return fetcher(FeedHostPolicy.none(), FeedFetcher.MAX_BYTES, Duration.ofSeconds(5), Duration.ofSeconds(20));
    }

    static class Srv {
        final HttpServer server;
        final AtomicInteger hits = new AtomicInteger();
        final List<Map<String, String>> headers = new CopyOnWriteArrayList<>();
        int port() { return server.getAddress().getPort(); }
        Srv(HttpServer s) { server = s; }
    }

    Srv serve(InetAddress bind, int port, HttpHandler h) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress(bind, port), 0);
        Srv srv = new Srv(s);
        s.createContext("/", ex -> {
            srv.hits.incrementAndGet();
            Map<String, String> m = new ConcurrentHashMap<>();
            ex.getRequestHeaders().forEach((k, v) -> m.put(k.toLowerCase(), v.getFirst()));
            srv.headers.add(m);
            h.handle(ex);
        });
        s.start();
        servers.add(s);
        return srv;
    }

    Srv serve(HttpHandler h) throws IOException {
        return serve(PUB, 0, h);
    }

    static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
        if (b.length > 0) try (OutputStream o = ex.getResponseBody()) { o.write(b); }
        ex.close();
    }

    static HttpHandler redirect(int status, String location) {
        return ex -> {
            ex.getResponseHeaders().set("Location", location);
            ex.sendResponseHeaders(status, -1);
            ex.close();
        };
    }

    static HttpHandler ok() {
        return ex -> send(ex, 200, RSS);
    }

    static String url(Srv s, String path) {
        return "http://" + HOST + ":" + s.port() + path;
    }

    static void failsWith(Runnable r, String reason) {
        assertThatThrownBy(r::run).isInstanceOfSatisfying(FeedFetchException.class, e -> assertThat(e.reason()).isEqualTo(reason));
    }

    // ---- F5 redirects ----

    @Test
    void f5RedirectToInternalAddressIsBlockedAtHopOneAndNeverContacted() throws Exception {
        Srv internal = serve(INTERNAL, 0, ok());
        Srv a = serve(redirect(302, "http://127.0.0.1:" + internal.port() + "/admin"));
        failsWith(() -> fetcher().fetch(url(a, "/feed"), null, null, null), FeedFetchException.BLOCKED);
        assertThat(internal.hits.get()).isZero();
        assertThat(a.hits.get()).isEqualTo(1);
    }

    @Test
    void f5AllRedirectStatusesAreFollowedToAnAllowedTarget() throws Exception {
        Srv target = serve(ok());
        for (int status : new int[] {301, 302, 303, 307, 308}) {
            Srv a = serve(redirect(status, url(target, "/feed")));
            assertThat(fetcher().fetch(url(a, "/start"), null, null, null).body()).isNotEmpty();
        }
        assertThat(target.hits.get()).isEqualTo(5);
    }

    @Test
    void f5RelativeLocationIsResolvedAndGuarded() throws Exception {
        Srv a = serve(ex -> {
            if (ex.getRequestURI().getPath().equals("/start")) redirect(302, "/final").handle(ex); else ok().handle(ex);
        });
        assertThat(fetcher().fetch(url(a, "/start"), null, null, null).body()).isNotEmpty();
        assertThat(a.hits.get()).isEqualTo(2);
    }

    @Test
    void f5HopLimitThreeThenTooManyRedirects() throws Exception {
        Srv[] self = new Srv[1];
        self[0] = serve(ex -> redirect(302, url(self[0], "/next")).handle(ex));
        failsWith(() -> fetcher().fetch(url(self[0], "/start"), null, null, null), FeedFetchException.TOO_MANY_REDIRECTS);
        assertThat(self[0].hits.get()).isEqualTo(4); // original + 3 redirects, the 4th redirect response is refused
    }

    @Test
    void f5ThreeRedirectsAreStillAllowed() throws Exception {
        Srv end = serve(ok());
        Srv r3 = serve(redirect(302, url(end, "/")));
        Srv r2 = serve(redirect(302, url(r3, "/")));
        Srv r1 = serve(redirect(302, url(r2, "/")));
        assertThat(fetcher().fetch(url(r1, "/"), null, null, null).body()).isNotEmpty();
    }

    @Test
    void f5BadLocationsAreRefusedWithoutFollowing() throws Exception {
        Srv target = serve(ok());
        for (String loc : new String[] {"file:///etc/passwd", "ftp://127.0.0.2/x", "gopher://127.0.0.2/x", "http://user:pw@" + HOST + ":" + target.port() + "/",
            "", "http://[bad"}) {
            Srv a = serve(ex -> {
                if (loc.isEmpty()) { ex.sendResponseHeaders(302, -1); ex.close(); } else redirect(302, loc).handle(ex);
            });
            failsWith(() -> fetcher().fetch(url(a, "/"), null, null, null), FeedFetchException.BAD_REDIRECT);
        }
        Srv noLocation = serve(ex -> { ex.sendResponseHeaders(301, -1); ex.close(); });
        failsWith(() -> fetcher().fetch(url(noLocation, "/"), null, null, null), FeedFetchException.BAD_REDIRECT);
        assertThat(noLocation.hits.get()).isEqualTo(1); // not retried
        assertThat(target.hits.get()).isZero();
        Srv threeHundred = serve(ex -> send(ex, 300, "choices"));
        failsWith(() -> fetcher().fetch(url(threeHundred, "/"), null, null, null), "http-300");
    }

    // ---- F6 conditional headers ----

    @Test
    void f6ConditionalHeadersAndContactGoOnlyToTheOriginalOrigin() throws Exception {
        Srv other = serve(ok());
        Srv a = serve(ex -> {
            if (ex.getRequestURI().getPath().equals("/same")) ok().handle(ex);
            else if (ex.getRequestURI().getPath().equals("/start-same")) redirect(302, "/same").handle(ex);
            else redirect(302, url(other, "/x")).handle(ex);
        });
        fetcher().fetch(url(a, "/start-cross"), "\"e1\"", "Mon, 01 Jan 2024 00:00:00 GMT", "Me me@example.com");
        assertThat(a.headers.getFirst()).containsEntry("if-none-match", "\"e1\"").containsEntry("user-agent", "zenith-predictor Me me@example.com");
        assertThat(other.headers.getFirst()).doesNotContainKeys("if-none-match", "if-modified-since").containsEntry("user-agent", FeedFetcher.USER_AGENT);

        a.headers.clear();
        fetcher().fetch(url(a, "/start-same"), "\"e1\"", null, null);
        assertThat(a.headers).hasSize(2).allSatisfy(h -> assertThat(h).containsEntry("if-none-match", "\"e1\""));
    }

    @Test
    void notModifiedIsReportedWhenValidatorsWereSent() throws Exception {
        Srv a = serve(ex -> { ex.sendResponseHeaders(304, -1); ex.close(); });
        assertThat(fetcher().fetch(url(a, "/"), "\"e\"", null, null).notModified()).isTrue();
        failsWith(() -> fetcher().fetch(url(a, "/"), null, null, null), "http-304");
    }

    // ---- F7 body cap ----

    @Test
    void f7ContentLengthOverCapIsRejectedBeforeReading() throws Exception {
        Srv a = serve(ex -> { ex.sendResponseHeaders(200, 3_000_000_000L); ex.getResponseBody().flush(); try { Thread.sleep(2000); } catch (InterruptedException ignored) { } ex.close(); });
        long t = System.nanoTime();
        failsWith(() -> fetcher().fetch(url(a, "/"), null, null, null), FeedFetchException.TOO_LARGE);
        assertThat(Duration.ofNanos(System.nanoTime() - t)).isLessThan(Duration.ofSeconds(2));
    }

    @Test
    void f7EndlessBodyStopsNearTheCap() throws Exception {
        int cap = 100_000;
        AtomicLong written = new AtomicLong();
        Srv a = serve(ex -> {
            ex.sendResponseHeaders(200, 0); // chunked, endless
            byte[] chunk = new byte[16 * 1024];
            java.util.Arrays.fill(chunk, (byte) 'a');
            try (OutputStream o = ex.getResponseBody()) {
                while (written.get() < 200_000_000L) { o.write(chunk); o.flush(); written.addAndGet(chunk.length); }
            } catch (IOException closedByClient) { /* expected */ }
        });
        failsWith(() -> fetcher(FeedHostPolicy.none(), cap, Duration.ofSeconds(10), Duration.ofSeconds(20)).fetch(url(a, "/"), null, null, null), FeedFetchException.TOO_LARGE);
        Thread.sleep(300);
        assertThat(written.get()).as("server writes stop shortly after the client aborts").isLessThan(cap + 16L * 1024 * 1024);
    }

    @Test
    void f7BodyAtTheCapPassesAndOneByteOverFails() throws Exception {
        int cap = 1000;
        Srv exact = serve(ex -> send(ex, 200, "a".repeat(cap)));
        Srv over = serve(ex -> send(ex, 200, "a".repeat(cap + 1)));
        assertThat(fetcher(FeedHostPolicy.none(), cap, Duration.ofSeconds(5), Duration.ofSeconds(20)).fetch(url(exact, "/"), null, null, null).body()).hasSize(cap);
        failsWith(() -> fetcher(FeedHostPolicy.none(), cap, Duration.ofSeconds(5), Duration.ofSeconds(20)).fetch(url(over, "/"), null, null, null), FeedFetchException.TOO_LARGE);
        assertThat(FeedFetcher.MAX_BYTES).isEqualTo(5 * 1024 * 1024);
    }

    // ---- F8 allowlist / deprecated flag ----

    @Test
    void f8ExactHostPortAllowlistBypassesOnlyTheClassifierForThatEntry() throws Exception {
        Srv gate = serve(INTERNAL, 0, ok());
        Srv sibling = serve(INTERNAL, 0, ok());
        FeedFetcher f = fetcher(new FeedHostPolicy(false, "127.0.0.1:" + gate.port()), FeedFetcher.MAX_BYTES, Duration.ofSeconds(5), Duration.ofSeconds(20));
        assertThat(f.fetch("http://127.0.0.1:" + gate.port() + "/feed", null, null, null).body()).isNotEmpty();
        failsWith(() -> f.fetch("http://127.0.0.1:" + sibling.port() + "/feed", null, null, null), FeedFetchException.BLOCKED);
        assertThat(sibling.hits.get()).isZero();
    }

    @Test
    void f8AllowlistedHostRedirectingToAnotherPortIsRefusedOnThatHop() throws Exception {
        Srv sibling = serve(INTERNAL, 0, ok());
        Srv gate = serve(INTERNAL, 0, redirect(302, "http://127.0.0.1:" + sibling.port() + "/x"));
        FeedFetcher f = fetcher(new FeedHostPolicy(false, "127.0.0.1:" + gate.port()), FeedFetcher.MAX_BYTES, Duration.ofSeconds(5), Duration.ofSeconds(20));
        failsWith(() -> f.fetch("http://127.0.0.1:" + gate.port() + "/feed", null, null, null), FeedFetchException.BLOCKED);
        assertThat(sibling.hits.get()).isZero();
    }

    @Test
    void f8DeprecatedBooleanAloneStillAllowsAPrivateFeed() throws Exception {
        Srv gate = serve(INTERNAL, 0, ok());
        FeedFetcher f = fetcher(new FeedHostPolicy(true, ""), FeedFetcher.MAX_BYTES, Duration.ofSeconds(5), Duration.ofSeconds(20));
        assertThat(f.fetch("http://127.0.0.1:" + gate.port() + "/feed", null, null, null).body()).isNotEmpty();
        // control: the same URL is refused without the flag
        failsWith(() -> fetcher().fetch("http://127.0.0.1:" + gate.port() + "/feed", null, null, null), FeedFetchException.BLOCKED);
    }

    // ---- F2, F3, F9 ----

    @Test
    void f2OneBadResolvedAddressRejectsTheHostAtFetchTimeWithoutConnecting() throws Exception {
        Srv a = serve(ok());
        FeedFetcher f = new FeedFetcher(FeedHostPolicy.none(), Duration.ZERO, FeedFetcher.MAX_BYTES, Duration.ofSeconds(5), Duration.ofSeconds(5),
            Duration.ofSeconds(20), Duration.ofMillis(10), h -> new InetAddress[] {PUB, INTERNAL}, ONLY_127_0_0_1_BLOCKED, null);
        failsWith(() -> f.fetch(url(a, "/"), null, null, null), FeedFetchException.BLOCKED);
        assertThat(a.hits.get()).isZero();
    }

    @Test
    void f3UnresolvableHostFailsAtFetchTime() {
        FeedFetcher f = new FeedFetcher(FeedHostPolicy.none(), Duration.ZERO, FeedFetcher.MAX_BYTES, Duration.ofSeconds(5), Duration.ofSeconds(5),
            Duration.ofSeconds(20), Duration.ofMillis(10), h -> null, ONLY_127_0_0_1_BLOCKED, null);
        failsWith(() -> f.fetch("http://localhost:9/", null, null, null), FeedFetchException.UNRESOLVABLE);
    }

    @Test
    void f9FailureReasonsAreFixedAndCarryNoHostAddressOrPort() throws Exception {
        Srv a = serve(redirect(302, "http://127.0.0.1:" + 65000 + "/x"));
        Srv forbidden = serve(ex -> send(ex, 403, "nope"));
        List<String> reasons = new ArrayList<>();
        for (String u : new String[] {url(a, "/"), url(forbidden, "/"), "http://" + HOST + ":" + forbidden.port() + "/%zz", "ftp://" + HOST + "/x"}) {
            try {
                fetcher().fetch(u, null, null, null);
            } catch (RuntimeException e) {
                reasons.add(FeedFetchException.persistable(e));
            }
        }
        assertThat(reasons).containsExactly("blocked-address", "http-403", "invalid-url", "blocked-address");
        assertThat(reasons).allSatisfy(r -> assertThat(r).matches("[a-z0-9-]+").doesNotContain("127").doesNotContain(HOST));
        assertThat(FeedFetchException.persistable(new IllegalArgumentException("Not an RSS or Atom feed (root <html>)"))).doesNotContain("html");
        assertThat(FeedFetchException.persistable(new IllegalStateException("jdbc:postgresql://10.0.0.1:5432"))).isEqualTo("internal-error");
    }

    @Test
    void f9GateStyle403And429AreReportedAsHttpReasonsAndNotRetriedBeyondRetryAfterRules() throws Exception {
        Srv gate403 = serve(ex -> send(ex, 403, "stopped"));
        failsWith(() -> fetcher().fetch(url(gate403, "/"), null, null, null), "http-403");
        assertThat(gate403.hits.get()).isEqualTo(1);
        Srv gate429 = serve(ex -> { ex.getResponseHeaders().set("Retry-After", "3600"); send(ex, 429, "slow down"); });
        failsWith(() -> fetcher().fetch(url(gate429, "/"), null, null, null), "http-429");
        assertThat(gate429.hits.get()).isEqualTo(1);
        AtomicInteger n = new AtomicInteger();
        Srv flaky = serve(ex -> { if (n.getAndIncrement() == 0) { ex.getResponseHeaders().set("Retry-After", "0"); send(ex, 429, "x"); } else ok().handle(ex); });
        assertThat(fetcher().fetch(url(flaky, "/"), null, null, null).body()).isNotEmpty();
        assertThat(flaky.hits.get()).isEqualTo(2);
    }

    @Test
    void f9ServerErrorsAreRetriedAFixedNumberOfTimes() throws Exception {
        Srv down = serve(ex -> send(ex, 503, "x"));
        failsWith(() -> fetcher().fetch(url(down, "/"), null, null, null), "http-503");
        assertThat(down.hits.get()).isEqualTo(FeedFetcher.MAX_ATTEMPTS);
    }

    @Test
    void f9TimeoutsAreNotRetried() throws Exception {
        Srv slow = serve(ex -> { try { Thread.sleep(3000); } catch (InterruptedException ignored) { } ex.close(); });
        failsWith(() -> fetcher(FeedHostPolicy.none(), FeedFetcher.MAX_BYTES, Duration.ofMillis(300), Duration.ofSeconds(20)).fetch(url(slow, "/"), null, null, null), FeedFetchException.TIMEOUT);
        assertThat(slow.hits.get()).isEqualTo(1);
    }

    @Test
    void f9PerFeedWallClockCapBoundsRetriesAndSlowBodies() throws Exception {
        Srv drip = serve(ex -> {
            ex.sendResponseHeaders(200, 0);
            try (OutputStream o = ex.getResponseBody()) {
                for (int i = 0; i < 50; i++) { o.write('a'); o.flush(); Thread.sleep(100); }
            } catch (IOException | InterruptedException ignored) { }
        });
        long t = System.nanoTime();
        failsWith(() -> fetcher(FeedHostPolicy.none(), FeedFetcher.MAX_BYTES, Duration.ofSeconds(30), Duration.ofSeconds(1)).fetch(url(drip, "/"), null, null, null), FeedFetchException.TIMEOUT);
        assertThat(Duration.ofNanos(System.nanoTime() - t)).isLessThan(Duration.ofSeconds(3));
    }

    // ---- F10 pinning ----

    @Test
    void f10FetchConnectsToThePinnedValidatedAddressForANameDnsCannotResolve() throws Exception {
        // HOST has no DNS answer at all, so the only way the JDK client can reach 127.0.0.2 is through the validated pin.
        Srv validated = serve(PUB, 0, ok());
        FeedFetcher f = fetcher(new FeedHostPolicy(false, HOST + ":" + validated.port()), FeedFetcher.MAX_BYTES, Duration.ofSeconds(5), Duration.ofSeconds(20));
        for (int i = 0; i < 3; i++) {
            assertThat(new String(f.fetch("http://" + HOST + ":" + validated.port() + "/feed", null, null, null).body(), StandardCharsets.UTF_8)).isEqualTo(RSS);
        }
        assertThat(validated.hits.get()).isEqualTo(3);
        assertThat(PinningResolverProvider.active()).isTrue();
        assertThat(PinningResolverProvider.PINS).isEmpty();
    }

    /** Manual evidence run (-Dfeed.pin.control=true, alone in a fresh JVM): without a pin the JVM resolver answers 127.0.0.1 for "localhost". */
    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "feed.pin.control", matches = "true")
    void f10ControlWithoutAPinTheValidatedServerIsNotReached() throws Exception {
        Srv validated = serve(PUB, 0, ok());
        Srv decoy = serve(INTERNAL, validated.port(), ex -> send(ex, 200, "<rss><INTERNAL/></rss>"));
        try {
            java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + validated.port() + "/")).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        } catch (IOException ignored) { /* ::1 first and refused */ }
        assertThat(validated.hits.get()).isZero();
    }

    @Test
    void f10ProviderAnswersFromThePinAndOtherwiseFromTheBuiltinResolver() throws Exception {
        InetAddress internal = InetAddress.getByAddress("pin.test", new byte[] {10, 0, 0, 1});
        var builtin = new java.net.spi.InetAddressResolver() {
            public java.util.stream.Stream<InetAddress> lookupByName(String h, LookupPolicy p) { return java.util.stream.Stream.of(internal); }
            public String lookupByAddress(byte[] a) { return "builtin"; }
        };
        var resolver = PinningResolverProvider.wrap(builtin);
        var both = java.net.spi.InetAddressResolver.LookupPolicy.of(java.net.spi.InetAddressResolver.LookupPolicy.IPV4 | java.net.spi.InetAddressResolver.LookupPolicy.IPV6);
        var v4only = java.net.spi.InetAddressResolver.LookupPolicy.of(java.net.spi.InetAddressResolver.LookupPolicy.IPV4);
        InetAddress pub = addr(8, 8, 8, 8), pub6 = InetAddress.getByName("2606:4700:4700::1111");
        PinningResolverProvider.PINS.put("pin.test", new InetAddress[] {pub, pub6});
        try {
            assertThat(resolver.lookupByName("PIN.test", both).map(InetAddress::getHostAddress)).containsExactly("8.8.8.8", pub6.getHostAddress());
            assertThat(resolver.lookupByName("pin.test", v4only).map(InetAddress::getHostAddress)).containsExactly("8.8.8.8");
            assertThat(resolver.lookupByName("pin.test", both).map(InetAddress::getHostName)).containsOnly("pin.test");
        } finally {
            PinningResolverProvider.PINS.remove("pin.test");
        }
        assertThat(resolver.lookupByName("pin.test", both)).containsExactly(internal); // not pinned: builtin answer (the "later lookup")
        assertThat(resolver.lookupByAddress(new byte[] {1, 2, 3, 4})).isEqualTo("builtin");
    }

    // ---- F10 TLS: verification stays against the original host ----

    static Path keystore(String san) throws Exception {
        Path dir = Files.createTempDirectory("feedtls");
        Path ks = dir.resolve("ks.p12");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-alias", "k",
            "-keyalg", "RSA", "-keysize", "2048", "-storetype", "PKCS12", "-keystore", ks.toString(), "-storepass", "changeit",
            "-dname", "CN=feedtest", "-ext", "san=" + san, "-validity", "2").redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) throw new IllegalStateException("keytool failed: " + out);
        return ks;
    }

    SSLContext tls(Path ks) throws Exception {
        KeyStore k = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(ks)) { k.load(in, "changeit".toCharArray()); }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(k, "changeit".toCharArray());
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(k);
        SSLContext c = SSLContext.getInstance("TLS");
        c.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
        return c;
    }

    Srv serveTls(SSLContext ctx, InetAddress bind, HttpHandler h) throws Exception {
        HttpsServer s = HttpsServer.create(new InetSocketAddress(bind, 0), 0);
        s.setHttpsConfigurator(new HttpsConfigurator(ctx));
        Srv srv = new Srv(s);
        s.createContext("/", ex -> { srv.hits.incrementAndGet(); h.handle(ex); });
        s.start();
        servers.add(s);
        return srv;
    }

    FeedFetcher tlsFetcher(SSLContext ctx, int allowPort) {
        return new FeedFetcher(new FeedHostPolicy(false, HOST + ":" + allowPort), Duration.ZERO, FeedFetcher.MAX_BYTES, Duration.ofSeconds(5),
            Duration.ofSeconds(5), Duration.ofSeconds(20), Duration.ofMillis(10), resolver(), ONLY_127_0_0_1_BLOCKED, ctx);
    }

    @Test
    void f10TlsHandshakeIsVerifiedAgainstTheOriginalHostNotThePinnedIp() throws Exception {
        SSLContext good = tls(keystore("dns:" + HOST));
        Srv ok = serveTls(good, PUB, ok());
        assertThat(tlsFetcher(good, ok.port()).fetch("https://" + HOST + ":" + ok.port() + "/f", null, null, null).body()).isNotEmpty();

        // certificate valid only for the pinned IP, not for the name in the URL: must fail (verification is against the name)
        SSLContext ipOnly = tls(keystore("ip:127.0.0.2"));
        Srv byIp = serveTls(ipOnly, PUB, ok());
        failsWith(() -> tlsFetcher(ipOnly, byIp.port()).fetch("https://" + HOST + ":" + byIp.port() + "/f", null, null, null), FeedFetchException.TLS);

        // certificate for another name entirely
        SSLContext wrong = tls(keystore("dns:other.example"));
        Srv w = serveTls(wrong, PUB, ok());
        failsWith(() -> tlsFetcher(wrong, w.port()).fetch("https://" + HOST + ":" + w.port() + "/f", null, null, null), FeedFetchException.TLS);

        // https -> http downgrade is refused
        Srv plain = serve(ok());
        Srv up = serveTls(good, PUB, redirect(302, "http://" + HOST + ":" + plain.port() + "/"));
        failsWith(() -> tlsFetcher(good, up.port()).fetch("https://" + HOST + ":" + up.port() + "/f", null, null, null), FeedFetchException.BAD_REDIRECT);
        assertThat(plain.hits.get()).isZero();
    }

    // ---- address cache vs pin (A27) ----

    @Test
    void pinIsAlreadyInPlaceWhileTheFetcherWaitsToBePaced() throws Exception {
        String name = "feed-pin-window.invalid"; // only resolvable through the pin
        Srv a = serve(ok());
        FeedFetcher f = new FeedFetcher(FeedHostPolicy.none(), Duration.ofMillis(1500), FeedFetcher.MAX_BYTES, Duration.ofSeconds(5), Duration.ofSeconds(5),
            Duration.ofSeconds(20), Duration.ofMillis(10), h -> h.equals(name) || h.equals("127.0.0.2") ? new InetAddress[] {PUB} : null, ONLY_127_0_0_1_BLOCKED, null);
        String url = "http://" + name + ":" + a.port() + "/";
        f.fetch("http://127.0.0.2:" + a.port() + "/", null, null, null); // starts the pace interval; no cache entry for the name yet
        AtomicLong seen = new AtomicLong(-1);
        Thread other = new Thread(() -> { // other code resolving the same name while the second fetch waits for its pace slot
            try {
                Thread.sleep(500);
                seen.set(InetAddress.getByName(name).equals(PUB) ? 1 : 0);
            } catch (Exception e) {
                seen.set(-2);
            }
        });
        other.start();
        f.fetch(url, null, null, null);
        other.join();
        assertThat(seen.get()).as("lookup during the wait is answered by the pin").isEqualTo(1);
    }

    @Test
    void aCacheEntryThatDiffersFromTheValidatedSetIsRefusedWithoutConnecting() throws Exception {
        String name = "feed-pin-poison.invalid";
        Srv internal = serve(INTERNAL, 0, ok());
        Srv a = serve(ok());
        PinningResolverProvider.PINS.put(name, new InetAddress[] {INTERNAL});
        try {
            InetAddress.getByName(name); // the JVM cache now holds 127.0.0.1 for the name, as a foreign lookup during a rebind would leave it
        } finally {
            PinningResolverProvider.PINS.remove(name);
        }
        FeedFetcher f = new FeedFetcher(FeedHostPolicy.none(), Duration.ZERO, FeedFetcher.MAX_BYTES, Duration.ofSeconds(5), Duration.ofSeconds(5),
            Duration.ofSeconds(20), Duration.ofMillis(10), h -> new InetAddress[] {PUB}, ONLY_127_0_0_1_BLOCKED, null);
        failsWith(() -> f.fetch("http://" + name + ":" + a.port() + "/", null, null, null), FeedFetchException.BLOCKED);
        assertThat(a.hits.get()).isZero();
        assertThat(internal.hits.get()).isZero();
    }

    @Test
    void connectionsAreNotPooledAcrossFetches() throws Exception {
        Srv a = serve(ok());
        Set<Integer> remotePorts = ConcurrentHashMap.newKeySet();
        a.server.removeContext("/");
        a.server.createContext("/", ex -> { remotePorts.add(ex.getRemoteAddress().getPort()); ok().handle(ex); });
        FeedFetcher f = fetcher();
        f.fetch(url(a, "/"), null, null, null);
        f.fetch(url(a, "/"), null, null, null);
        assertThat(remotePorts).hasSize(2);
    }

    // ---- A30: pinning unavailable fails closed, external polling gate, URL redaction ----

    @Test
    void whenThePinHookIsUnavailableTheFetchFailsClosedWithZeroConnections() throws Exception {
        Srv a = serve(ok());
        FeedFetcher f = fetcher();
        f.pinReady = () -> false; // simulates "resolver provider not loaded"; there is no property for this
        failsWith(() -> f.fetch(url(a, "/feed"), null, null, null), FeedFetchException.PIN_UNAVAILABLE);
        assertThat(a.hits.get()).isZero();
        assertThat(PinningResolverProvider.PINS).doesNotContainKey(HOST);
    }

    @Test
    void ipLiteralsNeedNoPinAndAreFetchedEvenWithTheHookUnavailable() throws Exception {
        Srv a = serve(ok());
        FeedFetcher f = fetcher();
        f.pinReady = () -> false;
        assertThat(f.fetch("http://127.0.0.2:" + a.port() + "/feed", null, null, null).body()).isNotEmpty();
    }

    FeedFetcher gated(FeedHostPolicy policy, boolean armed) {
        return new FeedFetcher(policy, Duration.ZERO, FeedFetcher.MAX_BYTES, Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(20),
            Duration.ofMillis(10), resolver(), ONLY_127_0_0_1_BLOCKED, null, armed);
    }

    @Test
    void externalPollingOffRefusesAPublicDestinationWithoutConnecting() throws Exception {
        Srv a = serve(ok()); // 127.0.0.2 = "public" for the test classifier
        failsWith(() -> gated(FeedHostPolicy.none(), false).fetch(url(a, "/feed"), null, null, null), FeedFetchException.EXTERNAL_DISABLED);
        failsWith(() -> gated(FeedHostPolicy.none(), false).fetch("http://127.0.0.2:" + a.port() + "/feed", null, null, null), FeedFetchException.EXTERNAL_DISABLED);
        assertThat(a.hits.get()).isZero();
    }

    @Test
    void externalPollingOnAllowsAPublicDestination() throws Exception {
        Srv a = serve(ok());
        assertThat(gated(FeedHostPolicy.none(), true).fetch(url(a, "/feed"), null, null, null).body()).isNotEmpty();
        assertThat(a.hits.get()).isEqualTo(1);
    }

    @Test
    void loopbackAndEs1StyleDestinationsAreNotExternalAndUnaffected() throws Exception {
        Srv gate = serve(INTERNAL, 0, ok());
        FeedHostPolicy allowAll = new FeedHostPolicy(true, "");
        assertThat(gated(allowAll, false).fetch("http://127.0.0.1:" + gate.port() + "/feed", null, null, null).body()).isNotEmpty();
        FeedHostPolicy listed = new FeedHostPolicy(false, "127.0.0.1:" + gate.port());
        assertThat(gated(listed, false).fetch("http://127.0.0.1:" + gate.port() + "/feed", null, null, null).body()).isNotEmpty();
        assertThat(gate.hits.get()).isEqualTo(2);
    }

    @Test
    void aRedirectFromALoopbackGateToAPublicHostIsRefusedWhileExternalPollingIsOff() throws Exception {
        Srv pub = serve(ok());
        Srv gate = serve(INTERNAL, 0, redirect(302, url(pub, "/feed")));
        FeedHostPolicy listed = new FeedHostPolicy(false, "127.0.0.1:" + gate.port());
        failsWith(() -> gated(listed, false).fetch("http://127.0.0.1:" + gate.port() + "/feed", null, null, null), FeedFetchException.EXTERNAL_DISABLED);
        assertThat(pub.hits.get()).isZero();
    }

    @Test
    void theReasonCodesArePersistableAsFeedHealthText() {
        assertThat(FeedFetchException.persistable(new FeedFetchException(FeedFetchException.EXTERNAL_DISABLED, "x"))).isEqualTo("external-polling-disabled");
        assertThat(FeedFetchException.persistable(new FeedFetchException(FeedFetchException.PIN_UNAVAILABLE, "x"))).isEqualTo("pinning-unavailable");
    }

    @Test
    void failureMessagesCarryNoUserinfoQueryOrFragment() throws Exception {
        Srv a = serve(ex -> send(ex, 500, "boom"));
        String secrets = "?apikey=SECRET#frag";
        // credentials in the URL (blocked), a failing status, and a redirect carrying credentials
        String[] urls = {"http://user:pw@" + HOST + ":" + a.port() + "/path" + secrets, url(a, "/path" + secrets)};
        for (String u : urls) {
            assertThatThrownBy(() -> fetcher().fetch(u, null, null, null)).isInstanceOfSatisfying(FeedFetchException.class,
                e -> assertThat(e.getMessage()).doesNotContain("user", "pw", "SECRET", "frag", "apikey").contains("/path"));
        }
        Srv r = serve(redirect(302, "http://u2:pw2@" + HOST + ":" + a.port() + "/x?k=SECRET#frag"));
        assertThatThrownBy(() -> fetcher().fetch(url(r, "/f?t=SECRET"), null, null, null)).isInstanceOfSatisfying(FeedFetchException.class,
            e -> assertThat(e.getMessage()).doesNotContain("u2", "pw2", "SECRET", "frag"));
    }
    @Test
    void aMixedPublicAndPrivateAddressSetIsStillGatedWhenTheAllowAllFlagSkipsTheClassifier() throws Exception {
        Srv a = serve(ok());
        FeedFetcher f = new FeedFetcher(new FeedHostPolicy(true, ""), Duration.ZERO, FeedFetcher.MAX_BYTES, Duration.ofSeconds(5), Duration.ofSeconds(5),
            Duration.ofSeconds(20), Duration.ofMillis(10), h -> new InetAddress[] {INTERNAL, PUB}, ONLY_127_0_0_1_BLOCKED, null, false);
        failsWith(() -> f.fetch(url(a, "/feed"), null, null, null), FeedFetchException.EXTERNAL_DISABLED);
        assertThat(a.hits.get()).isZero();
    }
}
