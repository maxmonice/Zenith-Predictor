package com.zenith.ingestion.provider;

import java.time.Duration;

/**
 * A provider refused service for now: quota exhausted (402), rate limited beyond a sensible wait (429/418 with a long
 * Retry-After), still rate limited after all retries, or our own hourly budget is spent. Callers may defer the work.
 * {@code retryAfter} is the provider's Retry-After when it sent one, otherwise null.
 */
public class ProviderUnavailableException extends RuntimeException {

    private final Duration retryAfter;

    public ProviderUnavailableException(String message, Throwable cause) {
        this(message, cause, null);
    }

    public ProviderUnavailableException(String message, Throwable cause, Duration retryAfter) {
        super(message, cause);
        this.retryAfter = retryAfter;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}
