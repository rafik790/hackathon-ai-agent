package com.hackathon.agent.ai.reliability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.hackathon.agent.ai.reliability.tool.ReliabilityQueries;
import com.hackathon.agent.ai.reliability.tool.ReliabilityDataTools;
import com.hackathon.agent.ai.reliability.tool.ReliabilityTools;
import com.hackathon.agent.config.MonitoringProperties;
import com.hackathon.agent.kubernetes.AgentKubernetesReader;
import com.hackathon.agent.repository.AgentPipelineRunLookup;
import com.hackathon.agent.repository.AgentTaskRunLookup;
import com.hackathon.agent.ai.pattern.repository.FailurePatternAnalysisRepository;
import com.hackathon.agent.repository.TaskRunRepository;
import com.hackathon.agent.resolution.service.ResolutionService;
import com.hackathon.agent.ai.analysis.service.FailureAnalysisQueryService;
import com.hackathon.agent.tool.ToolCallRecord;
import com.hackathon.agent.tool.ToolCallRecord.Status;
import com.hackathon.agent.tool.ToolGuardTest;
import com.hackathon.agent.tool.ToolHarness;
import com.hackathon.agent.tool.kubernetes.ClusterTools;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.tool.ToolCallback;
import tools.jackson.databind.json.JsonMapper;

/**
 * The reliability agent's allowlist and the definitions and argument validation of its database tools, run through
 * the shared tool guard; the tool bodies are covered by the agent's integration test.
 */
class ReliabilityToolsTest {

    static final ReliabilityAgentProperties PROPERTIES = new ReliabilityAgentProperties(true, 10, 10, 60, 600, 300, 40000, 2000, 1000, 600);

    static final MonitoringProperties MONITORING = monitoring();
    static final ToolHarness HARNESS = new ToolHarness(MONITORING,
            new ReliabilityDataTools(mock(ReliabilityQueries.class), mock(ResolutionService.class), MONITORING,
                    mock(AgentTaskRunLookup.class), mock(AgentPipelineRunLookup.class), mock(TaskRunRepository.class),
                    mock(FailureAnalysisQueryService.class), mock(FailurePatternAnalysisRepository.class), Clock.systemUTC()),
            new ClusterTools(mock(AgentKubernetesReader.class)),
            new ToolGuardTest.TestTools());
    static final ReliabilityTools TOOLS = new ReliabilityTools(HARNESS.guard(), mock(AgentPipelineRunLookup.class),
            mock(AgentTaskRunLookup.class));

    static MonitoringProperties monitoring() {
        return new MonitoringProperties(true, 15000, 5000, List.of("ci", "staging"), null, 200,
                new MonitoringProperties.Tekton("tekton.dev", "v1"));
    }

    @AfterAll
    static void close() {
        HARNESS.close();
    }

    @Test
    void onlyApprovedToolsAreOffered() {
        assertThat(HARNESS.guard().definedTools()).contains("echo", "hidden", "search_pipeline_runs", "get_pod_events");

        assertThat(TOOLS.names()).containsExactlyInAnyOrder("compare_pipeline_runs", "get_deployment_status",
                "get_failure_analysis", "get_failure_patterns", "get_pod_events", "get_resolution_history",
                "get_serviceaccount_details", "search_failed_task_runs", "search_pipeline_runs")
                .doesNotContain("echo", "hidden");
        assertThat(TOOLS.activity("get_pod_events", true)).isEqualTo("Read related Kubernetes events");
        assertThat(TOOLS.activity("echo", false)).isEqualTo("Requested an unknown tool");
        assertThat(TOOLS.sensitiveOutput("get_taskrun_logs")).isTrue();
        assertThat(TOOLS.sensitiveOutput("search_pipeline_runs")).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void definitionsAreStrictSchemasWithTheMonitoredNamespaces() {
        ToolCallback search = TOOLS.callbacks().stream().filter(t -> t.getToolDefinition().name().equals("search_failed_task_runs"))
                .findFirst().orElseThrow();
        Map<String, Object> schema = JsonMapper.builder().build().readValue(search.getToolDefinition().inputSchema(), Map.class);
        Map<String, Map<String, Object>> properties = (Map<String, Map<String, Object>>) schema.get("properties");

        assertThat(schema).containsEntry("type", "object").containsEntry("additionalProperties", false);
        assertThat((List<?>) schema.getOrDefault("required", List.of())).isEmpty();
        assertThat(properties).doesNotContainKey("toolContext").doesNotContainKey("context");
        assertThat(properties.get("namespace")).containsEntry("enum", List.of("ci", "staging"));
        assertThat((List<String>) properties.get("category").get("enum")).contains("COMPILATION", "UNKNOWN");
        assertThat((List<String>) properties.get("resolutionStatus").get("enum")).contains("OPEN", "RESOLVED");
    }

    static List<Object[]> invalidArguments() {
        return List.of(
                new Object[] {"get_failure_analysis", Map.of("namespace", "ci"), "taskRunName is required"},
                new Object[] {"get_failure_analysis", Map.of("taskRunName", "x", "namespace", "kube-system"), "namespace kube-system is not monitored"},
                new Object[] {"get_failure_analysis", Map.of("taskRunName", "Bad_Name", "namespace", "ci"), "taskRunName must be a Kubernetes object name"},
                new Object[] {"get_failure_analysis", Map.of("taskRunName", "x; kubectl delete pod --all", "namespace", "ci"), "taskRunName must be a Kubernetes object name"},
                new Object[] {"search_pipeline_runs", Map.of("status", "DELETED"), "status must be one of"},
                new Object[] {"search_pipeline_runs", Map.of("limit", 21), "limit must be less than or equal to 20"},
                new Object[] {"search_pipeline_runs", Map.of("limit", 2.5), "limit must be an integer"},
                new Object[] {"search_pipeline_runs", Map.of("limit", "5"), "limit must be an integer"},
                new Object[] {"search_failed_task_runs", Map.of("text", "'; drop table task_run; --"), "text has an invalid format"},
                new Object[] {"compare_pipeline_runs", Map.of("pipelineRunNames", List.of("a"), "namespace", "ci"), "pipelineRunNames size must be between 2 and 3"},
                new Object[] {"compare_pipeline_runs", Map.of("pipelineRunNames", List.of("a", "B!"), "namespace", "ci"), "must be a Kubernetes object name"},
                new Object[] {"search_pipeline_runs", Map.of("command", "rm -rf /"), "unknown argument 'command'"});
    }

    @ParameterizedTest
    @MethodSource("invalidArguments")
    void invalidArgumentsAreRefusedBeforeTheToolRuns(String tool, Map<String, Object> arguments, String error) {
        ToolCallRecord call = HARNESS.call(tool, new HashMap<>(arguments));

        assertThat(call.status()).isEqualTo(Status.REJECTED);
        assertThat(call.error()).startsWith("Invalid arguments: ").contains(error);
    }
}
