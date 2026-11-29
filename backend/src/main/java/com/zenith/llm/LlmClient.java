package com.zenith.llm;

import java.util.Map;

/**
 * A language model behind one provider-neutral call (docs/PHASE3_DESIGN.md §8.1). It interprets text it is given and
 * returns JSON constrained by a schema; it never fetches anything, calls tools or triggers actions. Everything it returns
 * is validated by deterministic code before it is stored.
 */
public interface LlmClient {

    /** The model that would answer now, for reproducibility. Throws {@link LlmUnavailableException} when none is reachable. */
    ModelInfo model();

    /** One structured completion. Throws {@link LlmUnavailableException} when the model cannot be reached. */
    LlmResult complete(LlmRequest request);

    record ModelInfo(String name, String digest, String quantization, String runtimeVersion) {}

    /**
     * @param system     fixed instructions (versioned prompt)
     * @param user       the request, including the untrusted document in a delimited block
     * @param jsonSchema JSON Schema the answer must follow
     * @param options    generation options sent as-is (temperature, seed, context size)
     */
    record LlmRequest(String system, String user, String jsonSchema, Map<String, Object> options) {}

    /** The raw answer and what it cost. Token counts and timings may be null when the provider does not report them. */
    record LlmResult(String content, ModelInfo model, Integer promptTokens, Integer outputTokens, Long loadMs, Long promptMs,
                     Long evalMs, Long totalMs) {}
}
