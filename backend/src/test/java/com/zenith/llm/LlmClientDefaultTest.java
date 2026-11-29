package com.zenith.llm;

import com.zenith.TestcontainersConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** With no zenith.llm.provider set, the application's only model is the disabled one; the Ollama adapter is not a bean. */
@SpringBootTest(properties = {"zenith.admin.username=admin", "zenith.admin.password=integration-test-password"})
@Testcontainers(disabledWithoutDocker = true)
@Import(TestcontainersConfig.class)
class LlmClientDefaultTest {

    @Autowired ApplicationContext context;

    @Test
    void theDefaultLlmClientIsDisabledAndOllamaIsNotWired() {
        assertThat(context.getBeansOfType(LlmClient.class).values()).singleElement().isInstanceOf(DisabledLlmClient.class);
        assertThat(context.getBeansOfType(OllamaLlmClient.class)).isEmpty();
        assertThatThrownBy(() -> context.getBean(LlmClient.class).model()).isInstanceOf(LlmUnavailableException.class);
    }
}
