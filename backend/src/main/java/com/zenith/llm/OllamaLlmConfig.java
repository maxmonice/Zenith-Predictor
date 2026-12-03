package com.zenith.llm;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;


/** Opt-in only: the Ollama client exists solely when zenith.llm.provider=ollama. The model has no default on purpose. */
@Configuration(proxyBeanMethods = false)
public class OllamaLlmConfig {

    @Bean
    @ConditionalOnProperty(name = "zenith.llm.provider", havingValue = "ollama")
    LlmClient ollamaLlmClient(@Value("${zenith.llm.ollama.base-url:http://localhost:11434}") String baseUrl,
                              @Value("${zenith.llm.ollama.model:}") String model,
                              @Value("${zenith.llm.ollama.connect-timeout:10s}") String connectTimeout,
                              @Value("${zenith.llm.ollama.request-timeout:120s}") String requestTimeout) {
        if (model.isBlank()) {
            throw new IllegalStateException("zenith.llm.provider=ollama requires zenith.llm.ollama.model (no default model is ever chosen)");
        }
        return new OllamaLlmClient(baseUrl, model, DurationStyle.detectAndParse(connectTimeout), DurationStyle.detectAndParse(requestTimeout));
    }
}
