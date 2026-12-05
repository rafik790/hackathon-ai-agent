package com.hackathon.agent.support;

import com.hackathon.agent.config.ai.AiClient;
import com.hackathon.agent.config.ai.AiResponse;
import com.hackathon.agent.config.ai.AiUsage;
import com.hackathon.agent.config.ai.AnthropicProperties;
import com.hackathon.agent.config.ai.MockChatModel;
import java.util.List;
import java.util.function.Function;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.prompt.Prompt;

/** AI clients and answers for tests; nothing here calls a real provider. */
public final class AiFixtures {

    public static final AnthropicProperties NO_ANTHROPIC = new AnthropicProperties(null, null, 8192, 120000, null);

    private AiFixtures() {
    }

    /** The mock provider through the real Spring AI ChatClient. */
    public static AiClient mockClient() {
        return new AiClient(new MockChatModel(), AiClient.MOCK, NO_ANTHROPIC);
    }

    /** The mock provider with the given answers (or exceptions) for questions without tools. */
    public static AiClient mockClient(Function<Prompt, String> answers) {
        return new AiClient(new MockChatModel(answers), AiClient.MOCK, NO_ANTHROPIC);
    }

    public static AiResponse response(String text, String provider, String model, AiUsage usage) {
        return new AiResponse(new AssistantMessage(text), text, provider, model, usage);
    }

    public static AiResponse response(String text, List<ToolCall> toolCalls, String provider, String model, AiUsage usage) {
        return new AiResponse(AssistantMessage.builder().content(text).toolCalls(toolCalls).build(), text, provider, model, usage);
    }
}
