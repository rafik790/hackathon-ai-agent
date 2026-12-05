package com.hackathon.agent.ai.reliability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hackathon.agent.config.MonitoringProperties;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.ToolCallStatus;
import com.hackathon.agent.ai.reliability.tool.ReliabilityTool;
import com.hackathon.agent.ai.reliability.tool.ReliabilityTool.Parameter;
import com.hackathon.agent.ai.reliability.tool.ReliabilityToolException;
import com.hackathon.agent.ai.reliability.tool.ReliabilityToolRegistry;
import com.hackathon.agent.ai.reliability.tool.ReliabilityToolRegistry.Outcome;
import com.hackathon.agent.ai.reliability.tool.ReliabilityToolRegistry.Validation;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.json.JsonMapper;

/** Tool definitions, argument validation and result handling of the registry, without Spring. */
class ReliabilityToolRegistryTest {

    static final ReliabilityAgentProperties PROPERTIES = new ReliabilityAgentProperties(true, 10, 10, 60, 600, 300, 40000, 2000, 1000, 600);

    record FakeTool(String name, List<Parameter> parameters, boolean sensitiveOutput, Function<Arguments, Result> body)
            implements ReliabilityTool {

        @Override
        public String description() {
            return "Fake " + name;
        }

        @Override
        public String activity() {
            return "Ran " + name;
        }

        @Override
        public Result execute(Arguments arguments) {
            return body.apply(arguments);
        }
    }

    static final FakeTool SEARCH = new FakeTool("search_things", List.of(
            Parameter.name("taskRunName", "TaskRun", true), Parameter.namespace(true),
            Parameter.choice("status", "Status", List.of("FAILED", "SUCCEEDED")), Parameter.integer("limit", "Limit", 1, 20),
            Parameter.text("text", "Words"), Parameter.names("runs", "Runs", 2, 3)), false, a -> ReliabilityTool.Result.of(a.values()));

    final MonitoringProperties monitoring = monitoring();
    final ReliabilityToolRegistry registry = new ReliabilityToolRegistry(List.of(SEARCH), monitoring, new LogSanitizer(), PROPERTIES);

    static MonitoringProperties monitoring() {
        return new MonitoringProperties(true, 15000, 5000, List.of("ci", "staging"), null, 200,
                new MonitoringProperties.Tekton("tekton.dev", "v1"));
    }

    @Test
    void definitionsAreStrictSchemasWithTheMonitoredNamespaces() {
        ToolDefinition definition = registry.toolCallbacks().getFirst().getToolDefinition();
        @SuppressWarnings("unchecked")
        Map<String, Object> schema = JsonMapper.builder().build().readValue(definition.inputSchema(), Map.class);

        assertThat(definition.name()).isEqualTo("search_things");
        assertThat(schema).containsEntry("type", "object").containsEntry("additionalProperties", false)
                .containsEntry("required", List.of("taskRunName", "namespace", "runs"));
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> properties = (Map<String, Map<String, Object>>) schema.get("properties");
        assertThat(properties.get("namespace")).containsEntry("enum", List.of("ci", "staging"));
        assertThat(properties.get("status")).containsEntry("enum", List.of("FAILED", "SUCCEEDED"));
        assertThat(properties.get("taskRunName").get("pattern")).asString().startsWith("^[a-z0-9]");
        assertThat(properties.get("limit")).containsEntry("minimum", 1).containsEntry("maximum", 20);
        assertThat(properties.get("runs")).containsEntry("minItems", 2).containsEntry("maxItems", 3);
    }

    static List<Object[]> invalidArguments() {
        return List.of(
                new Object[] {Map.of("namespace", "ci", "runs", List.of("a", "b")), "taskRunName is required"},
                new Object[] {valid(Map.of("namespace", "kube-system")), "namespace kube-system is not monitored"},
                new Object[] {valid(Map.of("taskRunName", "Bad_Name")), "taskRunName has an invalid format"},
                new Object[] {valid(Map.of("taskRunName", "x; kubectl delete pod --all")), "taskRunName has an invalid format"},
                new Object[] {valid(Map.of("status", "RUNNING")), "status must be one of FAILED, SUCCEEDED"},
                new Object[] {valid(Map.of("limit", 21)), "limit must be an integer from 1 to 20"},
                new Object[] {valid(Map.of("limit", 2.5)), "limit must be an integer"},
                new Object[] {valid(Map.of("limit", "5")), "limit must be an integer"},
                new Object[] {valid(Map.of("text", "'; drop table task_run; --")), "text has an invalid format"},
                new Object[] {valid(Map.of("runs", List.of("a"))), "runs must be a list of 2 to 3 names"},
                new Object[] {valid(Map.of("runs", List.of("a", "a"))), "runs must not repeat a name"},
                new Object[] {valid(Map.of("runs", List.of("a", "B!"))), "runs must contain Kubernetes object names only"},
                new Object[] {valid(Map.of("command", "rm -rf /")), "unknown argument 'command'"});
    }

    static Map<String, Object> valid(Map<String, Object> change) {
        Map<String, Object> arguments = new HashMap<>(Map.of("taskRunName", "build-x", "namespace", "ci", "runs", List.of("a", "b")));
        arguments.putAll(change);
        return arguments;
    }

    @ParameterizedTest
    @MethodSource("invalidArguments")
    void invalidArgumentsAreRefusedBeforeTheToolRuns(Map<String, Object> arguments, String error) {
        Validation validation = registry.validate(SEARCH, arguments);

        assertThat(validation.arguments()).isNull();
        assertThat(validation.error()).startsWith("Invalid arguments: ").contains(error);
    }

    @Test
    void validArgumentsAreTrimmedAndTyped() {
        Validation validation = registry.validate(SEARCH, valid(Map.of("namespace", " staging ", "limit", 5L, "text", "image pull")));

        assertThat(validation.error()).isNull();
        assertThat(validation.arguments().string("namespace")).isEqualTo("staging");
        assertThat(validation.arguments().integer("limit")).isEqualTo(5);
        assertThat(validation.arguments().strings("runs")).containsExactly("a", "b");
    }

    @Test
    void resultsAreRedactedBoundedAndConvertedToJson() {
        FakeTool tool = new FakeTool("big_result", List.of(), false, a -> ReliabilityTool.Result.of(Map.of(
                "message", "token=abcdefsecret123 failed", "record", new ToolInfo("x", 3), "long", "y".repeat(2000))));
        ReliabilityToolRegistry big = new ReliabilityToolRegistry(List.of(tool), monitoring, new LogSanitizer(), PROPERTIES);

        Outcome outcome = big.execute(tool, new ReliabilityTool.Arguments(Map.of()));

        assertThat(outcome.status()).isEqualTo(ToolCallStatus.SUCCEEDED);
        assertThat(outcome.content()).doesNotContain("abcdefsecret123").hasSize(600).endsWith("...[truncated]");
        assertThat(outcome.stored()).hasSize(300);
        assertThat(outcome.resultChars()).isGreaterThan(600);
    }

    record ToolInfo(String name, int count) {
    }

    @Test
    void sensitiveOutputIsPassedToTheModelButOnlySummarizedForStorage() {
        FakeTool logs = new FakeTool("read_logs", List.of(), true, a -> ReliabilityTool.Result.of(Map.of("log", "error at line 3")));
        ReliabilityToolRegistry withLogs = new ReliabilityToolRegistry(List.of(logs), monitoring, new LogSanitizer(), PROPERTIES);

        Outcome outcome = withLogs.execute(logs, new ReliabilityTool.Arguments(Map.of()));

        assertThat(outcome.content()).contains("error at line 3");
        assertThat(outcome.stored()).doesNotContain("error at line 3").contains("not stored");
    }

    @Test
    void toolErrorsBecomeFailedOutcomesWithoutInternals() {
        FakeTool failing = new FakeTool("failing_tool", List.of(), false, a -> {
            throw new ReliabilityToolException("Deployment x not found (password=hunter2secret)");
        });
        FakeTool crashing = new FakeTool("crashing_tool", List.of(), false, a -> {
            throw new IllegalStateException("internal detail");
        });
        ReliabilityToolRegistry tools = new ReliabilityToolRegistry(List.of(failing, crashing), monitoring, new LogSanitizer(), PROPERTIES);

        Outcome failed = tools.execute(failing, new ReliabilityTool.Arguments(Map.of()));
        Outcome crashed = tools.execute(crashing, new ReliabilityTool.Arguments(Map.of()));

        assertThat(failed.status()).isEqualTo(ToolCallStatus.FAILED);
        assertThat(failed.content()).startsWith("Tool failed: Deployment x not found").doesNotContain("hunter2secret");
        assertThat(crashed.content()).isEqualTo("Tool failed: The tool failed unexpectedly (IllegalStateException)");
        assertThat(crashed.references()).isEmpty();
    }

    @Test
    void toolNamesMustBeUniqueAndPlain() {
        assertThatThrownBy(() -> new ReliabilityToolRegistry(List.of(SEARCH, SEARCH), monitoring, new LogSanitizer(), PROPERTIES))
                .isInstanceOf(IllegalStateException.class);
        FakeTool odd = new FakeTool("Run Shell", List.of(), false, a -> null);
        assertThatThrownBy(() -> new ReliabilityToolRegistry(List.of(odd), monitoring, new LogSanitizer(), PROPERTIES))
                .isInstanceOf(IllegalStateException.class);
        assertThat(registry.find("unknown")).isEmpty();
        assertThat(registry.find(null)).isEmpty();
    }
}
