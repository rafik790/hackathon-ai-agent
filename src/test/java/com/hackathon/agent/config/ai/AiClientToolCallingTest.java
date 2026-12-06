package com.hackathon.agent.config.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.hackathon.agent.config.ai.AiProviderException.Category;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Native tool calling through Spring AI's ChatClient and Anthropic chat model against a local HTTP server; the
 * Anthropic API is never called. Spring AI must offer the tools but never run them: the caller does.
 */
class AiClientToolCallingTest {

    private static final ToolDefinition SEARCH_DEFINITION = DefaultToolDefinition.builder()
            .name("search_pipeline_runs").description("Find PipelineRuns")
            .inputSchema("""
                    {"type": "object", "properties": {"namespace": {"type": "string", "enum": ["ci"]}},
                     "required": ["namespace"], "additionalProperties": false}""")
            .build();
    private static final ToolCallback SEARCH = new ToolCallback() {
        @Override
        public ToolDefinition getToolDefinition() {
            return SEARCH_DEFINITION;
        }

        @Override
        public String call(String toolInput) {
            throw new AssertionError("Spring AI must not run tools; the agent validates and runs them itself");
        }
    };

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
    void sendsToolDefinitionsAndReadsToolCallsWithoutRunningThem() {
        response = message("tool_use", """
                [{"type": "text", "text": "Let me search."},
                 {"type": "tool_use", "id": "toolu_1", "name": "search_pipeline_runs", "input": {"namespace": "ci", "limit": 3}}]""");

        AiResponse turn = client().converse("system rules {not a template}", List.of(new UserMessage("Which runs failed?")),
                List.of(SEARCH), true);

        assertThat(turn.text()).isEqualTo("Let me search.");
        assertThat(turn.toolCalls()).singleElement().satisfies(call -> {
            assertThat(call.id()).isEqualTo("toolu_1");
            assertThat(call.name()).isEqualTo("search_pipeline_runs");
            JsonNode arguments = JsonMapper.builder().build().readTree(call.arguments());
            assertThat(arguments.get("namespace").asString()).isEqualTo("ci");
            assertThat(arguments.get("limit").asInt()).isEqualTo(3);
        });
        assertThat(turn.usage().inputTokens()).isEqualTo(100);
        assertThat(bodies).as("the tool call is returned, not executed and answered by Spring AI").hasSize(1);
        JsonNode request = JsonMapper.builder().build().readTree(bodies.getFirst());
        assertThat(request.get("system").toString()).contains("system rules {not a template}");
        assertThat(request.get("tools").get(0).get("name").asString()).isEqualTo("search_pipeline_runs");
        assertThat(request.get("tools").get(0).get("input_schema").get("required").get(0).asString()).isEqualTo("namespace");
        assertThat(request.get("tools").get(0).get("input_schema").get("properties").get("namespace").get("enum").get(0).asString())
                .isEqualTo("ci");
        // Spring AI sends only "properties" and "required" of the top level; unknown arguments are refused by the caller.
        assertThat(request.get("tool_choice").get("type").asString()).isEqualTo("auto");
    }

    @Test
    void oneToolPerTurnDisablesParallelToolUse() {
        response = message("end_turn", "[{\"type\": \"text\", \"text\": \"done\"}]");

        client().converse("system", List.of(new UserMessage("q")), List.of(SEARCH), true, true);
        client().converse("system", List.of(new UserMessage("q")), List.of(SEARCH), true);

        JsonNode oneTool = JsonMapper.builder().build().readTree(bodies.get(0)).get("tool_choice");
        assertThat(oneTool.get("type").asString()).isEqualTo("auto");
        assertThat(oneTool.get("disable_parallel_tool_use").asBoolean()).isTrue();
        JsonNode parallel = JsonMapper.builder().build().readTree(bodies.get(1)).get("tool_choice");
        assertThat(parallel.has("disable_parallel_tool_use") && parallel.get("disable_parallel_tool_use").asBoolean()).isFalse();
    }

    @Test
    void sendsEarlierToolCallsAndResultsAndForbidsToolsInAFinalTurn() {
        response = message("end_turn", "[{\"type\": \"text\", \"text\": \"{\\\"answer\\\": \\\"done\\\"}\"}]");
        ToolCall call = new ToolCall("toolu_1", "function", "search_pipeline_runs", "{\"namespace\": \"ci\"}");

        AiResponse turn = client().converse("system", List.of(
                        new UserMessage("Which runs failed?"),
                        AssistantMessage.builder().content("Searching.").toolCalls(List.of(call)).build(),
                        ToolResponseMessage.builder().responses(List.of(new ToolResponse("toolu_1", "search_pipeline_runs",
                                "[tool call 1] Tool failed: not found"))).build()),
                List.of(SEARCH), false);

        assertThat(turn.toolCalls()).isEmpty();
        assertThat(turn.text()).isEqualTo("{\"answer\": \"done\"}");
        JsonNode request = JsonMapper.builder().build().readTree(bodies.getFirst());
        JsonNode messages = request.get("messages");
        assertThat(messages).hasSize(3);
        assertThat(messages.get(1).get("role").asString()).isEqualTo("assistant");
        assertThat(messages.get(1).toString()).contains("\"type\":\"tool_use\"").contains("\"namespace\":\"ci\"");
        JsonNode result = messages.get(2).get("content").get(0);
        assertThat(result.get("type").asString()).isEqualTo("tool_result");
        assertThat(result.get("tool_use_id").asString()).isEqualTo("toolu_1");
        assertThat(result.toString()).contains("Tool failed: not found");
        assertThat(request.get("tool_choice").get("type").asString()).isEqualTo("none");
    }

    @Test
    void aTruncatedTurnIsAnError() {
        response = message("max_tokens", "[{\"type\": \"text\", \"text\": \"partial\"}]");

        AiProviderException error = catchThrowableOfType(AiProviderException.class, () -> client().converse(
                "system", List.of(new UserMessage("q")), List.of(SEARCH), true));

        assertThat(error.category()).isEqualTo(Category.TRUNCATED);
    }

    private AiClient client() {
        return AiClientAnthropicTest.client(null, 30000, "http://127.0.0.1:" + server.getAddress().getPort());
    }

    private static String message(String stopReason, String content) {
        return """
                {"id": "msg_1", "type": "message", "role": "assistant", "model": "model-that-answered", "content": %s,
                 "stop_reason": "%s", "stop_sequence": null,
                 "usage": {"input_tokens": 100, "output_tokens": 45}}""".formatted(content, stopReason);
    }
}
