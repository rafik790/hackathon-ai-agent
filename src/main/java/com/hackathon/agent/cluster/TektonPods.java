package com.hackathon.agent.cluster;

import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.Pod;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Recognizes Pods that Tekton creates to execute pipelines, from structured metadata only (never from names): the
 * Pod of a TaskRun is owned by the TaskRun ({@code tekton.dev} owner reference) and labelled
 * {@code tekton.dev/taskRun}; the affinity assistant of a PipelineRun is labelled
 * {@code app.kubernetes.io/component=affinity-assistant} and {@code app.kubernetes.io/part-of=tekton-pipelines}.
 * Tekton's own controller and webhook Pods are not execution Pods and stay in application health.
 */
public final class TektonPods {

    public static final String TASK_RUN_LABEL = "tekton.dev/taskRun";
    public static final String PIPELINE_RUN_LABEL = "tekton.dev/pipelineRun";

    private TektonPods() {
    }

    /** "TaskRun" or "AffinityAssistant" for Tekton execution Pods, empty otherwise. */
    public static Optional<String> executionKind(Pod pod) {
        ObjectMeta metadata = pod.getMetadata();
        if (metadata == null) {
            return Optional.empty();
        }
        List<OwnerReference> owners = metadata.getOwnerReferences() == null ? List.of() : metadata.getOwnerReferences();
        boolean ownedByTaskRun = owners.stream().anyMatch(o -> "TaskRun".equals(o.getKind())
                && o.getApiVersion() != null && o.getApiVersion().startsWith("tekton.dev/"));
        Map<String, String> labels = metadata.getLabels() == null ? Map.of() : metadata.getLabels();
        if (ownedByTaskRun || labels.containsKey(TASK_RUN_LABEL)) {
            return Optional.of("TaskRun");
        }
        if ("affinity-assistant".equals(labels.get("app.kubernetes.io/component"))
                && "tekton-pipelines".equals(labels.get("app.kubernetes.io/part-of"))) {
            return Optional.of("AffinityAssistant");
        }
        return Optional.empty();
    }

    public static boolean isExecutionPod(Pod pod) {
        return executionKind(pod).isPresent();
    }
}
