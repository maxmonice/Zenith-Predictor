package com.zenith.ingestion.research;

import com.zenith.research.FeedHostPolicy;
import com.zenith.research.FeedUrlGuard;
import com.zenith.research.UrlRedaction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Fetches feeds with conditional GET (ETag / Last-Modified), one request at a time across all hosts, paced and retried like the market
 * providers (5xx and network errors up to 4 attempts, 429 only for a short Retry-After; timeouts are never retried).
 * <p>Hardening: redirects are followed manually (max {@link #MAX_REDIRECTS}), every hop is classified by {@link FeedUrlGuard}
 * and the validated addresses are pinned for the connection ({@link PinningResolverProvider}) from right after the validation until the hop is done;
 * a fresh HttpClient per attempt (no pooled connection can outlive its validation); the body is capped while streaming;
 * the whole fetch has a wall-clock cap. Failures carry a fixed reason ({@link FeedFetchException}).
 */
@Component
public class FeedFetcher {

    private static final Logger log = LoggerFactory.getLogger(FeedFetcher.class);

    public static final int MAX_BYTES = 5 * 1024 * 1024;
    public static final int MAX_REDIRECTS = 3;
    static final int MAX_ATTEMPTS = 4;
    private static final Duration MAX_RETRY_WAIT = Duration.ofSeconds(120);
    private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);

    public record Result(boolean notModified, byte[] body, String etag, String lastModified) {}

    private record Hop(int status, HttpHeaders headers, byte[] body) {}

    static final String USER_AGENT = "zenith-predictor (personal research reader)";

    private final FeedHostPolicy policy;
    private final Duration minInterval, readTimeout, wallClock, retryBackoff;
    private final int maxBytes;
    private final Function<String, InetAddress[]> resolver;
    private final Predicate<InetAddress> blocked;
    private final Duration connectTimeout;
    private final SSLContext tls;
    private final boolean externalPolling;
    /** Test seam only (package-private, no property): whether the JDK resolver hook is confirmed active. Production: {@link PinningResolverProvider#ensureLoaded()}. */
    BooleanSupplier pinReady = PinningResolverProvider::ensureLoaded;
    private Long nextCallAt;
    private boolean pinLogged;

    @Autowired
    public FeedFetcher(FeedHostPolicy policy, @Value("${zenith.research.min-interval:1s}") Duration minInterval,
                       @Value("${zenith.research.max-feed-bytes:5242880}") int maxBytes,
                       @Value("${zenith.http.connect-timeout:10s}") Duration connect, @Value("${zenith.http.read-timeout:30s}") Duration read,
                       @Value("${zenith.research.feed-timeout:90s}") Duration wallClock,
                       @Value("${zenith.research.external-polling:false}") boolean externalPolling) {
        this(policy, minInterval, maxBytes, connect, read, wallClock, Duration.ofSeconds(2), null, null, null, externalPolling);
        log.info("External feed polling is {}", externalPolling
            ? "ARMED (zenith.research.external-polling=true): feeds on public addresses are fetched"
            : "NOT armed: feeds on public addresses are refused (external-polling-disabled); set ZENITH_RESEARCH_EXTERNAL_POLLING=true to arm it");
    }

    /** Test seams (external polling armed): resolver (null = system), classifier (null = {@link FeedUrlGuard#blocked}), TLS context (null = JVM default). */
    FeedFetcher(FeedHostPolicy policy, Duration minInterval, int maxBytes, Duration connect, Duration read, Duration wallClock,
                Duration retryBackoff, Function<String, InetAddress[]> resolver, Predicate<InetAddress> blocked, SSLContext tls) {
        this(policy, minInterval, maxBytes, connect, read, wallClock, retryBackoff, resolver, blocked, tls, true);
    }

    FeedFetcher(FeedHostPolicy policy, Duration minInterval, int maxBytes, Duration connect, Duration read, Duration wallClock,
                Duration retryBackoff, Function<String, InetAddress[]> resolver, Predicate<InetAddress> blocked, SSLContext tls,
                boolean externalPolling) {
        this.externalPolling = externalPolling;
        this.policy = policy;
        this.minInterval = minInterval;
        this.maxBytes = maxBytes;
        this.readTimeout = read;
        this.wallClock = wallClock;
        this.retryBackoff = retryBackoff;
        this.resolver = resolver != null ? resolver : host -> {
            try {
                return InetAddress.getAllByName(host);
            } catch (java.net.UnknownHostException e) {
                return null;
            }
        };
        this.blocked = blocked != null ? blocked : FeedUrlGuard::blocked;
        this.connectTimeout = connect;
        this.tls = tls;
    }

    /** One client per attempt: nothing pooled from an earlier validation can be reused, and its threads end with the attempt. */
    private HttpClient newClient() {
        HttpClient.Builder b = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(connectTimeout);
        if (tls != null) b.sslContext(tls);
        return b.build();
    }

    /**
     * @param contact null for the generic User-Agent (no personal details); otherwise the user's declared contact, sent
     *                only to sources whose terms require identification (SEC) and only to the feed's own origin
     * @throws FeedFetchException with a fixed reason; the message is for the log only
     */
    public synchronized Result fetch(String url, String etag, String lastModified, String contact) {
        long deadline = System.nanoTime() + wallClock.toNanos();
        URI origin;
        try {
            origin = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new FeedFetchException(FeedFetchException.INVALID_URL, "Malformed feed URL");
        }
        URI current = origin;
        for (int redirects = 0; ; redirects++) {
            FeedUrlGuard.Checked c = validate(current);
            if (!externalPolling && Arrays.stream(c.addresses()).anyMatch(a -> !blocked.test(a))) { // ANY public address = a possible external destination (mixed sets only reach here with the allow-all flag)
                throw new FeedFetchException(FeedFetchException.EXTERNAL_DISABLED, "External polling is not armed; refusing " + UrlRedaction.redact(current.toString()));
            }
            boolean sameOrigin = sameOrigin(origin, current);
            Hop hop = request(current, c, sameOrigin ? etag : null, sameOrigin ? lastModified : null, sameOrigin ? contact : null, deadline);
            int s = hop.status();
            if (s == 304) {
                if (etag == null && lastModified == null) throw new FeedFetchException("http-304", "304 without a conditional request");
                return new Result(true, null, etag, lastModified);
            }
            if (REDIRECTS.contains(s)) {
                if (redirects >= MAX_REDIRECTS) throw new FeedFetchException(FeedFetchException.TOO_MANY_REDIRECTS, "More than " + MAX_REDIRECTS + " redirects from " + red(origin));
                current = nextHop(current, hop.headers().firstValue("location").orElse(null));
                continue;
            }
            if (s < 200 || s >= 300) throw new FeedFetchException("http-" + s, "HTTP " + s + " from " + red(current));
            if (hop.body().length == 0) throw new FeedFetchException(FeedFetchException.EMPTY, "Empty feed response from " + red(current));
            return new Result(false, hop.body(), hop.headers().firstValue("etag").orElse(null), hop.headers().firstValue("last-modified").orElse(null));
        }
    }

    private FeedUrlGuard.Checked validate(URI uri) {
        try {
            return FeedUrlGuard.validate(uri.toString(), policy, resolver, blocked);
        } catch (FeedUrlGuard.Unresolvable e) {
            throw new FeedFetchException(FeedFetchException.UNRESOLVABLE, "Host does not resolve: " + uri.getHost());
        } catch (IllegalArgumentException e) {
            throw new FeedFetchException(FeedFetchException.BLOCKED, e.getMessage() + ": " + red(uri));
        }
    }

    private static String red(URI u) {
        return UrlRedaction.redact(u.toString());
    }

    private static URI nextHop(URI current, String location) {
        if (location == null || location.isBlank()) throw new FeedFetchException(FeedFetchException.BAD_REDIRECT, "Redirect without Location from " + red(current));
        URI next;
        try {
            next = current.resolve(location.trim());
        } catch (IllegalArgumentException e) {
            throw new FeedFetchException(FeedFetchException.BAD_REDIRECT, "Invalid Location from " + red(current));
        }
        String scheme = next.getScheme() == null ? "" : next.getScheme().toLowerCase();
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new FeedFetchException(FeedFetchException.BAD_REDIRECT, "Redirect to scheme " + scheme + " from " + red(current));
        }
        if (next.getRawUserInfo() != null) throw new FeedFetchException(FeedFetchException.BAD_REDIRECT, "Redirect with credentials from " + red(current));
        if ("https".equalsIgnoreCase(current.getScheme()) && scheme.equals("http")) {
            throw new FeedFetchException(FeedFetchException.BAD_REDIRECT, "https to http downgrade from " + red(current));
        }
        return next;
    }

    private static boolean sameOrigin(URI a, URI b) {
        return a.getScheme().equalsIgnoreCase(b.getScheme()) && a.getHost().equalsIgnoreCase(b.getHost()) && port(a) == port(b);
    }

    private static int port(URI u) {
        return u.getPort() != -1 ? u.getPort() : "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
    }

    /**
     * One hop: the host is pinned to the validated addresses from here (before the pace wait and every retry) until the hop is done.
     * The JDK address cache is consulted before the pin, so after pinning the cache is read back once and must hold only validated
     * addresses; from then on any lookup of the name (cache miss or expiry) is answered by the pin.
     */
    private Hop request(URI uri, FeedUrlGuard.Checked c, String etag, String lastModified, String contact, long deadline) {
        String host = uri.getHost().startsWith("[") ? uri.getHost().substring(1, uri.getHost().length() - 1) : uri.getHost();
        String pinKey = PinningResolverProvider.key(host);
        boolean literal = uri.getHost().startsWith("[") || host.matches("[0-9.]+"); // literals are never resolved: nothing to pin
        if (!literal) {
            if (!pinReady.getAsBoolean()) { // fail closed, no opt-out: never silently weaker protection; no connection has been made
                throw new FeedFetchException(FeedFetchException.PIN_UNAVAILABLE, "Address pinning is not active; refusing to fetch " + red(uri));
            }
            if (!pinLogged) {
                pinLogged = true;
                log.info("Feed address pinning is active (resolver hook loaded)");
            }
            PinningResolverProvider.PINS.put(pinKey, c.addresses());
        }
        try {
            if (!literal) verifyCache(host, c.addresses(), uri);
            return attempts(uri, etag, lastModified, contact, deadline);
        } finally {
            PinningResolverProvider.PINS.remove(pinKey);
        }
    }

    private static void verifyCache(String host, InetAddress[] validated, URI uri) {
        InetAddress[] now;
        try {
            now = InetAddress.getAllByName(host);
        } catch (java.net.UnknownHostException e) {
            throw new FeedFetchException(FeedFetchException.UNRESOLVABLE, "Host does not resolve after pinning: " + uri.getHost());
        }
        for (InetAddress a : now) {
            if (java.util.Arrays.stream(validated).noneMatch(v -> java.util.Arrays.equals(v.getAddress(), a.getAddress()))) {
                throw new FeedFetchException(FeedFetchException.BLOCKED, "Resolver answer changed between validation and connect for " + uri.getHost());
            }
        }
    }

    /** The retry rules for one hop; the pin is already in place. */
    private Hop attempts(URI uri, String etag, String lastModified, String contact, long deadline) {
        for (int attempt = 1; ; attempt++) {
            pace(deadline);
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new FeedFetchException(FeedFetchException.TIMEOUT, "Feed wall-clock limit reached for " + red(uri));
            HttpRequest.Builder rb = HttpRequest.newBuilder(uri).GET().timeout(Duration.ofNanos(Math.min(readTimeout.toNanos(), remaining)))
                .header("Accept", "application/rss+xml, application/atom+xml, application/xml;q=0.9, text/xml;q=0.8")
                .header("User-Agent", contact == null ? USER_AGENT : "zenith-predictor " + contact);
            if (etag != null) rb.header("If-None-Match", etag);
            if (lastModified != null) rb.header("If-Modified-Since", lastModified);
            Duration wait = null;
            AtomicBoolean cut = new AtomicBoolean();
            long started = System.nanoTime(), bodyBudget = Math.min(readTimeout.toNanos(), remaining);
            HttpClient client = newClient();
            try {
                HttpResponse<InputStream> resp = client.send(rb.build(), HttpResponse.BodyHandlers.ofInputStream());
                // HttpRequest.timeout ends when the headers arrive: a watchdog closes the stream so a dripping body is cut too
                ScheduledFuture<?> watchdog = null;
                try (InputStream in = resp.body()) {
                    watchdog = WATCHDOG.schedule(() -> { cut.set(true); closeQuietly(in); }, Math.max(1, bodyBudget - (System.nanoTime() - started)), TimeUnit.NANOSECONDS);
                    int s = resp.statusCode();
                    if (s == 429 || s >= 500) {
                        wait = s == 429 ? retryAfter(resp.headers()) : retryBackoff.multipliedBy(attempt);
                        if (attempt >= MAX_ATTEMPTS || wait == null || wait.toNanos() >= deadline - System.nanoTime()) {
                            throw new FeedFetchException("http-" + s, "HTTP " + s + " from " + red(uri));
                        }
                    } else if (s >= 200 && s < 300) {
                        long len = resp.headers().firstValueAsLong("content-length").orElse(-1);
                        if (len > maxBytes) throw new FeedFetchException(FeedFetchException.TOO_LARGE, "Declared length " + len + " from " + red(uri));
                        byte[] body = in.readNBytes(maxBytes + 1);
                        if (body.length > maxBytes) throw new FeedFetchException(FeedFetchException.TOO_LARGE, "Body over " + maxBytes + " bytes from " + red(uri));
                        return new Hop(s, resp.headers(), body);
                    } else {
                        return new Hop(s, resp.headers(), new byte[0]); // redirects, 304 and other statuses: the caller decides, no body is read
                    }
                } finally {
                    if (watchdog != null) watchdog.cancel(false);
                }
            } catch (IOException e) {
                if (cut.get() || timedOut(e)) throw new FeedFetchException(FeedFetchException.TIMEOUT, "Timeout from " + red(uri));
                if (e instanceof SSLException) throw new FeedFetchException(FeedFetchException.TLS, "TLS failure from " + red(uri) + ": " + UrlRedaction.redactIn(e.getMessage()));
                if (attempt >= MAX_ATTEMPTS) throw new FeedFetchException(FeedFetchException.NETWORK, "Network error from " + red(uri) + ": " + UrlRedaction.redactIn(e.toString()));
                wait = retryBackoff.multipliedBy(attempt);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new FeedFetchException(FeedFetchException.NETWORK, "Interrupted fetching " + red(uri));
            } finally {
                client.shutdownNow();
            }
            sleep(wait, deadline);
        }
    }

    private static final ScheduledThreadPoolExecutor WATCHDOG = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "feed-fetch-watchdog");
        t.setDaemon(true);
        return t;
    });

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) {
            // the read in progress fails and is reported as a timeout
        }
    }

    private static boolean timedOut(Throwable t) {
        for (; t != null; t = t.getCause()) if (t instanceof HttpTimeoutException || t instanceof SocketTimeoutException) return true;
        return false;
    }

    /** Retry-After in seconds, 60 s when absent; null when unusable or longer than {@link #MAX_RETRY_WAIT}. */
    private static Duration retryAfter(HttpHeaders h) {
        String v = h.firstValue("retry-after").orElse(null);
        try {
            Duration d = v == null ? Duration.ofSeconds(60) : Duration.ofSeconds(Long.parseLong(v.trim()));
            return d.compareTo(MAX_RETRY_WAIT) > 0 ? null : d;
        } catch (NumberFormatException e) {
            return Duration.ofSeconds(60);
        }
    }

    private void pace(long deadline) {
        long now = System.nanoTime();
        if (nextCallAt != null && now < nextCallAt) sleep(Duration.ofNanos(nextCallAt - now), deadline);
        nextCallAt = System.nanoTime() + minInterval.toNanos();
    }

    private static void sleep(Duration d, long deadline) {
        if (d.toNanos() >= deadline - System.nanoTime()) throw new FeedFetchException(FeedFetchException.TIMEOUT, "Feed wall-clock limit reached while waiting");
        try {
            Thread.sleep(d.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new FeedFetchException(FeedFetchException.NETWORK, "Interrupted while waiting to fetch a feed");
        }
    }
}
