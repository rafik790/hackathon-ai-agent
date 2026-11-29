package com.hackathon.agent.cluster;

import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeCondition;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodCondition;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentCondition;
import io.fabric8.kubernetes.api.model.apps.ReplicaSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobCondition;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * How the Kubernetes page and the Overview read status. Pod phase and Pod readiness are separate: a Running Pod is
 * ready only when its Ready condition is True. A workload is ready when its ready replicas reach the desired ones.
 */
public final class ClusterStatus {

    private ClusterStatus() {
    }

    // ---------------------------------------------------------------- pods

    public static String phase(Pod pod) {
        return pod.getStatus() == null || pod.getStatus().getPhase() == null ? "Unknown" : pod.getStatus().getPhase();
    }

    /** The Ready condition, not the phase. */
    public static boolean ready(Pod pod) {
        return pod.getStatus() != null && pod.getStatus().getConditions() != null && pod.getStatus().getConditions().stream()
                .filter(c -> "Ready".equals(c.getType())).map(PodCondition::getStatus).anyMatch("True"::equals);
    }

    public static List<ContainerStatus> containers(Pod pod) {
        return pod.getStatus() == null || pod.getStatus().getContainerStatuses() == null ? List.of() : pod.getStatus().getContainerStatuses();
    }

    public static String readyContainers(Pod pod) {
        List<ContainerStatus> containers = containers(pod);
        return containers.stream().filter(c -> Boolean.TRUE.equals(c.getReady())).count() + "/" + containers.size();
    }

    public static int restarts(Pod pod) {
        return containers(pod).stream().mapToInt(c -> zero(c.getRestartCount())).sum();
    }

    /** Application health of a Pod: Succeeded is done, Running must be ready, anything else is unhealthy. */
    public static boolean healthy(Pod pod) {
        String phase = phase(pod);
        return "Succeeded".equals(phase) || ("Running".equals(phase) && ready(pod));
    }

    /** The most telling reason: a waiting or terminated container reason, the Pod reason, or the readiness state. */
    public static String reason(Pod pod) {
        for (ContainerStatus c : containers(pod)) {
            if (c.getState() != null && c.getState().getWaiting() != null && c.getState().getWaiting().getReason() != null) {
                return c.getName() + ": " + c.getState().getWaiting().getReason();
            }
        }
        for (ContainerStatus c : containers(pod)) {
            if (c.getState() != null && c.getState().getTerminated() != null && c.getState().getTerminated().getExitCode() != null
                    && c.getState().getTerminated().getExitCode() != 0) {
                return c.getName() + ": " + c.getState().getTerminated().getReason() + " (exit " + c.getState().getTerminated().getExitCode() + ")";
            }
        }
        if (pod.getStatus() != null && pod.getStatus().getReason() != null) {
            return pod.getStatus().getReason();
        }
        if ("Pending".equals(phase(pod)) && pod.getStatus() != null && pod.getStatus().getConditions() != null) {
            Optional<PodCondition> unscheduled = pod.getStatus().getConditions().stream()
                    .filter(c -> "PodScheduled".equals(c.getType()) && "False".equals(c.getStatus())).findFirst();
            if (unscheduled.isPresent()) {
                return Objects.requireNonNullElse(unscheduled.get().getReason(), "Unschedulable");
            }
        }
        return "Running".equals(phase(pod)) && !ready(pod) ? "Not ready (" + readyContainers(pod) + " containers ready)" : null;
    }

    // ---------------------------------------------------------------- workloads

    public static int desired(Deployment d) {
        return d.getSpec() == null || d.getSpec().getReplicas() == null ? 1 : d.getSpec().getReplicas();
    }

    public static int readyReplicas(Deployment d) {
        return d.getStatus() == null ? 0 : zero(d.getStatus().getReadyReplicas());
    }

    public static int available(Deployment d) {
        return d.getStatus() == null ? 0 : zero(d.getStatus().getAvailableReplicas());
    }

    public static int unavailable(Deployment d) {
        int reported = d.getStatus() == null ? 0 : zero(d.getStatus().getUnavailableReplicas());
        return Math.max(reported, Math.max(0, desired(d) - available(d)));
    }

    public static boolean isReady(Deployment d) {
        return readyReplicas(d) >= desired(d);
    }

    public static Optional<DeploymentCondition> condition(Deployment d, String type) {
        return d.getStatus() == null || d.getStatus().getConditions() == null ? Optional.empty()
                : d.getStatus().getConditions().stream().filter(c -> type.equals(c.getType())).findFirst();
    }

    /** The condition that explains an unready Deployment, e.g. ProgressDeadlineExceeded or MinimumReplicasUnavailable. */
    public static String reason(Deployment d) {
        Optional<DeploymentCondition> bad = d.getStatus() == null || d.getStatus().getConditions() == null ? Optional.empty()
                : d.getStatus().getConditions().stream().filter(c -> !"True".equals(c.getStatus())).findFirst();
        return bad.map(c -> c.getType() + "=" + c.getStatus() + (c.getReason() == null ? "" : " (" + c.getReason() + ")"))
                .orElse(isReady(d) ? null : "Ready replicas below desired");
    }

    public static int desired(StatefulSet s) {
        return s.getSpec() == null || s.getSpec().getReplicas() == null ? 1 : s.getSpec().getReplicas();
    }

    public static int readyReplicas(StatefulSet s) {
        return s.getStatus() == null ? 0 : zero(s.getStatus().getReadyReplicas());
    }

    public static int desired(ReplicaSet r) {
        return r.getSpec() == null || r.getSpec().getReplicas() == null ? 1 : r.getSpec().getReplicas();
    }

    public static int readyReplicas(ReplicaSet r) {
        return r.getStatus() == null ? 0 : zero(r.getStatus().getReadyReplicas());
    }

    public static int desired(DaemonSet d) {
        return d.getStatus() == null ? 0 : zero(d.getStatus().getDesiredNumberScheduled());
    }

    public static int readyReplicas(DaemonSet d) {
        return d.getStatus() == null ? 0 : zero(d.getStatus().getNumberReady());
    }

    // ---------------------------------------------------------------- nodes, jobs, events

    public static boolean ready(Node node) {
        return node.getStatus() != null && node.getStatus().getConditions() != null && node.getStatus().getConditions().stream()
                .filter(c -> "Ready".equals(c.getType())).map(NodeCondition::getStatus).anyMatch("True"::equals);
    }

    /** Conditions other than Ready that are True, e.g. MemoryPressure. */
    public static List<String> pressures(Node node) {
        return node.getStatus() == null || node.getStatus().getConditions() == null ? List.of() : node.getStatus().getConditions().stream()
                .filter(c -> !"Ready".equals(c.getType()) && "True".equals(c.getStatus())).map(NodeCondition::getType).toList();
    }

    public static Optional<JobCondition> condition(Job job, String type) {
        return job.getStatus() == null || job.getStatus().getConditions() == null ? Optional.empty()
                : job.getStatus().getConditions().stream().filter(c -> type.equals(c.getType()) && "True".equals(c.getStatus())).findFirst();
    }

    /** SUCCEEDED (Complete), FAILED (Failed), ACTIVE (running Pods) or PENDING. */
    public static String status(Job job) {
        if (condition(job, "Complete").isPresent()) {
            return "SUCCEEDED";
        }
        if (condition(job, "Failed").isPresent()) {
            return "FAILED";
        }
        return job.getStatus() != null && zero(job.getStatus().getActive()) > 0 ? "ACTIVE" : "PENDING";
    }

    public static Instant lastSeen(Event event) {
        return parse(event.getLastTimestamp(), event.getEventTime() == null ? null : event.getEventTime().getTime(), event.getFirstTimestamp(),
                event.getMetadata() == null ? null : event.getMetadata().getCreationTimestamp());
    }

    public static Instant firstSeen(Event event) {
        return parse(event.getFirstTimestamp(), event.getEventTime() == null ? null : event.getEventTime().getTime(), event.getLastTimestamp());
    }

    public static Instant created(HasMetadata item) {
        return item.getMetadata() == null ? null : parse(item.getMetadata().getCreationTimestamp());
    }

    static Instant parse(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                try {
                    return Instant.parse(value);
                } catch (DateTimeParseException e) {
                    // next
                }
            }
        }
        return null;
    }

    public static String name(HasMetadata item) {
        return item.getMetadata() == null ? null : item.getMetadata().getName();
    }

    public static String namespace(HasMetadata item) {
        return item.getMetadata() == null ? null : item.getMetadata().getNamespace();
    }

    static int zero(Integer value) {
        return value == null ? 0 : value;
    }
}
