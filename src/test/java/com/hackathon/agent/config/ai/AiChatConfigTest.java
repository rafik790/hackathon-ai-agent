package com.hackathon.agent.config.ai;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class AiChatConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(AiChatConfig.class, Properties.class);

    @EnableConfigurationProperties({AiProperties.class, AnthropicProperties.class})
    static class Properties {
    }

    @Test
    void noModelOrClientExistsWhileDisabled() {
        runner.withPropertyValues("ai.provider=anthropic", "ai.anthropic.api-key=placeholder", "ai.anthropic.model=m")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(AiClient.class).doesNotHaveBean(ChatModel.class));
    }

    @Test
    void selectsTheConfiguredProvider() {
        runner.withPropertyValues("ai.enabled=true", "ai.provider=mock").run(context -> {
            assertThat(context.getBean(ChatModel.class)).isInstanceOf(MockChatModel.class);
            assertThat(context.getBean(AiClient.class).name()).isEqualTo("mock");
            assertThat(context.getBean(AiClient.class).consumesQuota()).isFalse();
        });
        runner.withPropertyValues("ai.enabled=true", "ai.provider=Anthropic", "ai.anthropic.api-key=placeholder",
                        "ai.anthropic.model=some-model")
                .run(context -> {
                    assertThat(context.getBean(ChatModel.class)).isInstanceOf(AnthropicChatModel.class);
                    AiClient client = context.getBean(AiClient.class);
                    assertThat(client.name()).isEqualTo("anthropic");
                    assertThat(client.model()).isEqualTo("some-model");
                    assertThat(client.consumesQuota()).isTrue();
                });
    }

    @Test
    void unsupportedProviderFailsFast() {
        runner.withPropertyValues("ai.enabled=true", "ai.provider=other").run(context ->
                assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("Unsupported AI provider 'other'").hasMessageContaining("anthropic, mock"));
    }

    @Test
    void anthropicRequiresKeyAndModel() {
        runner.withPropertyValues("ai.enabled=true", "ai.provider=anthropic", "ai.anthropic.model=m").run(context ->
                assertThat(context).hasFailed().getFailure().rootCause().hasMessageContaining("ANTHROPIC_API_KEY"));
        runner.withPropertyValues("ai.enabled=true", "ai.provider=anthropic", "ai.anthropic.api-key=placeholder")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("ANTHROPIC_MODEL").message().doesNotContain("placeholder"));
    }
}
