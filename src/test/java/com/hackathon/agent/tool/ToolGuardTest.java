package com.hackathon.agent.tool;

import static com.hackathon.agent.tool.ToolHarness.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hackathon.agent.config.MonitoringProperties;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.tool.ToolCallRecord.Status;
import com.hackathon.agent.tool.validation.KubernetesName;
import com.hackathon.agent.tool.validation.MonitoredNamespace;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.validation.annotation.Validated;
import tools.jackson.databind.json.JsonMapper;

/**
 * The guard between the model and the @Tool methods: approval, validation, budgets, repetition, redaction and how
 * outcomes are classified, with real Spring AI callbacks and Spring method validation.
 */
public class ToolGuardTest {

    enum Phase { RUNNING, FAILED }

    /** Tools of the test; a proxy validates their arguments, as for the application's @Validated components. */
    @Validated
    public static class TestTools {

        final AtomicInteger calls = new AtomicInteger();

        @Tool(name = "echo", description = "Returns its arguments")
        public Map<String, Object> echo(
                @ToolParam(description = "Object name") @NotNull @KubernetesName String resourceName,
                @ToolParam(description = "Namespace") @NotNull @MonitoredNamespace String namespace,
                @ToolParam(description = "Limit", required = false) @Min(1) @Max(20) Integer limit,
                @ToolParam(description = "Phase", required = false) Phase phase) {
            calls.incrementAndGet();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("resource", resourceName);
            result.put("namespace", namespace);
            result.put("limit", limit);
            result.put("phase", phase);
            return result;
        }

        @Tool(name = "leak", description = "Returns secrets and long text")
        public Map<String, Object> leak() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("message", "failed with password=hunter2secret");
            result.put("nested", List.of(Map.of("token", "ghp_abcdefghijklmnopqrstuvwxyz0123456789")));
            result.put("count", 3);
            result.put("long", "x".repeat(2000));
            return result;
        }

        @Tool(name = "failing", description = "Cannot find its object")
        public Map<String, Object> failing() {
            throw new AgentToolException("Deployment x not found (password=hunter2secret)");
        }

        @Tool(name = "crashing", description = "Has a bug")
        public Map<String, Object> crashing() {
            throw new IllegalStateException("internal detail");
        }

        @Tool(name = "refusing", description = "Refuses a combination of arguments")
        public Map<String, Object> refusing() {
            throw new ToolArgumentException("filters.phase applies only to pods");
        }

        @Tool(name = "slow", description = "Takes longer than a per-tool timeout")
        public Map<String, Object> slow() throws InterruptedException {
            Thread.sleep(30_000);
            return Map.of();
        }

        @Tool(name = "hidden", description = "Exists but is approved for no agent")
        public Map<String, Object> hidden() {
            calls.incrementAndGet();
            return Map.of("hidden", true);
        }
    }

    static final MonitoringProperties MONITORING = new MonitoringProperties(true, 15000, 0, List.of("ci", "staging"), null, 100, null);
    static final TestTools TOOLS = new TestTools();
    static final ToolHarness HARNESS = new ToolHarness(MONITORING, TOOLS);
    static final List<String> APPROVED = List.of("echo", "leak", "failing", "crashing", "refusing");

    private final JsonMapper json = JsonMapper.builder().build();

    @AfterAll
    static void close() {
        HARNESS.close();
    }

    // ---------------------------------------------------------------- discovery and approval

    @Test
    void everyToolMethodIsDiscoveredButOnlyApprovedToolsAreOffered() {
        assertThat(HARNESS.guard().definedTools()).containsExactlyInAnyOrder("echo", "leak", "failing", "crashing", "refusing", "slow", "hidden");

        assertThat(HARNESS.guard().approved(List.of("echo", "missing")))
                .extracting(tool -> tool.getToolDefinition().name()).containsExactly("echo");
    }

    @Test
    @SuppressWarnings("unchecked")
    void definitionsAreStrictAndListTheMonitoredNamespaces() {
        ToolCallback echo = HARNESS.guard().approved(List.of("echo")).getFirst();
        @SuppressWarnings("unchecked")
        Map<String, Object> schema = json.readValue(echo.getToolDefinition().inputSchema(), Map.class);

        assertThat(echo.getToolDefinition().description()).isEqualTo("Returns its arguments");
        assertThat(schema).containsEntry("additionalProperties", false);
        assertThat((List<Object>) schema.get("required")).containsExactlyInAnyOrder("resourceName", "namespace");
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> properties = (Map<String, Map<String, Object>>) schema.get("properties");
        assertThat(properties.get("namespace")).containsEntry("enum", List.of("ci", "staging"));
        assertThat(properties.get("phase")).containsEntry("enum", List.of("RUNNING", "FAILED"));
    }

    @Test
    void anUnapprovedToolIsRefusedEvenThoughItExists() {
        int before = TOOLS.calls.get();
        List<ToolCallRecord> records = new ArrayList<>();
        ToolRun run = ToolHarness.run(List.of("echo"), 10, 6000, records);

        HARNESS.execute(HARNESS.guard().approved(List.of("echo")), run, Map.of(),
                toolCall("1", "hidden", Map.of()), toolCall("2", "kubectl", Map.of("command", "delete pod x")));

        assertThat(records).extracting(ToolCallRecord::status).containsExactly(Status.REJECTED, Status.REJECTED);
        assertThat(records).extracting(ToolCallRecord::known).containsExactly(false, false);
        assertThat(records.getFirst().error()).isEqualTo("Unknown tool 'hidden'; available tools: echo");
        assertThat(TOOLS.calls.get()).isEqualTo(before);
        assertThat(run.toolCalls()).isZero();
    }

    @Test
    void duplicateToolNamesAreAConfigurationError() {
        var provider = MethodToolCallbackProvider.builder().toolObjects(new TestTools()).build();

        assertThatThrownBy(() -> new ToolGuard(List.of(provider, provider), MONITORING, new LogSanitizer()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Duplicate tool");
    }

    @Test
    void toolsRunOnlyInsideAnAgentRun() {
        ToolCallback echo = HARNESS.guard().approved(List.of("echo")).getFirst();

        assertThatThrownBy(() -> echo.call("{\"resourceName\":\"a\",\"namespace\":\"ci\"}"))
                .isInstanceOf(IllegalStateException.class).hasMessage("Agent tools run only inside an agent run");
        assertThatThrownBy(() -> echo.call("{}", new ToolContext(Map.of())))
                .isInstanceOf(IllegalStateException.class);
    }

    // ---------------------------------------------------------------- validation

    static List<Object[]> invalidArguments() {
        return List.of(
                new Object[] {Map.of("namespace", "ci"), "resourceName is required"},
                new Object[] {valid(Map.of("namespace", "kube-system")), "namespace kube-system is not monitored; allowed: ci, staging"},
                new Object[] {valid(Map.of("resourceName", "Bad_Name")), "resourceName must be a Kubernetes object name"},
                new Object[] {valid(Map.of("resourceName", "x; kubectl delete pod --all")), "resourceName must be a Kubernetes object name"},
                new Object[] {valid(Map.of("resourceName", "../etc/passwd")), "resourceName must be a Kubernetes object name"},
                new Object[] {valid(Map.of("resourceName", "a".repeat(254))), "resourceName must be a Kubernetes object name"},
                new Object[] {valid(Map.of("resourceName", " ")), "resourceName must be a non-empty string"},
                new Object[] {valid(Map.of("resourceName", 5)), "resourceName must be a non-empty string"},
                new Object[] {valid(Map.of("phase", "DELETED")), "phase must be one of RUNNING, FAILED"},
                new Object[] {valid(Map.of("limit", 21)), "limit must be less than or equal to 20"},
                new Object[] {valid(Map.of("limit", 2.5)), "limit must be an integer"},
                new Object[] {valid(Map.of("limit", "5")), "limit must be an integer"},
                new Object[] {valid(Map.of("command", "rm -rf /")), "unknown argument 'command'"});
    }

    static Map<String, Object> valid(Map<String, Object> change) {
        Map<String, Object> arguments = new HashMap<>(Map.of("resourceName", "build-1", "namespace", "ci"));
        arguments.putAll(change);
        return arguments;
    }

    @ParameterizedTest
    @MethodSource("invalidArguments")
    void invalidArgumentsAreRefused(Map<String, Object> arguments, String error) {
        int before = TOOLS.calls.get();

        ToolCallRecord call = HARNESS.call("echo", arguments);

        assertThat(call.status()).isEqualTo(Status.REJECTED);
        assertThat(call.error()).startsWith("Invalid arguments: ").contains(error);
        assertThat(call.modelText()).startsWith("Refused: Invalid arguments: ");
        assertThat(TOOLS.calls.get()).as("the tool body did not run").isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"build-1", "a", "demo-app.v2", "x1"})
    void validArgumentsAreTrimmedAndConverted(String name) {
        ToolCallRecord call = HARNESS.call("echo", Map.of("resourceName", " " + name + " ", "namespace", "staging",
                "limit", 5, "phase", "FAILED"));

        assertThat(call.status()).isEqualTo(Status.SUCCEEDED);
        assertThat(call.result()).isEqualTo("{\"resource\":\"" + name + "\",\"namespace\":\"staging\",\"limit\":5,\"phase\":\"FAILED\"}");
    }

    // ---------------------------------------------------------------- results and failures

    @Test
    void resultsAreRedactedAndBounded() {
        ToolCallRecord call = HARNESS.call("leak", Map.of(), 600);

        assertThat(call.status()).isEqualTo(Status.SUCCEEDED);
        assertThat(call.result()).hasSize(600).endsWith(ToolGuard.TRUNCATED).contains("[REDACTED]")
                .doesNotContain("hunter2secret").doesNotContain("ghp_abcdefghijklmnopqrstuvwxyz0123456789");
        assertThat(call.resultChars()).isGreaterThan(600);
    }

    @Test
    void formattingRedactsAndBoundsLikeAToolResult() {
        String text = HARNESS.guard().format(Map.of("message", "password=hunter2secret", "long", "y".repeat(2000)), 600);

        assertThat(text).hasSize(600).endsWith(ToolGuard.TRUNCATED).doesNotContain("hunter2secret");
    }

    @Test
    void toolErrorsBecomeFailuresWithoutInternals() {
        ToolCallRecord failed = HARNESS.call("failing", Map.of());
        ToolCallRecord crashed = HARNESS.call("crashing", Map.of());
        ToolCallRecord refused = HARNESS.call("refusing", Map.of());

        assertThat(failed.status()).isEqualTo(Status.FAILED);
        assertThat(failed.modelText()).startsWith("Tool failed: Deployment x not found").doesNotContain("hunter2secret");
        assertThat(crashed.status()).isEqualTo(Status.FAILED);
        assertThat(crashed.error()).isEqualTo("The tool failed unexpectedly: IllegalStateException");
        assertThat(refused.status()).isEqualTo(Status.REJECTED);
        assertThat(refused.error()).isEqualTo("Invalid arguments: filters.phase applies only to pods");
    }

    // ---------------------------------------------------------------- budget, repetition, conversation

    @Test
    void theBudgetAndRepeatedCallsAreRefused() {
        List<ToolCallRecord> records = new ArrayList<>();
        ToolRun run = ToolHarness.run(APPROVED, 2, 6000, records);
        List<ToolCallback> approved = HARNESS.guard().approved(APPROVED);

        HARNESS.execute(approved, run, Map.of(),
                toolCall("1", "echo", Map.of("resourceName", "a", "namespace", "ci")),
                toolCall("2", "echo", Map.of("namespace", "ci", "resourceName", " a")),
                toolCall("3", "echo", Map.of("resourceName", "b", "namespace", "ci")),
                toolCall("4", "echo", Map.of("resourceName", "c", "namespace", "ci")));

        assertThat(records).extracting(ToolCallRecord::number).containsExactly(1, 2, 3, 4);
        assertThat(records).extracting(ToolCallRecord::status)
                .containsExactly(Status.SUCCEEDED, Status.REJECTED, Status.SUCCEEDED, Status.REJECTED);
        assertThat(records.get(1).error()).contains("already called with the same arguments (call 1)");
        assertThat(records.get(3).error()).isEqualTo("the budget is used up");
        assertThat(run.toolCalls()).isEqualTo(2);
    }

    @Test
    void afterTheDeadlineNoToolRuns() {
        List<ToolCallRecord> records = new ArrayList<>();
        Clock late = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
        ToolRun run = new ToolRun(List.of("echo"), 10, Instant.parse("2026-11-30T00:00:00Z"), late, 6000, "budget",
                call -> {
                    records.add(call);
                    return call.modelText();
                });

        HARNESS.execute(HARNESS.guard().approved(List.of("echo")), run, Map.of(),
                toolCall("1", "echo", Map.of("resourceName", "a", "namespace", "ci")));

        assertThat(records.getFirst().error()).startsWith("the time limit is reached");
    }

    @Test
    void aToolThatExceedsThePerToolTimeoutFailsAndTheRunGoesOn() {
        List<ToolCallRecord> records = new ArrayList<>();
        ToolRun run = new ToolRun(List.of("slow", "echo"), 10, Instant.now().plusSeconds(60), Clock.systemUTC(), 6000, "budget",
                call -> {
                    records.add(call);
                    return call.modelText();
                }, java.time.Duration.ofSeconds(1));

        HARNESS.execute(HARNESS.guard().approved(List.of("slow", "echo")), run, Map.of(), toolCall("1", "slow", Map.of()),
                toolCall("2", "echo", Map.of("resourceName", "a", "namespace", "ci")));

        assertThat(records.get(0).status()).isEqualTo(ToolCallRecord.Status.FAILED);
        assertThat(records.get(0).error()).isEqualTo("The tool did not finish within 1 seconds");
        assertThat(records.get(0).durationMs()).isLessThan(10_000);
        assertThat(records.get(1).status()).isEqualTo(ToolCallRecord.Status.SUCCEEDED);
        assertThat(run.toolCalls()).isEqualTo(2);
    }

    @Test
    void theModelReceivesWhatTheAgentRecorded() {
        List<ToolCallRecord> records = new ArrayList<>();
        ToolRun run = new ToolRun(APPROVED, 10, Instant.now().plusSeconds(60), Clock.systemUTC(), 6000, "budget",
                call -> "[step " + call.number() + "] " + call.modelText());

        List<Message> conversation = HARNESS.execute(HARNESS.guard().approved(APPROVED), run, Map.of(),
                toolCall("t1", "echo", Map.of("resourceName", "a", "namespace", "ci")), toolCall("t2", "failing", Map.of()));

        ToolResponseMessage responses = (ToolResponseMessage) conversation.getLast();
        assertThat(conversation).hasSize(3);
        assertThat(responses.getResponses()).extracting(ToolResponseMessage.ToolResponse::id).containsExactly("t1", "t2");
        assertThat(responses.getResponses()).extracting(ToolResponseMessage.ToolResponse::responseData)
                .containsExactly("[step 1] {\"resource\":\"a\",\"namespace\":\"ci\"}", "[step 2] Tool failed: Deployment x not found (password=[REDACTED]");
        assertThat(records).isEmpty();
    }
}
