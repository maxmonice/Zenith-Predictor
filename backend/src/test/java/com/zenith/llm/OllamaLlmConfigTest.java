package com.zenith.llm;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class OllamaLlmConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(OllamaLlmConfig.class, DisabledLlmClient.class);

    @Test
    void defaultIsDisabled() {
        runner.run(c -> assertThat(c.getBeansOfType(LlmClient.class).values()).singleElement().isInstanceOf(DisabledLlmClient.class));
    }

    @Test
    void providerNoneIsDisabled() {
        runner.withPropertyValues("zenith.llm.provider=none")
            .run(c -> assertThat(c.getBeansOfType(LlmClient.class).values()).singleElement().isInstanceOf(DisabledLlmClient.class));
    }

    @Test
    void ollamaWithModelIsOllama() {
        runner.withPropertyValues("zenith.llm.provider=ollama", "zenith.llm.ollama.model=test-model")
            .run(c -> assertThat(c.getBeansOfType(LlmClient.class).values()).singleElement().isInstanceOf(OllamaLlmClient.class));
    }

    @Test
    void ollamaWithoutModelFailsClearly() {
        runner.withPropertyValues("zenith.llm.provider=ollama")
            .run(c -> assertThat(c).hasFailed().getFailure().rootCause().hasMessageContaining("zenith.llm.ollama.model"));
    }

    @Test
    void unknownProviderYieldsNoClientAtAll() {
        runner.withPropertyValues("zenith.llm.provider=bogus")
            .run(c -> assertThat(c.getBeansOfType(LlmClient.class)).isEmpty());
    }
}
