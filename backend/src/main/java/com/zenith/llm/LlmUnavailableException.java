package com.zenith.llm;

/** No model can answer right now (not configured, not running, not pulled). Work waits; nothing is marked failed. */
public class LlmUnavailableException extends RuntimeException {

    public LlmUnavailableException(String message) {
        super(message);
    }

    public LlmUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
