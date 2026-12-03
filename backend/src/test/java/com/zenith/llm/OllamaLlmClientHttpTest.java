package com.zenith.llm;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Loopback fake Ollama only; no real model, no external network. */
class OllamaLlmClientHttpTest {

    private HttpServer server;
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
    }

    private OllamaLlmClient client(Duration requestTimeout) {
        server.start();
        return new OllamaLlmClient("http://127.0.0.1:" + server.getAddress().getPort(), "m", Duration.ofSeconds(2), requestTimeout);
    }

    private static final LlmClient.LlmRequest REQ = new LlmClient.LlmRequest("s", "u", "{\"type\":\"object\"}", Map.of("temperature", 0));

    @Test
    void success() {
        server.createContext("/api/chat", ex -> {
            byte[] b = "{\"done\":true,\"message\":{\"content\":\"{}\"},\"prompt_eval_count\":3,\"eval_count\":2}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        var r = client(Duration.ofSeconds(5)).complete(REQ);
        assertThat(r.content()).isEqualTo("{}");
        assertThat(r.promptTokens()).isEqualTo(3);
        assertThat(r.outputTokens()).isEqualTo(2);
    }

    @Test
    void http500IsACallFailure() {
        server.createContext("/api/chat", ex -> {
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        assertThatThrownBy(() -> client(Duration.ofSeconds(5)).complete(REQ)).isInstanceOf(IllegalStateException.class).hasMessageContaining("HTTP 500");
    }

    @Test
    void hungServerHitsRequestTimeout() {
        server.createContext("/api/chat", ex -> {
            try { release.await(); } catch (InterruptedException ignored) { }
            ex.close();
        });
        assertThatThrownBy(() -> client(Duration.ofMillis(500)).complete(REQ)).isInstanceOf(IllegalStateException.class).hasMessageContaining("timed out");
    }
}
