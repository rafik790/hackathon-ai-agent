package com.hackathon.agent.config.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.hackathon.agent.ai.analysis.model.FailureAnalysisResult;
import com.hackathon.agent.ai.analysis.model.FailureCategory;
import com.hackathon.agent.ai.analysis.parser.FailureAnalysisParser;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.support.AiFixtures;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

/** The mock provider through the real Spring AI ChatClient. */
class MockChatModelTest {

    private static final AiRequest REQUEST = new AiRequest("12345678", "1234", Map.of());

    @Test
    void defaultAnswerIsAValidAnalysisThatClaimsNothing() {
        AiResponse response = AiFixtures.mockClient().generate(REQUEST);

        FailureAnalysisResult result = new FailureAnalysisParser(new LogSanitizer()).parse(response.text());
        assertThat(result.failureCategory()).isEqualTo(FailureCategory.UNKNOWN);
        assertThat(result.confidence()).isZero();
        assertThat(result.summary()).startsWith("[MOCK]");
        assertThat(response.provider()).isEqualTo("mock");
        assertThat(response.model()).isEqualTo("mock-model");
        assertThat(response.usage().inputTokens()).isEqualTo(3);
        assertThat(response.usage().outputTokens()).isPositive();
    }

    @Test
    void doesNotConsumeQuota() {
        assertThat(AiFixtures.mockClient().consumesQuota()).isFalse();
    }

    @Test
    void answersCanBeProvided() {
        assertThat(AiFixtures.mockClient(prompt -> prompt.getUserMessage().getText() + "!").generate(REQUEST).text())
                .isEqualTo("1234!");
    }

    @Test
    void agentTurnsInvestigateNothingAndCallNoTool() {
        ToolDefinition definition = DefaultToolDefinition.builder().name("search").description("d")
                .inputSchema("{\"type\": \"object\", \"properties\": {}}").build();
        ToolCallback tool = new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                throw new AssertionError("the mock never calls a tool");
            }
        };

        AiResponse turn = AiFixtures.mockClient().converse("system", List.of(new UserMessage("q")), List.of(tool), true);

        assertThat(turn.toolCalls()).isEmpty();
        assertThat(turn.text()).contains("[MOCK]").contains("\"answer\"");
    }
}
