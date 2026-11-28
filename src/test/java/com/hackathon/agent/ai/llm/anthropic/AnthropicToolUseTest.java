package com.hackathon.agent.ai.llm.anthropic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.hackathon.agent.ai.llm.LlmConversation;
import com.hackathon.agent.ai.llm.LlmConversation.Message;
import com.hackathon.agent.ai.llm.LlmConversation.Role;
import com.hackathon.agent.ai.llm.LlmConversation.Text;
import com.hackathon.agent.ai.llm.LlmConversation.ToolCall;
import com.hackathon.agent.ai.llm.LlmConversation.ToolDefinition;
import com.hackathon.agent.ai.llm.LlmConversation.ToolResult;
import com.hackathon.agent.ai.llm.LlmConversation.ToolUse;
import com.hackathon.agent.ai.llm.LlmProviderException;
import com.hackathon.agent.ai.llm.LlmProviderException.Category;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Native tool use through the real SDK against a local HTTP server; the Anthropic API is never called. */
class AnthropicToolUseTest {

    private static final ToolDefinition SEARCH = new ToolDefinition("search_pipeline_runs", "Find PipelineRuns",
            Map.of("type", "object", "properties", Map.of("namespace", Map.of("type", "string", "enum", List.of("ci"))),
                    "required", List.of("namespace"), "additionalProperties", false));

    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String response;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/v1/messages", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void sendsToolDefinitionsAndReadsToolCalls() {
        response = message("tool_use", """
                [{"type": "text", "text": "Let me search."},
                 {"type": "tool_use", "id": "toolu_1", "name": "search_pipeline_runs", "input": {"namespace": "ci", "limit": 3}}]""");

        LlmConversation.Turn turn = provider().converse(new LlmConversation.Request("system rules",
                List.of(Message.user("Which runs failed?")), List.of(SEARCH), true));

        assertThat(turn.text()).isEqualTo("Let me search.");
        assertThat(turn.toolCalls()).singleElement().satisfies(call -> {
            assertThat(call.id()).isEqualTo("toolu_1");
            assertThat(call.name()).isEqualTo("search_pipeline_runs");
            assertThat(call.arguments()).containsEntry("namespace", "ci").containsEntry("limit", 3);
        });
        assertThat(turn.usage().inputTokens()).isEqualTo(100);
        JsonNode request = JsonMapper.builder().build().readTree(bodies.getFirst());
        assertThat(request.get("system").asString()).isEqualTo("system rules");
        assertThat(request.get("tools").get(0).get("name").asString()).isEqualTo("search_pipeline_runs");
        assertThat(request.get("tools").get(0).get("input_schema").get("required").get(0).asString()).isEqualTo("namespace");
        assertThat(request.get("tools").get(0).get("input_schema").get("additionalProperties").asBoolean()).isFalse();
        assertThat(request.get("tool_choice").get("type").asString()).isEqualTo("auto");
    }

    @Test
    void sendsEarlierToolCallsAndResultsAndForbidsToolsInAFinalTurn() {
        response = message("end_turn", "[{\"type\": \"text\", \"text\": \"{\\\"answer\\\": \\\"done\\\"}\"}]");
        ToolCall call = new ToolCall("toolu_1", "search_pipeline_runs", Map.of("namespace", "ci"));

        LlmConversation.Turn turn = provider().converse(new LlmConversation.Request("system", List.of(
                Message.user("Which runs failed?"),
                new Message(Role.ASSISTANT, List.of(new Text("Searching."), new ToolUse(call))),
                new Message(Role.USER, List.of(new ToolResult("toolu_1", "[tool call 1] Tool failed: not found", true)))),
                List.of(SEARCH), false));

        assertThat(turn.toolCalls()).isEmpty();
        assertThat(turn.text()).isEqualTo("{\"answer\": \"done\"}");
        JsonNode request = JsonMapper.builder().build().readTree(bodies.getFirst());
        JsonNode messages = request.get("messages");
        assertThat(messages).hasSize(3);
        assertThat(messages.get(1).get("role").asString()).isEqualTo("assistant");
        assertThat(messages.get(1).get("content").get(1).get("type").asString()).isEqualTo("tool_use");
        assertThat(messages.get(1).get("content").get(1).get("input").get("namespace").asString()).isEqualTo("ci");
        JsonNode result = messages.get(2).get("content").get(0);
        assertThat(result.get("type").asString()).isEqualTo("tool_result");
        assertThat(result.get("tool_use_id").asString()).isEqualTo("toolu_1");
        assertThat(result.get("is_error").asBoolean()).isTrue();
        assertThat(request.get("tool_choice").get("type").asString()).isEqualTo("none");
    }

    @Test
    void aTruncatedTurnIsAnError() {
        response = message("max_tokens", "[{\"type\": \"text\", \"text\": \"partial\"}]");

        LlmProviderException error = catchThrowableOfType(LlmProviderException.class, () -> provider().converse(
                new LlmConversation.Request("system", List.of(Message.user("q")), List.of(SEARCH), true)));

        assertThat(error.category()).isEqualTo(Category.TRUNCATED);
        assertThat(provider().supportsTools()).isTrue();
    }

    private AnthropicLlmProvider provider() {
        return new AnthropicLlmProvider(new AnthropicProperties("placeholder-key", "configured-model", 1234, 30000, null),
                AnthropicOkHttpClient.builder().apiKey("placeholder-key").baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                        .timeout(Duration.ofSeconds(30)).maxRetries(0).build());
    }

    private static String message(String stopReason, String content) {
        return """
                {"id": "msg_1", "type": "message", "role": "assistant", "model": "model-that-answered", "content": %s,
                 "stop_reason": "%s", "stop_sequence": null,
                 "usage": {"input_tokens": 100, "output_tokens": 45}}""".formatted(content, stopReason);
    }
}
