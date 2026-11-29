package com.zenith.ingestion.provider;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class PacedHttpTest {

    static HttpHeaders retryAfter(long seconds) {
        HttpHeaders h = new HttpHeaders();
        h.add("Retry-After", String.valueOf(seconds));
        return h;
    }

    @Test
    void longRetryAfterFailsFastInsteadOfSleeping() {
        RestClient.Builder b = RestClient.builder();
        var server = MockRestServiceServer.bindTo(b).build();
        var http = new PacedHttp(b, "https://p.test", Duration.ZERO, h -> {});
        // CoinPaprika answered quota exhaustion with Retry-After: 178403 (about 2 days).
        server.expect(times(1), requestTo("https://p.test/x")).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).headers(retryAfter(178_403)));

        long start = System.nanoTime();
        assertThatThrownBy(() -> http.get(JsonNode.class, "/x")).isInstanceOf(ProviderUnavailableException.class)
            .hasMessageContaining("Retry-After 178403s exceeds 120s");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        server.verify();
    }

    @Test
    void quota402IsNeverRetried() {
        RestClient.Builder b = RestClient.builder();
        var server = MockRestServiceServer.bindTo(b).build();
        var http = new PacedHttp(b, "https://p.test", Duration.ZERO, h -> {});
        server.expect(times(1), requestTo("https://p.test/x")).andRespond(withStatus(HttpStatus.PAYMENT_REQUIRED)
            .contentType(MediaType.APPLICATION_JSON).body("{\"error\":\"not allowed in this plan\"}"));

        assertThatThrownBy(() -> http.get(JsonNode.class, "/x")).isInstanceOf(ProviderUnavailableException.class)
            .hasMessageContaining("not allowed in this plan");
        server.verify();
    }

    @Test
    void shortRetryAfterIsHonouredThenSucceeds() {
        RestClient.Builder b = RestClient.builder();
        var server = MockRestServiceServer.bindTo(b).build();
        var http = new PacedHttp(b, "https://p.test", Duration.ZERO, h -> {});
        server.expect(times(1), requestTo("https://p.test/x")).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).headers(retryAfter(0)));
        server.expect(times(1), requestTo("https://p.test/x")).andRespond(withSuccess("{\"ok\":true}", MediaType.APPLICATION_JSON));

        assertThat(http.get(JsonNode.class, "/x").path("ok").asBoolean()).isTrue();
        server.verify();
    }

    @Test
    void otherClientErrorsAreNotRetried() {
        RestClient.Builder b = RestClient.builder();
        var server = MockRestServiceServer.bindTo(b).build();
        var http = new PacedHttp(b, "https://p.test", Duration.ZERO, h -> {});
        server.expect(times(1), requestTo("https://p.test/x")).andRespond(withStatus(HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> http.get(JsonNode.class, "/x")).isInstanceOf(HttpClientErrorException.NotFound.class);
        server.verify();
    }
}
