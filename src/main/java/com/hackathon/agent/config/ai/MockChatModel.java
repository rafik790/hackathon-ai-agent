package com.hackathon.agent.config.ai;

import java.util.List;
import java.util.function.Function;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

/**
 * Spring AI chat model for development and tests ({@code ai.provider=mock}). It makes no external calls and its
 * answers say so: a valid failure analysis without any claim about the failure, and an agent answer that
 * investigated nothing. It never calls a tool.
 */
public class MockChatModel implements ChatModel {

    static final String MODEL = "mock-model";
    private static final int CHARS_PER_TOKEN = 4;

    static final String ANALYSIS_ANSWER = """
            {
              "summary": "[MOCK] Placeholder analysis; no AI model was called.",
              "failureCategory": "UNKNOWN",
              "rootCause": "[MOCK] Not determined. Configure a real provider to analyse this failure.",
              "severity": "LOW",
              "confidence": 0.0,
              "observedFacts": ["[MOCK] The evidence was read but not interpreted."],
              "hypotheses": [],
              "supportingEvidence": [],
              "recommendedActions": [
                {"priority": "LOW", "action": "[MOCK] Configure a real AI provider", "reason": "The mock provider is active"}
              ],
              "preventiveRecommendations": []
            }
            """;

    static final String AGENT_ANSWER = """
            {"answer": "[MOCK] No AI model was called, so nothing was investigated. Configure a real provider (AI_PROVIDER=anthropic).",
             "facts": [], "conclusions": [], "recommendations": ["[MOCK] Configure a real AI provider"],
             "missingEvidence": ["[MOCK] The mock provider calls no tools"]}""";

    private final Function<Prompt, String> answers;

    public MockChatModel() {
        this(prompt -> ANALYSIS_ANSWER);
    }

    /** @param answers produces the answer to each question without tools, or throws a provider exception */
    public MockChatModel(Function<Prompt, String> answers) {
        this.answers = answers;
    }

    /** Tool-calling options, which ChatClient merges with the request's, so that its tools reach {@link #call}. */
    @Override
    public ChatOptions getOptions() {
        return ToolCallingChatOptions.builder().build();
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        boolean withTools = prompt.getOptions() instanceof ToolCallingChatOptions options && options.getToolCallbacks() != null
                && !options.getToolCallbacks().isEmpty();
        String text = withTools ? AGENT_ANSWER : answers.apply(prompt);
        int input = prompt.getInstructions().stream().map(Message::getText).mapToInt(t -> t == null ? 0 : t.length()).sum()
                / CHARS_PER_TOKEN;
        Generation generation = new Generation(new AssistantMessage(text), ChatGenerationMetadata.builder().finishReason("end_turn").build());
        return new ChatResponse(List.of(generation), ChatResponseMetadata.builder()
                .model(MODEL)
                .usage(new DefaultUsage(input, text.length() / CHARS_PER_TOKEN))
                .build());
    }
}
