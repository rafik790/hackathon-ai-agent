package com.hackathon.agent.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import org.junit.jupiter.api.Test;

/** Tekton execution Pods are recognized from structured metadata, never from names. */
class TektonPodsTest {

    @Test
    void taskRunPodsAreRecognizedByOwnerReferenceOrLabel() {
        Pod owned = new PodBuilder().withNewMetadata().withName("anything")
                .addNewOwnerReference().withApiVersion("tekton.dev/v1").withKind("TaskRun").withName("run-1").endOwnerReference().endMetadata().build();
        Pod labelled = new PodBuilder().withNewMetadata().withName("anything").addToLabels("tekton.dev/taskRun", "run-1").endMetadata().build();

        assertThat(TektonPods.executionKind(owned)).contains("TaskRun");
        assertThat(TektonPods.executionKind(labelled)).contains("TaskRun");
    }

    @Test
    void affinityAssistantsArePipelineRunPods() {
        Pod assistant = new PodBuilder().withNewMetadata().withName("affinity-assistant-1-0")
                .addToLabels("app.kubernetes.io/component", "affinity-assistant").addToLabels("app.kubernetes.io/part-of", "tekton-pipelines")
                .endMetadata().build();

        assertThat(TektonPods.executionKind(assistant)).contains("AffinityAssistant");
    }

    @Test
    void applicationPodsAndTektonsOwnControllerAreNotExecutionPods() {
        Pod namedLikeABuild = new PodBuilder().withNewMetadata().withName("build-pipeline-task-runner-7c9f").addToLabels("app", "pipeline-task")
                .endMetadata().build();
        Pod otherOwner = new PodBuilder().withNewMetadata().withName("x")
                .addNewOwnerReference().withApiVersion("example.com/v1").withKind("TaskRun").withName("y").endOwnerReference().endMetadata().build();
        Pod controller = new PodBuilder().withNewMetadata().withName("tekton-pipelines-controller-5d9")
                .addToLabels("app.kubernetes.io/part-of", "tekton-pipelines").addToLabels("app.kubernetes.io/component", "controller").endMetadata().build();

        assertThat(TektonPods.isExecutionPod(namedLikeABuild)).isFalse();
        assertThat(TektonPods.isExecutionPod(otherOwner)).isFalse();
        assertThat(TektonPods.isExecutionPod(controller)).isFalse();
        assertThat(TektonPods.isExecutionPod(new Pod())).isFalse();
    }
}
