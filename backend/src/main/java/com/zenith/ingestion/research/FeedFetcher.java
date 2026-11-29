package com.zenith.ingestion.research;

import com.zenith.ingestion.provider.PacedHttp;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.time.Duration;

/**
 * Fetches feeds with conditional GET (ETag / Last-Modified), one request at a time across all hosts, with the same
 * retry rules as the market providers. Bodies over {@link #MAX_BYTES} are refused.
 */
@Component
public class FeedFetcher {

    public static final int MAX_BYTES = 5 * 1024 * 1024;

    public record Result(boolean notModified, byte[] body, String etag, String lastModified) {}

    private final PacedHttp http;

    static final String USER_AGENT = "zenith-predictor (personal research reader)";

    public FeedFetcher(RestClient.Builder builder, @Value("${zenith.research.min-interval:1s}") Duration minInterval) {
        this.http = new PacedHttp(builder, "", minInterval,
            h -> h.set("Accept", "application/rss+xml, application/atom+xml, application/xml;q=0.9, text/xml;q=0.8"));
    }

    /**
     * @param contact null for the generic User-Agent (no personal details); otherwise the user's declared contact, sent
     *                only to sources whose terms require identification (SEC)
     */
    public Result fetch(String url, String etag, String lastModified, String contact) {
        URI uri = URI.create(url);
        if (!"https".equals(uri.getScheme()) && !"http".equals(uri.getScheme())) throw new IllegalArgumentException("Only http(s) feeds");
        ResponseEntity<byte[]> r = http.getEntity(uri, h -> {
            h.set("User-Agent", contact == null ? USER_AGENT : "zenith-predictor " + contact);
            if (etag != null) h.set("If-None-Match", etag);
            if (lastModified != null) h.set("If-Modified-Since", lastModified);
        });
        if (r.getStatusCode().isSameCodeAs(HttpStatus.NOT_MODIFIED)) return new Result(true, null, etag, lastModified);
        // shortcut: the body is read fully before the size check; fine for curated feeds, stream it if arbitrary URLs are allowed.
        byte[] body = r.getBody();
        if (body == null || body.length == 0) throw new IllegalStateException("Empty feed response");
        if (body.length > MAX_BYTES) throw new IllegalStateException("Feed larger than " + MAX_BYTES + " bytes");
        return new Result(false, body, r.getHeaders().getETag(), r.getHeaders().getFirst("Last-Modified"));
    }
}
