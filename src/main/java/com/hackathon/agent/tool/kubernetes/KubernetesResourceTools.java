package com.hackathon.agent.tool.kubernetes;

import static io.swagger.v3.oas.annotations.media.Schema.RequiredMode.NOT_REQUIRED;

import com.hackathon.agent.kubernetes.KubernetesResourceType;

import com.hackathon.agent.config.MonitoringProperties;
import com.hackathon.agent.kubernetes.KubernetesResourceReader;
import com.hackathon.agent.tool.AgentToolException;
import com.hackathon.agent.tool.ToolArgumentException;
import com.hackathon.agent.tool.validation.KubernetesName;
import com.hackathon.agent.tool.validation.MonitoredNamespace;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeCondition;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodCondition;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentCondition;
import io.fabric8.kubernetes.api.model.apps.ReplicaSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.batch.v1.CronJob;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobCondition;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.validation.annotation.Validated;

/**
 * {@code inspect_kubernetes_resources}: lists one allowed resource type in one monitored namespace, in all monitored
 * namespaces (each listed on its own, never cluster-wide), or cluster-wide for nodes and namespaces. Filters are
 * validated per type; those the API server supports become field or label selectors, the rest are applied to each page.
 * Every page is read up to a scan limit, so counts are exact unless the result says otherwise; only a bounded number
 * of items is returned.
 */
@Validated
public class KubernetesResourceTools {

    public static final String NAME = "inspect_kubernetes_resources";
    static final int PAGE_SIZE = 250;
    static final int MAX_SCAN = 5000;
    static final int DEFAULT_LIMIT = 20;
    static final int MAX_LIMIT = 50;

    /** Equality-based label selector requirements: key, !key, key=value, key==value, key!=value; comma-separated. */
    private static final String LABEL_KEY = "([a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?/)?[A-Za-z0-9]([-A-Za-z0-9_.]{0,61}[A-Za-z0-9])?";
    private static final String LABEL_VALUE = "([A-Za-z0-9]([-A-Za-z0-9_.]{0,61}[A-Za-z0-9])?)?";
    private static final String REQUIREMENT = "(!?" + LABEL_KEY + "|" + LABEL_KEY + "(=|==|!=)" + LABEL_VALUE + ")";
    static final String LABEL_SELECTOR = REQUIREMENT + "(," + REQUIREMENT + "){0,9}";
    static final String REASON = "[A-Za-z][A-Za-z0-9]{0,63}";
    static final List<String> ALL_PHASES = Stream.of(KubernetesResourceType.values()).flatMap(t -> t.phases().stream()).distinct().toList();

    static final String DESCRIPTION = "Read-only live inspection of Kubernetes resources: counts, status, readiness and basic metadata. Use it for "
            + "general cluster questions such as 'How many Pods are Running in namespace x?', 'Which Deployments are not "
            + "ready?', 'How many Nodes are Ready?', 'List failed Jobs', 'Warning events of the last hour', 'Which PVCs are "
            + "Pending?'. Types: pods, deployments, replicasets, statefulsets, daemonsets, services, nodes, namespaces, jobs, "
            + "cronjobs, events, persistentvolumeclaims. Namespaced types need "
            + "namespace (or allMonitoredNamespaces: true); nodes and namespaces are cluster-scoped and take no namespace. "
            + "totalCount is exact over all matches (unless countExact is false); items are limited, so use limit 0 for "
            + "count-only questions. Pod phase Running is not the same as the Pod Ready condition; Deployment ready "
            + "compares ready with desired replicas. Filters go inside the filters object. Filters by type: pods name, "
            + "labelSelector, phase, ready, nodeName; "
            + "deployments name, labelSelector, ready, available; replicasets, statefulsets, daemonsets name, labelSelector, "
            + "ready; services name, labelSelector, serviceType; nodes name, labelSelector, ready; namespaces name, "
            + "labelSelector, phase; jobs name, labelSelector, status; cronjobs name, labelSelector, suspended; events type, "
            + "reason, involvedObjectName, sinceMinutes; persistentvolumeclaims name, labelSelector, phase.";

    /**
     * Filters of the inspection; which apply depends on the resource type. The schema shows length limits and allowed
     * values but no patterns: long patterns made the model put filters at the top level (seen live). The patterns are
     * enforced by the constraints.
     */
    public record Filters(
            @Schema(requiredMode = NOT_REQUIRED, description = "Exact resource name", maxLength = 253)
            @KubernetesName String name,
            @Schema(requiredMode = NOT_REQUIRED, description = "Equality-based label selector, e.g. app=demo,tier!=db", maxLength = 200)
            @Size(max = 200) @Pattern(regexp = LABEL_SELECTOR, message = "has an invalid format") String labelSelector,
            @Schema(requiredMode = NOT_REQUIRED, description = "Pods: Pending, Running, Succeeded, Failed, Unknown; PVCs: Pending, Bound, Lost; namespaces: Active, Terminating",
                    allowableValues = {"Pending", "Running", "Succeeded", "Failed", "Unknown", "Active", "Terminating", "Bound", "Lost"})
            @Pattern(regexp = "Pending|Running|Succeeded|Failed|Unknown|Active|Terminating|Bound|Lost", message = "has an invalid value") String phase,
            @Schema(requiredMode = NOT_REQUIRED, description = "Pods: Ready condition; nodes: Ready condition; workloads: ready replicas equal desired")
            Boolean ready,
            @Schema(requiredMode = NOT_REQUIRED, description = "Deployments: Available condition")
            Boolean available,
            @Schema(requiredMode = NOT_REQUIRED, description = "Pods: node the Pod runs on", maxLength = 253)
            @KubernetesName String nodeName,
            @Schema(requiredMode = NOT_REQUIRED, description = "Jobs: succeeded, failed or active", allowableValues = {"succeeded", "failed", "active"})
            @Pattern(regexp = "succeeded|failed|active", message = "has an invalid value") String status,
            @Schema(requiredMode = NOT_REQUIRED, description = "Services: type", allowableValues = {"ClusterIP", "NodePort", "LoadBalancer", "ExternalName"})
            @Pattern(regexp = "ClusterIP|NodePort|LoadBalancer|ExternalName", message = "has an invalid value") String serviceType,
            @Schema(requiredMode = NOT_REQUIRED, description = "CronJobs: suspended")
            Boolean suspended,
            @Schema(requiredMode = NOT_REQUIRED, description = "Events: Normal or Warning", allowableValues = {"Normal", "Warning"})
            @Pattern(regexp = "Normal|Warning", message = "has an invalid value") String type,
            @Schema(requiredMode = NOT_REQUIRED, description = "Events: reason, e.g. BackOff, FailedScheduling", maxLength = 64)
            @Pattern(regexp = REASON, message = "has an invalid format") String reason,
            @Schema(requiredMode = NOT_REQUIRED, description = "Events: name of the object the events are about", maxLength = 253)
            @KubernetesName String involvedObjectName,
            @Schema(requiredMode = NOT_REQUIRED, description = "Events: only events seen in the last N minutes", minimum = "1", maximum = "1440")
            @Min(1) @Max(1440) Integer sinceMinutes) {

        static final Filters NONE = new Filters(null, null, null, null, null, null, null, null, null, null, null, null, null);

        /** The filters that were given, by name, in declaration order. */
        public Map<String, Object> given() {
            Map<String, Object> given = new LinkedHashMap<>();
            Object[] values = {name, labelSelector, phase, ready, available, nodeName, status, serviceType, suspended, type, reason,
                    involvedObjectName, sinceMinutes};
            String[] names = {"name", "labelSelector", "phase", "ready", "available", "nodeName", "status", "serviceType", "suspended",
                    "type", "reason", "involvedObjectName", "sinceMinutes"};
            for (int i = 0; i < values.length; i++) {
                if (values[i] != null) {
                    given.put(names[i], values[i]);
                }
            }
            return given;
        }
    }

    /**
     * The resource types the model may ask for, as it writes them. Spring AI lists Java enum constants in the tool
     * schema by name, so the constants are the plural names of {@link KubernetesResourceType}; a test keeps both in step.
     */
    @SuppressWarnings("java:S115")
    public enum ResourceType {
        pods, deployments, replicasets, statefulsets, daemonsets, services, nodes, namespaces, jobs, cronjobs, events,
        persistentvolumeclaims
    }

    private final KubernetesResourceReader reader;
    private final MonitoringProperties monitoring;
    private final Clock clock;
    private final int pageSize;
    private final int maxScan;

    public KubernetesResourceTools(KubernetesResourceReader reader, MonitoringProperties monitoring, Clock clock) {
        this(reader, monitoring, clock, PAGE_SIZE, MAX_SCAN);
    }

    KubernetesResourceTools(KubernetesResourceReader reader, MonitoringProperties monitoring, Clock clock, int pageSize, int maxScan) {
        this.reader = reader;
        this.monitoring = monitoring;
        this.clock = clock;
        this.pageSize = pageSize;
        this.maxScan = maxScan;
    }

    @Tool(name = NAME, description = DESCRIPTION)
    public Map<String, Object> inspectKubernetesResources(
            @ToolParam(description = "Kubernetes resource type (plural)") @NotNull ResourceType resourceType,
            @ToolParam(required = false, description = "Monitored Kubernetes namespace") @MonitoredNamespace String namespace,
            @ToolParam(required = false, description = "Namespaced types only: inspect every monitored namespace instead of one") Boolean allMonitoredNamespaces,
            @ToolParam(required = false, description = "Filters; only those listed for the resource type are accepted") @Valid Filters filters,
            @ToolParam(required = false, description = "Items to return (default 20, 0 for counts only); counts always cover all matches")
            @Min(0) @Max(MAX_LIMIT) Integer limit) {
        Filters given = filters == null ? Filters.NONE : filters;
        boolean all = Boolean.TRUE.equals(allMonitoredNamespaces);
        KubernetesResourceType type = validate(resourceType, namespace, all, given);
        return inspect(type, namespace, all, given, limit == null ? DEFAULT_LIMIT : limit);
    }

    /** Checks that need more than one argument; returns the resource type. */
    private static KubernetesResourceType validate(ResourceType resourceType, String namespace, boolean all, Filters filters) {
        KubernetesResourceType type = KubernetesResourceType.of(resourceType.name()).orElseThrow(() ->
                new ToolArgumentException("resourceType must be one of " + String.join(", ", KubernetesResourceType.plurals())));
        if (type.namespaced()) {
            if (namespace == null && !all) {
                throw new ToolArgumentException("namespace is required for " + type.plural() + " (or set allMonitoredNamespaces to true)");
            }
            if (namespace != null && all) {
                throw new ToolArgumentException("give either namespace or allMonitoredNamespaces, not both");
            }
        } else if (namespace != null || all) {
            throw new ToolArgumentException(type.plural() + " are cluster-scoped; do not give a namespace");
        }
        for (String filter : filters.given().keySet()) {
            if (!type.filters().contains(filter)) {
                throw new ToolArgumentException("filter '" + filter + "' does not apply to " + type.plural() + "; allowed: "
                        + String.join(", ", type.filters().stream().sorted().toList()));
            }
        }
        if (filters.phase() != null && !type.phases().contains(filters.phase())) {
            throw new ToolArgumentException("phase of " + type.plural() + " must be one of " + String.join(", ", type.phases()));
        }
        return type;
    }

    private Map<String, Object> inspect(KubernetesResourceType type, String namespace, boolean all, Filters filters, int limit) {
        List<String> namespaces = !type.namespaced() ? Collections.singletonList((String) null)
                : all ? monitoring.namespaces() : List.of(namespace);
        String fieldSelector = fieldSelector(type, filters);
        String labelSelector = filters.labelSelector();
        Instant now = clock.instant();

        List<Map<String, Object>> items = new ArrayList<>();
        Map<String, Long> breakdown = new TreeMap<>();
        List<String> notes = new ArrayList<>();
        List<String> inspected = new ArrayList<>();
        long matched = 0;
        long scanned = 0;
        boolean exact = true;
        AgentToolException firstError = null;
        for (String listed : namespaces) {
            String token = null;
            try {
                do {
                    KubernetesResourceReader.Page page = reader.list(type, listed, labelSelector, fieldSelector, pageSize, token);
                    for (HasMetadata item : page.items()) {
                        scanned++;
                        if (matches(type, item, filters, now)) {
                            matched++;
                            labels(type, item).forEach(label -> breakdown.merge(label, 1L, Long::sum));
                            if (items.size() < limit) {
                                items.add(normalize(type, item));
                            }
                        }
                    }
                    token = page.continueToken();
                    if (token != null && scanned >= maxScan) {
                        exact = false;
                        notes.add("Stopped after scanning " + scanned + " resources; counts cover only those.");
                        break;
                    }
                } while (token != null);
                if (listed != null) {
                    inspected.add(listed);
                }
            } catch (AgentToolException e) {
                if (!all) {
                    throw e;
                }
                firstError = firstError == null ? e : firstError;
                notes.add(e.getMessage());
            }
            if (!exact) {
                break;
            }
        }
        if (all && inspected.isEmpty() && firstError != null) {
            throw firstError;
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("resourceType", type.plural());
        data.put("scope", !type.namespaced() ? "cluster" : all ? "all monitored namespaces" : "namespace " + namespaces.getFirst());
        if (type.namespaced()) {
            data.put("namespaces", all ? inspected : namespaces);
        }
        data.put("filters", filters.given());
        Map<String, String> selectors = new LinkedHashMap<>();
        if (fieldSelector != null) {
            selectors.put("fieldSelector", fieldSelector);
        }
        if (labelSelector != null) {
            selectors.put("labelSelector", labelSelector);
        }
        data.put("serverSideSelectors", selectors);
        data.put("totalCount", matched);
        data.put("countExact", exact);
        data.put("breakdown", breakdown);
        data.put("returnedCount", items.size());
        data.put("truncated", matched > items.size());
        data.put("items", items);
        data.put("retrievedAt", now.toString());
        if (!notes.isEmpty()) {
            data.put("notes", notes);
        }
        return data;
    }

    /** Selectors the API server supports for the type, built only from validated values. */
    static String fieldSelector(KubernetesResourceType type, Filters filters) {
        List<String> parts = new ArrayList<>();
        Optional.ofNullable(filters.name()).ifPresent(v -> parts.add("metadata.name=" + v));
        if (type == KubernetesResourceType.PODS) {
            Optional.ofNullable(filters.phase()).ifPresent(v -> parts.add("status.phase=" + v));
            Optional.ofNullable(filters.nodeName()).ifPresent(v -> parts.add("spec.nodeName=" + v));
        }
        if (type == KubernetesResourceType.EVENTS) {
            Optional.ofNullable(filters.type()).ifPresent(v -> parts.add("type=" + v));
            Optional.ofNullable(filters.reason()).ifPresent(v -> parts.add("reason=" + v));
            Optional.ofNullable(filters.involvedObjectName()).ifPresent(v -> parts.add("involvedObject.name=" + v));
        }
        return parts.isEmpty() ? null : String.join(",", parts);
    }

    /** Filters the API server cannot apply. */
    private static boolean matches(KubernetesResourceType type, HasMetadata item, Filters filters, Instant now) {
        Boolean ready = filters.ready();
        if (ready != null && !ready.equals(ready(type, item))) {
            return false;
        }
        return switch (type) {
            case DEPLOYMENTS -> filters.available() == null || filters.available().equals(available((Deployment) item));
            case SERVICES -> filters.serviceType() == null
                    || filters.serviceType().equals(((Service) item).getSpec() == null ? null : ((Service) item).getSpec().getType());
            case NAMESPACES -> filters.phase() == null || filters.phase().equals(phase((Namespace) item));
            case PERSISTENTVOLUMECLAIMS -> filters.phase() == null || filters.phase().equals(phase((PersistentVolumeClaim) item));
            case JOBS -> filters.status() == null || filters.status().equals(jobStatus((Job) item));
            case CRONJOBS -> filters.suspended() == null || filters.suspended().equals(suspended((CronJob) item));
            case EVENTS -> {
                Integer since = filters.sinceMinutes();
                Instant seen = eventTime((Event) item);
                yield since == null || (seen != null && !seen.isBefore(now.minusSeconds(since * 60L)));
            }
            default -> true;
        };
    }

    private static Boolean ready(KubernetesResourceType type, HasMetadata item) {
        return switch (type) {
            case PODS -> podReady((Pod) item);
            case NODES -> nodeReady((Node) item);
            case DEPLOYMENTS -> {
                Deployment d = (Deployment) item;
                yield zero(d.getStatus() == null ? null : d.getStatus().getReadyReplicas()) >= desired(d.getSpec() == null ? null : d.getSpec().getReplicas());
            }
            case REPLICASETS -> {
                ReplicaSet r = (ReplicaSet) item;
                yield zero(r.getStatus() == null ? null : r.getStatus().getReadyReplicas()) >= desired(r.getSpec() == null ? null : r.getSpec().getReplicas());
            }
            case STATEFULSETS -> {
                StatefulSet s = (StatefulSet) item;
                yield zero(s.getStatus() == null ? null : s.getStatus().getReadyReplicas()) >= desired(s.getSpec() == null ? null : s.getSpec().getReplicas());
            }
            case DAEMONSETS -> {
                DaemonSet d = (DaemonSet) item;
                yield d.getStatus() != null && zero(d.getStatus().getNumberReady()) >= zero(d.getStatus().getDesiredNumberScheduled());
            }
            default -> null;
        };
    }

    /** Labels counted in the breakdown, e.g. phase=Running and ready=true. */
    private static List<String> labels(KubernetesResourceType type, HasMetadata item) {
        return switch (type) {
            case PODS -> List.of("phase=" + phase((Pod) item), "ready=" + podReady((Pod) item));
            case DEPLOYMENTS -> List.of("ready=" + ready(type, item), "available=" + available((Deployment) item));
            case REPLICASETS, STATEFULSETS, DAEMONSETS, NODES -> List.of("ready=" + ready(type, item));
            case SERVICES -> List.of("type=" + (((Service) item).getSpec() == null ? null : ((Service) item).getSpec().getType()));
            case NAMESPACES -> List.of("phase=" + phase((Namespace) item));
            case JOBS -> List.of("status=" + jobStatus((Job) item));
            case CRONJOBS -> List.of("suspended=" + suspended((CronJob) item));
            case EVENTS -> List.of("type=" + ((Event) item).getType());
            case PERSISTENTVOLUMECLAIMS -> List.of("phase=" + phase((PersistentVolumeClaim) item));
        };
    }

    private static Map<String, Object> normalize(KubernetesResourceType type, HasMetadata item) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", item.getMetadata() == null ? null : item.getMetadata().getName());
        if (type.namespaced() && type != KubernetesResourceType.EVENTS) {
            out.put("namespace", item.getMetadata() == null ? null : item.getMetadata().getNamespace());
        }
        switch (item) {
            case Pod pod -> {
                List<ContainerStatus> containers = pod.getStatus() == null || pod.getStatus().getContainerStatuses() == null
                        ? List.of() : pod.getStatus().getContainerStatuses();
                out.put("phase", phase(pod));
                out.put("ready", podReady(pod));
                out.put("readyContainers", containers.stream().filter(c -> Boolean.TRUE.equals(c.getReady())).count() + "/" + containers.size());
                out.put("restartCount", containers.stream().mapToInt(c -> zero(c.getRestartCount())).sum());
                out.put("nodeName", pod.getSpec() == null ? null : pod.getSpec().getNodeName());
                List<String> waiting = containers.stream().filter(c -> c.getState() != null && c.getState().getWaiting() != null)
                        .map(c -> c.getName() + ": " + c.getState().getWaiting().getReason()).toList();
                if (!waiting.isEmpty()) {
                    out.put("waitingContainers", waiting);
                }
                if (pod.getStatus() != null && pod.getStatus().getReason() != null) {
                    out.put("reason", pod.getStatus().getReason());
                }
            }
            case Deployment d -> {
                out.put("desiredReplicas", desired(d.getSpec() == null ? null : d.getSpec().getReplicas()));
                out.put("readyReplicas", zero(d.getStatus() == null ? null : d.getStatus().getReadyReplicas()));
                out.put("availableReplicas", zero(d.getStatus() == null ? null : d.getStatus().getAvailableReplicas()));
                out.put("updatedReplicas", zero(d.getStatus() == null ? null : d.getStatus().getUpdatedReplicas()));
                out.put("ready", ready(type, d));
                out.put("available", available(d));
                deploymentCondition(d, "Progressing").ifPresent(c -> out.put("progressing", c.getStatus() + " (" + c.getReason() + ")"));
            }
            case ReplicaSet r -> {
                out.put("desiredReplicas", desired(r.getSpec() == null ? null : r.getSpec().getReplicas()));
                out.put("readyReplicas", zero(r.getStatus() == null ? null : r.getStatus().getReadyReplicas()));
                out.put("ready", ready(type, r));
            }
            case StatefulSet s -> {
                out.put("desiredReplicas", desired(s.getSpec() == null ? null : s.getSpec().getReplicas()));
                out.put("readyReplicas", zero(s.getStatus() == null ? null : s.getStatus().getReadyReplicas()));
                out.put("ready", ready(type, s));
            }
            case DaemonSet d -> {
                out.put("desiredScheduled", d.getStatus() == null ? 0 : zero(d.getStatus().getDesiredNumberScheduled()));
                out.put("numberReady", d.getStatus() == null ? 0 : zero(d.getStatus().getNumberReady()));
                out.put("numberUnavailable", d.getStatus() == null ? 0 : zero(d.getStatus().getNumberUnavailable()));
                out.put("ready", ready(type, d));
            }
            case Service s -> {
                out.put("type", s.getSpec() == null ? null : s.getSpec().getType());
                out.put("clusterIP", s.getSpec() == null ? null : s.getSpec().getClusterIP());
                out.put("ports", s.getSpec() == null || s.getSpec().getPorts() == null ? List.of() : s.getSpec().getPorts().stream()
                        .limit(5).map(p -> p.getPort() + "/" + p.getProtocol()).toList());
            }
            case Node n -> {
                out.put("ready", nodeReady(n));
                out.put("unschedulable", n.getSpec() != null && Boolean.TRUE.equals(n.getSpec().getUnschedulable()));
                out.put("pressure", n.getStatus() == null || n.getStatus().getConditions() == null ? List.of() : n.getStatus().getConditions()
                        .stream().filter(c -> !"Ready".equals(c.getType()) && "True".equals(c.getStatus())).map(NodeCondition::getType).toList());
                out.put("kubeletVersion", n.getStatus() == null || n.getStatus().getNodeInfo() == null ? null
                        : n.getStatus().getNodeInfo().getKubeletVersion());
                out.put("roles", n.getMetadata() == null || n.getMetadata().getLabels() == null ? List.of() : n.getMetadata().getLabels()
                        .keySet().stream().filter(k -> k.startsWith("node-role.kubernetes.io/"))
                        .map(k -> k.substring("node-role.kubernetes.io/".length())).toList());
            }
            case Namespace n -> out.put("phase", phase(n));
            case Job j -> {
                out.put("status", jobStatus(j));
                out.put("succeeded", j.getStatus() == null ? 0 : zero(j.getStatus().getSucceeded()));
                out.put("failed", j.getStatus() == null ? 0 : zero(j.getStatus().getFailed()));
                out.put("active", j.getStatus() == null ? 0 : zero(j.getStatus().getActive()));
                out.put("startTime", j.getStatus() == null ? null : j.getStatus().getStartTime());
                out.put("completionTime", j.getStatus() == null ? null : j.getStatus().getCompletionTime());
                jobCondition(j, "Failed").ifPresent(c -> out.put("failureReason", c.getReason() + ": " + c.getMessage()));
            }
            case CronJob c -> {
                out.put("schedule", c.getSpec() == null ? null : c.getSpec().getSchedule());
                out.put("suspended", suspended(c));
                out.put("lastScheduleTime", c.getStatus() == null ? null : c.getStatus().getLastScheduleTime());
                out.put("lastSuccessfulTime", c.getStatus() == null ? null : c.getStatus().getLastSuccessfulTime());
                out.put("activeJobs", c.getStatus() == null || c.getStatus().getActive() == null ? 0 : c.getStatus().getActive().size());
            }
            case Event e -> {
                out.put("namespace", e.getMetadata() == null ? null : e.getMetadata().getNamespace());
                out.put("type", e.getType());
                out.put("reason", e.getReason());
                out.put("message", e.getMessage() == null || e.getMessage().length() <= 300 ? e.getMessage() : e.getMessage().substring(0, 297) + "...");
                out.put("involvedObject", e.getInvolvedObject() == null ? null : e.getInvolvedObject().getKind() + "/" + e.getInvolvedObject().getName());
                out.put("count", e.getCount());
                Instant seen = eventTime(e);
                out.put("lastSeen", seen == null ? null : seen.toString());
            }
            case PersistentVolumeClaim p -> {
                out.put("phase", phase(p));
                out.put("storageClass", p.getSpec() == null ? null : p.getSpec().getStorageClassName());
                out.put("requested", p.getSpec() == null || p.getSpec().getResources() == null || p.getSpec().getResources().getRequests() == null
                        ? null : Optional.ofNullable(p.getSpec().getResources().getRequests().get("storage")).map(Quantity::toString).orElse(null));
                out.put("volumeName", p.getSpec() == null ? null : p.getSpec().getVolumeName());
            }
            default -> {
            }
        }
        return out;
    }

    private static String phase(Pod pod) {
        return pod.getStatus() == null ? null : pod.getStatus().getPhase();
    }

    private static String phase(Namespace namespace) {
        return namespace.getStatus() == null ? null : namespace.getStatus().getPhase();
    }

    private static String phase(PersistentVolumeClaim claim) {
        return claim.getStatus() == null ? null : claim.getStatus().getPhase();
    }

    /** The Pod's Ready condition, not its phase: a Running Pod may be not ready. */
    private static boolean podReady(Pod pod) {
        return pod.getStatus() != null && pod.getStatus().getConditions() != null && pod.getStatus().getConditions().stream()
                .filter(c -> "Ready".equals(c.getType())).map(PodCondition::getStatus).anyMatch("True"::equals);
    }

    private static boolean nodeReady(Node node) {
        return node.getStatus() != null && node.getStatus().getConditions() != null && node.getStatus().getConditions().stream()
                .filter(c -> "Ready".equals(c.getType())).map(NodeCondition::getStatus).anyMatch("True"::equals);
    }

    private static boolean available(Deployment deployment) {
        return deploymentCondition(deployment, "Available").map(DeploymentCondition::getStatus).filter("True"::equals).isPresent();
    }

    private static Optional<DeploymentCondition> deploymentCondition(Deployment deployment, String type) {
        return deployment.getStatus() == null || deployment.getStatus().getConditions() == null ? Optional.empty()
                : deployment.getStatus().getConditions().stream().filter(c -> type.equals(c.getType())).findFirst();
    }

    private static Optional<JobCondition> jobCondition(Job job, String type) {
        return job.getStatus() == null || job.getStatus().getConditions() == null ? Optional.empty()
                : job.getStatus().getConditions().stream().filter(c -> type.equals(c.getType()) && "True".equals(c.getStatus())).findFirst();
    }

    /** succeeded (Complete), failed (Failed), active (running Pods) or pending. */
    private static String jobStatus(Job job) {
        if (jobCondition(job, "Complete").isPresent()) {
            return "succeeded";
        }
        if (jobCondition(job, "Failed").isPresent()) {
            return "failed";
        }
        return job.getStatus() != null && zero(job.getStatus().getActive()) > 0 ? "active" : "pending";
    }

    private static boolean suspended(CronJob cronJob) {
        return cronJob.getSpec() != null && Boolean.TRUE.equals(cronJob.getSpec().getSuspend());
    }

    private static Instant eventTime(Event event) {
        for (String value : new String[] {event.getLastTimestamp(),
                event.getEventTime() == null ? null : event.getEventTime().getTime(), event.getFirstTimestamp()}) {
            if (value != null && !value.isBlank()) {
                try {
                    return Instant.parse(value);
                } catch (DateTimeParseException e) {
                    // try the next timestamp
                }
            }
        }
        return null;
    }

    private static int desired(Integer replicas) {
        return replicas == null ? 1 : replicas;
    }

    private static int zero(Integer value) {
        return Objects.requireNonNullElse(value, 0);
    }
}
