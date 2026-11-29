package com.hackathon.agent.cluster.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Responses of {@code /api/v1/kubernetes}: live, read-only cluster state. */
public final class ClusterDtos {

    private ClusterDtos() {
    }

    /**
     * Health of application workloads in all namespaces ({@code namespace} null) or one. Tekton execution Pods (TaskRun
     * Pods, PipelineRun affinity assistants) are excluded and counted separately. A section that could not be read
     * has its {@code error}; {@code issues} lists every unread or incomplete list.
     */
    public record ClusterHealth(String scope, String namespace, Instant retrievedAt, PodSummary pods, DeploymentSummary deployments,
                                NodeSummary nodes, WarningSummary warnings, List<DeploymentReadiness> deploymentReadiness,
                                List<NamespaceWorkloads> namespaces, List<UnhealthyWorkload> unhealthyWorkloads, int unhealthyWorkloadCount,
                                List<Issue> issues) {
    }

    /**
     * Pods by phase; {@code ready} counts Pods whose Ready condition is True and {@code runningNotReady} the Running
     * ones whose condition is not. {@code tektonExcluded} execution Pods are not in the other numbers.
     */
    public record PodSummary(long total, long running, long pending, long failed, long succeeded, long unknown, long ready,
                             long runningNotReady, long tektonExcluded, String error) {
    }

    public record DeploymentSummary(long total, long ready, long unready, long desiredReplicas, long readyReplicas,
                                    long unavailableReplicas, String error) {
    }

    public record NodeSummary(long total, long ready, long notReady, String error) {
    }

    /** Warning events seen within {@code windowMinutes}; events about Tekton runs and their Pods are excluded. */
    public record WarningSummary(int windowMinutes, long count, long tektonExcluded, List<Count> byReason, List<Count> byNamespace,
                                 String error) {
    }

    public record Count(String name, long count) {
    }

    public record DeploymentReadiness(String namespace, String name, int desired, int ready, int available, int unavailable) {
    }

    /** Application Pods of a namespace and how many are unhealthy, with unready Deployments and warnings there. */
    public record NamespaceWorkloads(String namespace, long pods, long healthyPods, long unhealthyPods, long unreadyDeployments,
                                     long warnings) {
    }

    /** @param replicas ready/desired for workloads, ready containers for Pods */
    public record UnhealthyWorkload(String kind, String namespace, String name, String status, String replicas, String reason) {
    }

    /** @param forbidden whether it is a missing permission (see the RBAC reference) */
    public record Issue(String section, String message, boolean forbidden) {
    }

    /** One point of the stored health history. */
    public record HealthPoint(Instant at, long pods, long unhealthyPods, long failedPods, long pendingPods, long runningNotReadyPods,
                              long unreadyDeployments, long warnings, long unhealthyWorkloads) {
    }

    /** @param intervalMinutes snapshot interval; empty when history is not collected or nothing was stored yet */
    public record HealthTrend(String scope, Instant from, Instant to, long intervalMinutes, boolean collecting, List<HealthPoint> points) {
    }

    /** @param source "cluster" when listed from the cluster, "monitored" when listing namespaces is not permitted */
    public record NamespaceList(List<String> namespaces, String source, String error) {
    }

    /**
     * One page of a resource type.
     *
     * @param clusterScoped nodes and namespaces: the namespace filter does not apply to them
     * @param complete      false when the list was cut at the configured maximum or could not be read
     * @param statusOptions values the status filter accepts for this type
     */
    public record ResourcePage(String type, String scope, boolean clusterScoped, List<ResourceRow> items, long totalElements, int page,
                               int size, boolean complete, String error, boolean forbidden, Instant retrievedAt,
                               List<String> statusOptions) {
    }

    /**
     * @param status     the badge value, e.g. RUNNING, READY, DEGRADED, WARNING
     * @param ready      ready/desired or ready containers, where it applies
     * @param attributes type-specific columns, e.g. node and restarts of a Pod
     */
    public record ResourceRow(String name, String namespace, String status, String ready, Instant createdAt, boolean healthy,
                              boolean tektonExecution, Map<String, Object> attributes) {
    }

    public record ResourceDetail(String type, String name, String namespace, String status, Instant createdAt,
                                 Map<String, Object> fields, Map<String, String> labels, List<ConditionView> conditions,
                                 List<ContainerView> containers, List<EventView> events, Instant retrievedAt) {
    }

    public record ConditionView(String type, String status, String reason, String message, String lastTransition) {
    }

    /** No environment, arguments or mounts: only what explains the container's state. */
    public record ContainerView(String name, String image, boolean ready, int restartCount, String state, String reason, String message,
                                Integer exitCode, String lastTerminationReason, Integer lastExitCode) {
    }

    public record EventView(String namespace, String type, String reason, String object, String message, Instant firstSeen,
                            Instant lastSeen, Integer count) {
    }
}
