package com.zenith.ingestion.provider;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * GET with request spacing (to stay under a vendor's rate limit) and bounded retries:
 * <ul>
 *   <li>429/418 are retried only if Retry-After is at most {@link #MAX_RETRY_WAIT}; a longer wait (CoinPaprika answers
 *       quota exhaustion with Retry-After ≈ 2 days) fails fast with {@link ProviderUnavailableException}.</li>
 *   <li>402 (quota/plan) is never retried and is reported as {@link ProviderUnavailableException}.</li>
 *   <li>5xx and network errors are retried with a short backoff.</li>
 *   <li>Other 4xx (bad request, bad key) fail immediately.</li>
 * </ul>
 */
public final class PacedHttp {

    public static final int MAX_ATTEMPTS = 4;
    public static final Duration MAX_RETRY_WAIT = Duration.ofSeconds(120);
    private static final Duration DEFAULT_RATE_LIMIT_WAIT = Duration.ofSeconds(60);

    private final RestClient http;
    private final Duration minInterval;
    private final Consumer<HttpHeaders> headers;
    private final Runnable beforeEachAttempt;
    private Instant nextCallAt = Instant.EPOCH;

    public PacedHttp(RestClient.Builder builder, String baseUrl, Duration minInterval, Consumer<HttpHeaders> headers) {
        this(builder, baseUrl, minInterval, headers, () -> {});
    }

    /** @param beforeEachAttempt runs before every network attempt, retries included (e.g. a request budget); may throw */
    public PacedHttp(RestClient.Builder builder, String baseUrl, Duration minInterval, Consumer<HttpHeaders> headers,
                     Runnable beforeEachAttempt) {
        this.http = builder.baseUrl(baseUrl).build();
        this.minInterval = minInterval;
        this.headers = headers;
        this.beforeEachAttempt = beforeEachAttempt;
    }

    public synchronized <T> T get(Class<T> type, String uri, Object... vars) {
        return withRetries(() -> {
            T body = http.get().uri(uri, vars).headers(headers).retrieve().body(type);
            if (body == null) throw new IllegalStateException("Empty response for " + com.zenith.research.UrlRedaction.redact(uri));
            return body;
        });
    }

    /**
     * GET of an absolute URL (no template expansion) returning status, headers and raw bytes, for conditional requests:
     * a 304 Not Modified comes back as an entity with no body. Same pacing and retry rules as {@link #get}.
     */
    public synchronized ResponseEntity<byte[]> getEntity(URI uri, Consumer<HttpHeaders> extraHeaders) {
        return withRetries(() -> http.get().uri(uri).headers(headers).headers(extraHeaders).retrieve().toEntity(byte[].class));
    }

    private <T> T withRetries(Supplier<T> call) {
        for (int attempt = 1; ; attempt++) {
            pace();
            beforeEachAttempt.run();
            try {
                return call.get();
            } catch (HttpClientErrorException e) {
                if (e.getStatusCode() == HttpStatus.PAYMENT_REQUIRED) {
                    throw new ProviderUnavailableException("402 quota or plan limit: " + e.getResponseBodyAsString(), e,
                        retryAfterHeader(e));
                }
                boolean rateLimited = e.getStatusCode() == HttpStatus.TOO_MANY_REQUESTS || e.getStatusCode().value() == 418;
                if (!rateLimited) throw e;
                Duration wait = retryAfter(e);
                if (wait.compareTo(MAX_RETRY_WAIT) > 0) {
                    throw new ProviderUnavailableException(e.getStatusCode().value() + " rate limited; Retry-After "
                        + wait.toSeconds() + "s exceeds " + MAX_RETRY_WAIT.toSeconds() + "s", e, wait);
                }
                if (attempt >= MAX_ATTEMPTS) {
                    throw new ProviderUnavailableException(e.getStatusCode().value() + " still rate limited after "
                        + MAX_ATTEMPTS + " attempts", e, wait);
                }
                sleep(wait);
            } catch (HttpServerErrorException | ResourceAccessException e) {
                if (attempt >= MAX_ATTEMPTS) throw e;
                sleep(Duration.ofSeconds(2L * attempt));
            }
        }
    }

    private void pace() {
        Instant now = Instant.now();
        if (now.isBefore(nextCallAt)) sleep(Duration.between(now, nextCallAt));
        nextCallAt = Instant.now().plus(minInterval);
    }

    /** The provider's Retry-After, or null when absent/unparseable. */
    private static Duration retryAfterHeader(HttpClientErrorException e) {
        String header = e.getResponseHeaders() == null ? null : e.getResponseHeaders().getFirst("Retry-After");
        try {
            return header == null ? null : Duration.ofSeconds(Long.parseLong(header.trim()));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Duration retryAfter(HttpClientErrorException e) {
        String header = e.getResponseHeaders() == null ? null : e.getResponseHeaders().getFirst("Retry-After");
        try {
            return header == null ? DEFAULT_RATE_LIMIT_WAIT : Duration.ofSeconds(Long.parseLong(header.trim()));
        } catch (NumberFormatException ignored) {
            return DEFAULT_RATE_LIMIT_WAIT;
        }
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting to call a data provider", e);
        }
    }
}
