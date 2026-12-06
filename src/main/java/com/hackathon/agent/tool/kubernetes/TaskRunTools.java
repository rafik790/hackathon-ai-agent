package com.hackathon.agent.tool.kubernetes;

import static com.hackathon.agent.tool.kubernetes.Resources.firstText;
import static com.hackathon.agent.tool.kubernetes.Resources.label;
import static com.hackathon.agent.tool.kubernetes.Resources.list;
import static com.hackathon.agent.tool.kubernetes.Resources.map;
import static com.hackathon.agent.tool.kubernetes.Resources.ordered;
import static com.hackathon.agent.tool.kubernetes.Resources.spec;
import static com.hackathon.agent.tool.kubernetes.Resources.status;
import static com.hackathon.agent.tool.kubernetes.Resources.succeededCondition;
import static com.hackathon.agent.tool.kubernetes.Resources.text;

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
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

/** The details of a TaskRun, live from the cluster. Read-only. */
@Component
@Conditional(AgentToolsCondition.class)
@Validated
public class TaskRunTools {

    private final AgentKubernetesReader reader;

    public TaskRunTools(AgentKubernetesReader reader) {
        this.reader = reader;
    }

    @Tool(name = "get_taskrun_details", description = "Live details of one TaskRun from the cluster: status, task, PipelineRun, Pod name, service account, failure reason, timestamps and the outcome of every step.")
    public Map<String, Object> getTaskRunDetails(
            @ToolParam(description = "TaskRun name") @NotNull @KubernetesName String taskRunName,
            @ToolParam(description = "Monitored Kubernetes namespace") @NotNull @MonitoredNamespace String namespace) {
        return reader.taskRun(namespace, taskRunName)
                .map(TaskRunTools::taskRun)
                .orElseThrow(() -> new AgentToolException("TaskRun " + taskRunName + " not found in the cluster"));
    }

    private static Map<String, Object> taskRun(GenericKubernetesResource resource) {
        Map<?, ?> spec = spec(resource);
        Map<?, ?> status = status(resource);
        Map<String, Object> result = ordered(
                "name", resource.getMetadata().getName(),
                "task", firstText(map(spec.get("taskRef")).get("name"), label(resource, "tekton.dev/task")),
                "pipelineRun", label(resource, "tekton.dev/pipelineRun"),
                "pipelineTask", label(resource, "tekton.dev/pipelineTask"),
                "status", succeededCondition(status),
                "podName", text(status.get("podName")),
                "serviceAccountName", text(spec.get("serviceAccountName")),
                "startTime", text(status.get("startTime")),
                "completionTime", text(status.get("completionTime")),
                "retries", list(status.get("retriesStatus")).size());
        List<Map<String, Object>> steps = new ArrayList<>();
        for (Object item : list(status.get("steps"))) {
            Map<?, ?> step = map(item);
            Map<?, ?> terminated = map(step.get("terminated"));
            Map<?, ?> waiting = map(step.get("waiting"));
            steps.add(ordered("name", text(step.get("name")), "container", text(step.get("container")),
                    "exitCode", terminated.get("exitCode"),
                    "reason", firstText(terminated.get("reason"), waiting.get("reason")),
                    "terminationReason", text(step.get("terminationReason")),
                    "message", firstText(terminated.get("message"), waiting.get("message"))));
        }
        result.put("steps", steps);
        return result;
    }
}
