package com.hackathon.agent.tool.kubernetes;

import static com.hackathon.agent.tool.kubernetes.Resources.label;
import static com.hackathon.agent.tool.kubernetes.Resources.list;
import static com.hackathon.agent.tool.kubernetes.Resources.map;
import static com.hackathon.agent.tool.kubernetes.Resources.ordered;
import static com.hackathon.agent.tool.kubernetes.Resources.params;
import static com.hackathon.agent.tool.kubernetes.Resources.spec;
import static com.hackathon.agent.tool.kubernetes.Resources.status;
import static com.hackathon.agent.tool.kubernetes.Resources.succeededCondition;
import static com.hackathon.agent.tool.kubernetes.Resources.firstText;
import static com.hackathon.agent.tool.kubernetes.Resources.text;

import com.hackathon.agent.entity.PipelineRunEntity;
import com.hackathon.agent.entity.TaskRunEntity;
import com.hackathon.agent.enums.ExecutionStatus;
import com.hackathon.agent.repository.AgentPipelineRunLookup;
import com.hackathon.agent.repository.TaskRunRepository;
import com.hackathon.agent.kubernetes.AgentKubernetesReader;
import com.hackathon.agent.tool.AgentToolException;
import com.hackathon.agent.tool.AgentToolsCondition;
import com.hackathon.agent.tool.validation.KubernetesName;
import com.hackathon.agent.tool.validation.MonitoredNamespace;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import jakarta.validation.constraints.NotNull;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Conditional;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

/**
 * Tools about PipelineRuns: their details and the previous successful run of a pipeline. Live data comes from the
 * cluster, stored data from the monitor's database. Read-only.
 */
@Component
@Conditional(AgentToolsCondition.class)
@Validated
public class PipelineRunTools {

    static final int MAX_PARAMS = 30;
    static final int MAX_TASKS = 30;
    /** Parameters that identify what was built and deployed. */
    private static final Pattern VERSION_PARAM = Pattern.compile("(?i)revision|commit|sha|ref|branch|tag|image|version|url");

    private final AgentKubernetesReader reader;
    private final AgentPipelineRunLookup pipelineRuns;
    private final TaskRunRepository taskRuns;

    public PipelineRunTools(AgentKubernetesReader reader, AgentPipelineRunLookup pipelineRuns, TaskRunRepository taskRuns) {
        this.reader = reader;
        this.pipelineRuns = pipelineRuns;
        this.taskRuns = taskRuns;
    }

    @Tool(name = "get_pipelinerun_details", description = "Live and stored details of one PipelineRun: status, pipeline, parameters (sensitive values removed), timestamps and the status of every task, including the failed ones.")
    public Map<String, Object> getPipelineRunDetails(
            @ToolParam(description = "PipelineRun name") @NotNull @KubernetesName String pipelineRunName,
            @ToolParam(description = "Monitored Kubernetes namespace") @NotNull @MonitoredNamespace String namespace) {
        Map<String, Object> result = reader.pipelineRun(namespace, pipelineRunName)
                .map(PipelineRunTools::pipelineRun)
                .orElseGet(() -> ordered("note", "The PipelineRun no longer exists in the cluster; only stored data is shown."));
        PipelineRunEntity stored = pipelineRuns.findFirstByNamespaceAndPipelineRunNameOrderByIdDesc(namespace, pipelineRunName).orElse(null);
        if (stored == null && result.containsKey("note")) {
            throw new AgentToolException("PipelineRun " + pipelineRunName + " not found");
        }
        if (stored != null) {
            result.putIfAbsent("pipeline", stored.getPipelineName());
            result.putIfAbsent("startTime", stored.getStartTime());
            result.putIfAbsent("completionTime", stored.getCompletionTime());
            result.put("tasks", taskRuns.findByPipelineRun(stored.getPipelineRunUid(), stored.getNamespace(),
                    stored.getPipelineRunName()).stream().limit(MAX_TASKS).map(PipelineRunTools::storedTask).toList());
        }
        return result;
    }

    @Tool(name = "get_previous_successful_pipelinerun", description = "The most recent successful run of a pipeline, its task statuses and, if still in the cluster, the parameters that identify what was built (revision, image), for comparison with the failed run.")
    public Map<String, Object> getPreviousSuccessfulPipelineRun(
            @ToolParam(description = "Pipeline name (not the PipelineRun name)") @NotNull @KubernetesName String pipelineName,
            @ToolParam(description = "Monitored Kubernetes namespace") @NotNull @MonitoredNamespace String namespace) {
        PipelineRunEntity run = pipelineRuns.findFirstByNamespaceAndPipelineNameAndStatusOrderByCompletionTimeDescIdDesc(
                        namespace, pipelineName, ExecutionStatus.SUCCEEDED)
                .orElseThrow(() -> new AgentToolException("No successful run of pipeline " + pipelineName + " is stored"));
        Map<String, Object> result = ordered("pipelineRun", run.getPipelineRunName(), "pipeline", run.getPipelineName(),
                "startTime", run.getStartTime(), "completionTime", run.getCompletionTime(), "durationMs", run.getDurationMs());
        result.put("tasks", taskRuns.findByPipelineRun(run.getPipelineRunUid(), run.getNamespace(), run.getPipelineRunName())
                .stream().limit(MAX_TASKS).map(PipelineRunTools::storedTask).toList());
        try {
            reader.pipelineRun(run.getNamespace(), run.getPipelineRunName()).ifPresentOrElse(
                    resource -> result.put("versionParameters", params(spec(resource).get("params"), MAX_PARAMS).stream()
                            .filter(p -> VERSION_PARAM.matcher((String) p.get("name")).find()).toList()),
                    () -> result.put("note", "The run no longer exists in the cluster; its parameters are unknown."));
        } catch (AgentToolException e) {
            result.put("note", e.getMessage());
        }
        return result;
    }

    private static Map<String, Object> pipelineRun(GenericKubernetesResource resource) {
        Map<?, ?> spec = spec(resource);
        Map<?, ?> status = status(resource);
        Map<String, Object> result = ordered(
                "name", resource.getMetadata().getName(),
                "pipeline", firstText(map(spec.get("pipelineRef")).get("name"), label(resource, "tekton.dev/pipeline")),
                "status", succeededCondition(status),
                "startTime", text(status.get("startTime")),
                "completionTime", text(status.get("completionTime")),
                "serviceAccountName", firstText(map(spec.get("taskRunTemplate")).get("serviceAccountName"), spec.get("serviceAccountName")));
        result.put("params", params(spec.get("params"), MAX_PARAMS));
        List<Map<String, Object>> children = new ArrayList<>();
        for (Object child : list(status.get("childReferences"))) {
            Map<?, ?> reference = map(child);
            if (children.size() < MAX_TASKS) {
                children.add(ordered("kind", text(reference.get("kind")), "name", text(reference.get("name")),
                        "pipelineTask", text(reference.get("pipelineTaskName"))));
            }
        }
        result.put("childRuns", children);
        return result;
    }

    private static Map<String, Object> storedTask(TaskRunEntity task) {
        return ordered("taskRun", task.getTaskRunName(), "task", task.getTaskName(), "status", task.getStatus().name(),
                "failureReason", task.getFailureReason(), "failureMessage", task.getFailureMessage());
    }

}
