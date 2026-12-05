package com.hackathon.agent.config.ai;

import java.time.Duration;
import java.util.Locale;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Creates the Spring AI chat model of the configured provider and the {@link AiClient} every AI capability uses.
 * Nothing is created, and no credentials are needed, while AI is disabled ({@code ai.enabled=false}).
 * <p>
 * The Anthropic model is configured from the existing {@code ai.anthropic.*} properties ({@code ANTHROPIC_*}
 * environment variables), so the Spring AI starter and its {@code spring.ai.*} properties are not used.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty(name = "ai.enabled")
public class AiChatConfig {

    @Bean
    public ChatModel aiChatModel(AiProperties properties, AnthropicProperties anthropic) {
        return switch (provider(properties)) {
            case AiClient.ANTHROPIC -> AnthropicChatModel.builder().options(anthropicOptions(validated(anthropic)).build()).build();
            case AiClient.MOCK -> new MockChatModel();
            default -> throw new IllegalStateException("Unsupported AI provider '%s' (ai.provider / AI_PROVIDER). Supported providers: %s, %s"
                    .formatted(properties.provider(), AiClient.ANTHROPIC, AiClient.MOCK));
        };
    }

    @Bean
    public AiClient aiClient(ChatModel aiChatModel, AiProperties properties, AnthropicProperties anthropic) {
        return new AiClient(aiChatModel, provider(properties), anthropic);
    }

    /**
     * Connection settings of the Anthropic client. Retries are off: the callers own retries, backoff and the quota.
     */
    static AnthropicChatOptions.Builder anthropicOptions(AnthropicProperties anthropic) {
        AnthropicChatOptions.Builder options = AnthropicChatOptions.builder();
        options.apiKey(anthropic.apiKey().trim());
        options.model(anthropic.model().trim());
        options.maxTokens(anthropic.maxTokens());
        options.timeout(Duration.ofMillis(anthropic.timeoutMs()));
        options.maxRetries(0);
        return options;
    }

    private static String provider(AiProperties properties) {
        return properties.provider().trim().toLowerCase(Locale.ROOT);
    }

    private static AnthropicProperties validated(AnthropicProperties properties) {
        requireSet(properties.apiKey(), "ai.anthropic.api-key", "ANTHROPIC_API_KEY");
        requireSet(properties.model(), "ai.anthropic.model", "ANTHROPIC_MODEL");
        return properties;
    }

    private static void requireSet(String value, String property, String variable) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("AI provider 'anthropic' requires %s (environment variable %s)".formatted(property, variable));
        }
    }
}
