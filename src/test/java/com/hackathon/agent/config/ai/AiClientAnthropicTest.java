package com.hackathon.agent.config.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.hackathon.agent.config.ai.AiProviderException.Category;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.anthropic.AnthropicChatModel;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs {@link AiClient} through Spring AI's ChatClient and Anthropic chat model, with the real Anthropic SDK, against a
 * local HTTP server; the Anthropic API is never called.
 */
class AiClientAnthropicTest {

    private static final String KEY = "placeholder-key";
    /** Braces must reach the model unchanged, not be read as template variables. */
    private static final AiRequest REQUEST = new AiRequest("the system prompt {\"a\": 1}", "the user prompt {x}",
            Map.of("type", "object", "properties", Map.of("a", Map.of("type", "string")), "required", List.of("a"),
                    "additionalProperties", false));

    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> keys = new CopyOnWriteArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private HttpServer server;
    private int status = 200;
    private String response = message("end_turn", "{\\\"a\\\": \\\"b\\\"}");
    private Map<String, String> headers = Map.of();
    private boolean hang;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/v1/messages", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            keys.add(exchange.getRequestHeaders().getFirst("x-api-key"));
            if (hang) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            headers.forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
    }

    @Test
    void convertsRequestAndResponse() {
        AiResponse answer = client("medium").generate(REQUEST);

        assertThat(answer.text()).isEqualTo("{\"a\": \"b\"}");
        assertThat(answer.provider()).isEqualTo("anthropic");
        assertThat(answer.model()).isEqualTo("model-that-answered");
        // Cached input is part of the input.
        assertThat(answer.usage()).isEqualTo(new AiUsage(100 + 20 + 3, 45));

        JsonNode body = JsonMapper.builder().build().readTree(bodies.getFirst());
        assertThat(body.get("model").stringValue()).isEqualTo("configured-model");
        assertThat(body.get("max_tokens").intValue()).isEqualTo(1234);
        assertThat(body.get("system").toString()).contains("the system prompt {\\\"a\\\": 1}");
        assertThat(body.get("messages").size()).isEqualTo(1);
        assertThat(body.get("messages").get(0).get("content").toString()).contains("the user prompt {x}");
        assertThat(body.get("output_config").get("effort").stringValue()).isEqualTo("medium");
        assertThat(body.get("output_config").get("format").get("type").stringValue()).isEqualTo("json_schema");
        assertThat(body.get("output_config").get("format").get("schema").get("additionalProperties").booleanValue()).isFalse();
        // Not accepted by all models, so never sent.
        assertThat(body.has("temperature")).isFalse();
        assertThat(body.has("thinking")).isFalse();
        assertThat(body.has("tools")).isFalse();
        assertThat(keys).containsExactly(KEY);
    }

    @Test
    void effortIsOptional() {
        client("").generate(REQUEST);

        assertThat(bodies.getFirst()).doesNotContain("effort");
    }

    @ParameterizedTest
    @CsvSource({
            "400, invalid_request_error, INVALID_REQUEST", "401, authentication_error, AUTHENTICATION",
            "402, billing_error, QUOTA_EXCEEDED", "403, permission_error, AUTHENTICATION",
            "404, not_found_error, INVALID_REQUEST", "408, timeout_error, TIMEOUT",
            "413, request_too_large, INVALID_REQUEST", "429, rate_limit_error, RATE_LIMITED",
            "500, api_error, UNAVAILABLE", "503, api_error, UNAVAILABLE", "529, overloaded_error, UNAVAILABLE"})
    void mapsErrorsWithoutRetryingOrExposingDetails(int code, String type, Category expected) {
        status = code;
        response = """
                {"type": "error", "error": {"type": "%s", "message": "secret detail from the user prompt"}}""".formatted(type);

        AiProviderException error = failure();

        assertThat(error.category()).isEqualTo(expected);
        assertThat(error.getMessage()).contains("HTTP " + code).doesNotContain("secret detail").doesNotContain(KEY);
        // SDK retries are off. Spring AI's OkHttp client repeats a 408 once by itself (retryOnConnectionFailure).
        assertThat(bodies).hasSize(code == 408 ? 2 : 1);
    }

    @Test
    void rateLimitCarriesTheRequestedWaitingTime() {
        status = 429;
        headers = Map.of("retry-after", "42");
        response = "{\"type\": \"error\", \"error\": {\"type\": \"rate_limit_error\", \"message\": \"slow down\"}}";

        assertThat(failure().retryAfter()).contains(Duration.ofSeconds(42));
    }

    @Test
    void spendLimitIsNotARateLimit() {
        status = 429;
        headers = Map.of("x-should-retry", "false");
        response = "{\"type\": \"error\", \"error\": {\"type\": \"rate_limit_error\", \"message\": \"spend limit\"}}";

        assertThat(failure().category()).isEqualTo(Category.QUOTA_EXCEEDED);
    }

    @Test
    void timeout() {
        hang = true;

        AiProviderException error = catchThrowableOfType(AiProviderException.class, () -> client("", 1000).generate(REQUEST));

        assertThat(error.category()).isEqualTo(Category.TIMEOUT);
        assertThat(bodies).hasSize(1);
    }

    @Test
    void unreachable() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        AiProviderException error = catchThrowableOfType(AiProviderException.class,
                () -> client("", 30000, "http://127.0.0.1:" + closedPort).generate(REQUEST));

        assertThat(error.category()).isEqualTo(Category.UNAVAILABLE);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"this is not JSON", "{}", "{\"type\": \"message\", \"content\": 5}"})
    void malformedResponse(String body) {
        response = body;

        assertThat(failure().category()).isEqualTo(Category.INVALID_RESPONSE);
    }

    @Test
    void emptyAnswer() {
        response = message("end_turn", "");

        assertThat(failure().category()).isEqualTo(Category.INVALID_RESPONSE);
    }

    @ParameterizedTest
    @CsvSource({"refusal, REFUSED", "max_tokens, TRUNCATED", "model_context_window_exceeded, TRUNCATED"})
    void incompleteAnswersAreRejectedButTheirTokensCounted(String stopReason, Category expected) {
        response = message(stopReason, "{\\\"a\\\":");

        AiProviderException error = failure();

        assertThat(error.category()).isEqualTo(expected);
        assertThat(error.usage()).isEqualTo(new AiUsage(123, 45));
    }

    @Test
    void thinkingIsNotPartOfTheAnswer() {
        response = """
                {"id": "m", "type": "message", "role": "assistant", "model": "model-that-answered", "stop_reason": "end_turn",
                 "stop_sequence": null, "content": [
                   {"type": "thinking", "thinking": "let me think", "signature": "s"}, {"type": "text", "text": "answer", "citations": null}],
                 "usage": {"input_tokens": 1, "output_tokens": 2, "cache_creation_input_tokens": null, "cache_read_input_tokens": null}}""";

        assertThat(client("").generate(REQUEST).text()).isEqualTo("answer");
    }

    @Test
    void nothingSensitiveIsPrinted() {
        assertThat(properties("", 1000).toString()).doesNotContain(KEY).contains("<set>");
        assertThat(REQUEST.toString()).doesNotContain("the user prompt").doesNotContain("the system prompt");
        assertThat(client("").generate(REQUEST).toString()).doesNotContain("{\"a\": \"b\"}");
    }

    private AiProviderException failure() {
        return catchThrowableOfType(AiProviderException.class, () -> client("").generate(REQUEST));
    }

    private AiClient client(String effort) {
        return client(effort, 30000);
    }

    private AiClient client(String effort, int timeoutMs) {
        return client(effort, timeoutMs, "http://127.0.0.1:" + server.getAddress().getPort());
    }

    /** The same model the application creates, pointed at the local server. */
    static AiClient client(String effort, int timeoutMs, String url) {
        AnthropicProperties properties = properties(effort, timeoutMs);
        AnthropicChatModel model = AnthropicChatModel.builder()
                .options(AiChatConfig.anthropicOptions(properties).baseUrl(url).build()).build();
        return new AiClient(model, AiClient.ANTHROPIC, properties);
    }

    private static AnthropicProperties properties(String effort, int timeoutMs) {
        return new AnthropicProperties(KEY, "configured-model", 1234, timeoutMs, effort);
    }

    private static String message(String stopReason, String escapedText) {
        return """
                {"id": "msg_1", "type": "message", "role": "assistant", "model": "model-that-answered",
                 "content": [{"type": "text", "text": "%s", "citations": null}], "stop_reason": "%s", "stop_sequence": null,
                 "usage": {"input_tokens": 100, "output_tokens": 45, "cache_creation_input_tokens": 20,
                           "cache_read_input_tokens": 3}}""".formatted(escapedText, stopReason);
    }
}
