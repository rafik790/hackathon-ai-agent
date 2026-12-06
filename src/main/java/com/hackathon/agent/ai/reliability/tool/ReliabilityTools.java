package com.hackathon.agent.ai.reliability.tool;

import com.hackathon.agent.ai.reliability.model.ReliabilityModel.RunReference;
import com.hackathon.agent.repository.AgentPipelineRunLookup;
import com.hackathon.agent.repository.AgentTaskRunLookup;
import com.hackathon.agent.tool.ToolGuard;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * The tools the reliability agent is allowed to use, and how they are shown to users. Only the tools listed here are
 * offered to the model; any other tool, shared or not, stays unavailable to this agent.
 */
@Component
@ConditionalOnBooleanProperty(name = "agent.reliability.enabled")
public class ReliabilityTools {

    /** Approved tool and the activity shown to users; logs are passed to the model but not stored. */
    record Approved(String activity, boolean sensitiveOutput) {
    }

    static final Map<String, Approved> APPROVED = new TreeMap<>(Map.ofEntries(
            Map.entry("search_pipeline_runs", new Approved("Searched PipelineRuns", false)),
            Map.entry("search_failed_task_runs", new Approved("Searched failed TaskRuns", false)),
            Map.entry("get_failure_analysis", new Approved("Read the AI failure analysis", false)),
            Map.entry("get_failure_patterns", new Approved("Checked recurring failure patterns", false)),
            Map.entry("get_resolution_history", new Approved("Checked resolution history", false)),
            Map.entry("compare_pipeline_runs", new Approved("Compared PipelineRuns", false)),
            Map.entry("get_pipelinerun_details", new Approved("Retrieved PipelineRun details", false)),
            Map.entry("get_taskrun_details", new Approved("Retrieved TaskRun details", false)),
            Map.entry("get_taskrun_logs", new Approved("Read TaskRun logs", true)),
            Map.entry("get_serviceaccount_details", new Approved("Inspected service account permissions", false)),
            Map.entry("get_deployment_status", new Approved("Inspected deployment status", false)),
            Map.entry("get_pod_events", new Approved("Read related Kubernetes events", false)),
            Map.entry("inspect_kubernetes_resources", new Approved("Inspected Kubernetes resources", false))));

    private final List<ToolCallback> tools;
    private final AgentPipelineRunLookup pipelineRuns;
    private final AgentTaskRunLookup taskRuns;

    public ReliabilityTools(ToolGuard guard, AgentPipelineRunLookup pipelineRuns, AgentTaskRunLookup taskRuns) {
        this.tools = guard.approved(APPROVED.keySet());
        this.pipelineRuns = pipelineRuns;
        this.taskRuns = taskRuns;
    }

    /** The approved tools, guarded, as Spring AI tool callbacks. */
    public List<ToolCallback> callbacks() {
        return tools;
    }

    public List<String> names() {
        return tools.stream().map(tool -> tool.getToolDefinition().name()).toList();
    }

    public String activity(String tool, boolean known) {
        return known && APPROVED.containsKey(tool) ? APPROVED.get(tool).activity() : "Requested an unknown tool";
    }

    public boolean sensitiveOutput(String tool) {
        return APPROVED.containsKey(tool) && APPROVED.get(tool).sensitiveOutput();
    }

    /** Stored runs a successful call of a shared Kubernetes tool refers to; the database tools report their own. */
    public List<RunReference> references(String tool, Map<String, Object> arguments) {
        String namespace = String.valueOf(arguments.get("namespace")).strip();
        return switch (tool) {
            case "get_pipelinerun_details" -> pipelineRuns.findFirstByNamespaceAndPipelineRunNameOrderByIdDesc(namespace,
                    text(arguments.get("pipelineRunName"))).map(ReliabilityDataTools::ref).stream().toList();
            case "get_taskrun_details", "get_taskrun_logs" -> taskRuns.findFirstByNamespaceAndTaskRunNameOrderByIdDesc(namespace,
                    text(arguments.get("taskRunName"))).map(ReliabilityDataTools::ref).stream().toList();
            default -> List.of();
        };
    }

    private static String text(Object value) {
        return Optional.ofNullable(value).map(v -> String.valueOf(v).strip()).orElse("");
    }
}
