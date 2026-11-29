package com.zenith.llm;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * The default until a local model is configured (M3.3b adds Ollama): every call reports the model as unavailable, so
 * extraction waits and nothing is marked failed.
 */
@Component
@ConditionalOnProperty(name = "zenith.llm.provider", havingValue = "none", matchIfMissing = true)
class DisabledLlmClient implements LlmClient {

    static final String MESSAGE = "No language model configured (zenith.llm.provider=none)";

    @Override
    public ModelInfo model() {
        throw new LlmUnavailableException(MESSAGE);
    }

    @Override
    public LlmResult complete(LlmRequest request) {
        throw new LlmUnavailableException(MESSAGE);
    }
}
