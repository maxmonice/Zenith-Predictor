package com.zenith.ingestion.research;

/** A feed fetch failure. {@link #reason()} is from a small fixed set and is the only text that may be persisted or shown; the message is for the server log. */
public class FeedFetchException extends RuntimeException {

    public static final String BLOCKED = "blocked-address", UNRESOLVABLE = "unresolvable", TOO_MANY_REDIRECTS = "too-many-redirects",
        BAD_REDIRECT = "bad-redirect", INVALID_URL = "invalid-url", TOO_LARGE = "too-large", TIMEOUT = "timeout", TLS = "tls-error",
        NETWORK = "network-error", EMPTY = "empty-response", PIN_UNAVAILABLE = "pinning-unavailable",
        EXTERNAL_DISABLED = "external-polling-disabled";

    private final String reason;

    public FeedFetchException(String reason, String detail) {
        super(detail);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }

    /** The text to persist for any failure of a fetch-and-parse step: a fixed reason, never a host, address or port. */
    public static String persistable(RuntimeException e) {
        if (e instanceof FeedFetchException f) return f.reason;
        String m = String.valueOf(e.getMessage());
        if (e instanceof IllegalArgumentException && m.startsWith("Not an RSS or Atom feed")) return "parse-error: Not an RSS or Atom feed";
        if (e instanceof IllegalArgumentException && m.startsWith("Malformed feed XML")) return "parse-error: Malformed feed XML";
        return "internal-error";
    }
}
