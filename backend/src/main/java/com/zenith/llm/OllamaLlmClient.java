package com.zenith.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Map;

/**
 * {@link LlmClient} adapter for a local Ollama server (M3.3b; verified against Ollama 0.40.15). One non-streaming
 * {@code /api/chat} call per request with the JSON schema as {@code format}, thinking off, and the caller's options.
 *
 * <p>Not a Spring bean: production keeps {@link DisabledLlmClient} until a model is approved (M3.3b gate 4). The
 * benchmark constructs it directly.
 *
 * <p>Failure mapping: no server (connection refused or connect timeout) and an unknown model are
 * {@link LlmUnavailableException} ("unavailable", the caller stops without recording a failure). A request that reached
 * the server but timed out or returned an error is an {@link IllegalStateException} (that call failed).
 */
public final class OllamaLlmClient implements LlmClient {

    private final URI base;
    private final String model;
    private final Duration requestTimeout;
    private final HttpClient http;
    private final ObjectMapper json = new ObjectMapper();

    public OllamaLlmClient(String baseUrl, String model, Duration connectTimeout, Duration requestTimeout) {
        this.base = URI.create(baseUrl.endsWith("/") ? baseUrl : baseUrl + "/");
        this.model = model;
        this.requestTimeout = requestTimeout;
        this.http = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
    }

    @Override
    public ModelInfo model() {
        String version = call("GET", "api/version", null, Duration.ofSeconds(10)).path("version").asText(null);
        JsonNode show = call("POST", "api/show", json.createObjectNode().put("model", model), Duration.ofSeconds(30));
        String digest = null;
        for (JsonNode m : call("GET", "api/tags", null, Duration.ofSeconds(10)).path("models")) {
            if (model.equals(m.path("name").asText()) || model.equals(m.path("model").asText())) digest = "sha256:" + m.path("digest").asText();
        }
        return new ModelInfo(model, digest, show.path("details").path("quantization_level").asText(null), "ollama " + version);
    }

    @Override
    public LlmResult complete(LlmRequest request) {
        ObjectNode body = json.createObjectNode();
        body.put("model", model);
        body.put("stream", false);
        body.put("think", false);
        try {
            body.set("format", json.readTree(request.jsonSchema()));
        } catch (IOException e) {
            throw new IllegalArgumentException("schema is not JSON", e);
        }
        body.set("options", json.valueToTree(request.options()));
        var messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", request.system());
        messages.addObject().put("role", "user").put("content", request.user());

        JsonNode r = call("POST", "api/chat", body, requestTimeout);
        if (!r.path("done").asBoolean(false)) throw new IllegalStateException("ollama: answer not finished: " + r.path("done_reason").asText());
        return new LlmResult(r.path("message").path("content").asText(""), new ModelInfo(model, null, null, null),
            intOrNull(r, "prompt_eval_count"), intOrNull(r, "eval_count"), ms(r, "load_duration"), ms(r, "prompt_eval_duration"),
            ms(r, "eval_duration"), ms(r, "total_duration"));
    }

    private JsonNode call(String method, String path, JsonNode body, Duration timeout) {
        HttpRequest.Builder b = HttpRequest.newBuilder(base.resolve(path)).timeout(timeout).header("Content-Type", "application/json");
        b = body == null ? b.GET() : b.method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
        HttpResponse<String> res;
        try {
            res = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (HttpConnectTimeoutException | ConnectException e) {
            throw new LlmUnavailableException("ollama not reachable at " + base + ": " + e.getClass().getSimpleName());
        } catch (HttpTimeoutException e) {
            throw new IllegalStateException("ollama " + path + " timed out after " + timeout.toSeconds() + " s");
        } catch (IOException e) {
            if (e.getCause() instanceof ConnectException) throw new LlmUnavailableException("ollama not reachable at " + base);
            throw new IllegalStateException("ollama " + path + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
        if (res.statusCode() == 404 && res.body().contains("not found") && res.body().contains("model")) {
            throw new LlmUnavailableException("ollama: model " + model + " is not installed");
        }
        if (res.statusCode() != 200) throw new IllegalStateException("ollama " + path + " HTTP " + res.statusCode() + ": " + abbreviate(res.body()));
        try {
            return json.readTree(res.body());
        } catch (IOException e) {
            throw new IllegalStateException("ollama " + path + ": response is not JSON", e);
        }
    }

    private static Integer intOrNull(JsonNode r, String field) {
        return r.hasNonNull(field) ? r.get(field).asInt() : null;
    }

    private static Long ms(JsonNode r, String field) {
        return r.hasNonNull(field) ? r.get(field).asLong() / 1_000_000 : null;
    }

    private static String abbreviate(String s) {
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }

    /** For logs and run manifests. */
    public Map<String, Object> describe() {
        return Map.of("baseUrl", base.toString(), "model", model, "requestTimeoutSeconds", requestTimeout.toSeconds());
    }
}
