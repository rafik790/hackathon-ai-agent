package com.hackathon.agent.ai.llm.mock;

import com.hackathon.agent.ai.llm.LlmConversation;
import com.hackathon.agent.ai.llm.LlmProvider;
import com.hackathon.agent.ai.llm.LlmRequest;
import com.hackathon.agent.ai.llm.LlmResponse;
import com.hackathon.agent.ai.llm.LlmUsage;
import java.util.List;
import java.util.function.Function;

/**
 * Provider for development and tests. It makes no external calls, and its default answer says so: it is a valid
 * analysis without any claim about the failure.
 */
public class MockLlmProvider implements LlmProvider {

    public static final String NAME = "mock";
    static final String MODEL = "mock-model";
    private static final int CHARS_PER_TOKEN = 4;

    private static final String DEFAULT_ANSWER = """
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

    private final Function<LlmRequest, String> answers;

    public MockLlmProvider() {
        this(request -> DEFAULT_ANSWER);
    }

    /** @param answers produces the answer, or throws a provider exception, for each request */
    public MockLlmProvider(Function<LlmRequest, String> answers) {
        this.answers = answers;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public boolean consumesQuota() {
        return false;
    }

    @Override
    public String model() {
        return MODEL;
    }

    @Override
    public boolean supportsTools() {
        return true;
    }

    /** Never calls a tool: the answer says that no model was asked and nothing was investigated. */
    @Override
    public LlmConversation.Turn converse(LlmConversation.Request request) {
        String text = """
                {"answer": "[MOCK] No AI model was called, so nothing was investigated. Configure a real provider (AI_PROVIDER=anthropic).",
                 "facts": [], "conclusions": [], "recommendations": ["[MOCK] Configure a real AI provider"],
                 "missingEvidence": ["[MOCK] The mock provider calls no tools"]}""";
        int input = (request.systemPrompt().length() + request.messages().size() * 200) / CHARS_PER_TOKEN;
        return new LlmConversation.Turn(text, List.of(), NAME, MODEL, new LlmUsage(input, text.length() / CHARS_PER_TOKEN));
    }

    @Override
    public LlmResponse generate(LlmRequest request) {
        String text = answers.apply(request);
        int input = (request.systemPrompt().length() + request.userPrompt().length()) / CHARS_PER_TOKEN;
        return new LlmResponse(text, NAME, MODEL, new LlmUsage(input, text.length() / CHARS_PER_TOKEN));
    }
}
