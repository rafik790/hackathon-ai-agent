package com.hackathon.agent.cluster;

import com.hackathon.agent.cluster.ClusterInventory.Listing;
import com.hackathon.agent.cluster.api.ClusterDtos.ConditionView;
import com.hackathon.agent.cluster.api.ClusterDtos.ContainerView;
import com.hackathon.agent.cluster.api.ClusterDtos.EventView;
import com.hackathon.agent.cluster.api.ClusterDtos.NamespaceList;
import com.hackathon.agent.cluster.api.ClusterDtos.ResourceDetail;
import com.hackathon.agent.cluster.api.ClusterDtos.ResourcePage;
import com.hackathon.agent.cluster.api.ClusterDtos.ResourceRow;
import com.hackathon.agent.config.MonitoringProperties;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.exception.InvalidRequestException;
import com.hackathon.agent.exception.ResourceNotFoundException;
import com.hackathon.agent.reliability.tool.KubernetesResourceType;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.ReplicaSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.batch.v1.CronJob;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The Kubernetes page's resource explorer: one resource type at a time, in all namespaces or one, searched, filtered
 * by status and paged on the server. Lists and details come from the shared {@link ClusterInventory}, so a detail
 * needs no further request and no permission beyond {@code list}. Secrets and ConfigMaps are not offered; Pod details
 * show container state only (no environment, arguments or mounts); messages are redacted.
 */
@org.springframework.stereotype.Service
public class ClusterExplorerService {

    static final Pattern NAME = Pattern.compile("[a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?");
    static final Pattern NAMESPACE = Pattern.compile("[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?");
    static final int MAX_PAGE_SIZE = 100;
    static final int MAX_LABELS = 30;
    static final int MAX_RELATED_EVENTS = 10;

    private final ClusterInventory inventory;
    private final MonitoringProperties monitoring;
    private final LogSanitizer sanitizer;

    public ClusterExplorerService(ClusterInventory inventory, MonitoringProperties monitoring, LogSanitizer sanitizer) {
        this.inventory = inventory;
        this.monitoring = monitoring;
        this.sanitizer = sanitizer;
    }

    /** Validates a namespace parameter; null or blank means all namespaces. */
    public static String namespace(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String namespace = value.trim();
        if (!NAMESPACE.matcher(namespace).matches()) {
            throw new InvalidRequestException("namespace must be a Kubernetes namespace name");
        }
        return namespace;
    }

    public static KubernetesResourceType type(String value) {
        return KubernetesResourceType.of(value).orElseThrow(() -> new InvalidRequestException(
                "type must be one of " + String.join(", ", KubernetesResourceType.plurals())));
    }

    public NamespaceList namespaces() {
        Listing listing = inventory.listing(KubernetesResourceType.NAMESPACES, null);
        if (listing.ok()) {
            return new NamespaceList(listing.items().stream().map(ClusterStatus::name).filter(Objects::nonNull).sorted().toList(), "cluster", null);
        }
        return new NamespaceList(monitoring.namespaces().stream().sorted().toList(), "monitored", listing.error());
    }

    public ResourcePage list(KubernetesResourceType type, String namespace, String search, String status, boolean hideTekton, int page,
                             int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new InvalidRequestException("page must be 0 or more and size from 1 to " + MAX_PAGE_SIZE);
        }
        Listing listing = inventory.listing(type, namespace);
        String scope = !type.namespaced() ? "cluster" : namespace == null ? "all namespaces" : "namespace " + namespace;
        List<String> options = statusOptions(type);
        if (!listing.ok()) {
            return new ResourcePage(type.plural(), scope, !type.namespaced(), List.of(), 0, page, size, false, listing.error(),
                    listing.forbidden(), listing.retrievedAt(), options);
        }
        String needle = search == null || search.isBlank() ? null : search.trim().toLowerCase(Locale.ROOT);
        String wanted = status == null || status.isBlank() ? null : status.trim().toUpperCase(Locale.ROOT);
        Comparator<ResourceRow> order = type == KubernetesResourceType.EVENTS
                ? Comparator.comparing((ResourceRow r) -> (Instant) r.attributes().get("lastSeen"), Comparator.nullsLast(Comparator.reverseOrder()))
                : Comparator.comparing(ResourceRow::healthy).thenComparing(ResourceRow::namespace, Comparator.nullsFirst(Comparator.naturalOrder()))
                        .thenComparing(ResourceRow::name, Comparator.nullsLast(Comparator.naturalOrder()));
        List<ResourceRow> rows = listing.items().stream().map(item -> row(type, item))
                .filter(row -> !hideTekton || !row.tektonExecution())
                .filter(row -> wanted == null || wanted.equals(row.status()))
                .filter(row -> needle == null || matches(row, needle))
                .sorted(order)
                .toList();
        int from = Math.min(rows.size(), page * size);
        return new ResourcePage(type.plural(), scope, !type.namespaced(), rows.subList(from, Math.min(rows.size(), from + size)),
                rows.size(), page, size, listing.complete(), null, false, listing.retrievedAt(), options);
    }

    public ResourceDetail detail(KubernetesResourceType type, String namespace, String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new InvalidRequestException("name must be a Kubernetes object name");
        }
        if (type.namespaced() && namespace == null) {
            throw new InvalidRequestException("namespace is required for " + type.plural());
        }
        Listing listing = inventory.listing(type, type.namespaced() ? namespace : null);
        if (!listing.ok()) {
            throw new ResourceNotFoundException(type.plural(), name + " (" + listing.error() + ")");
        }
        HasMetadata item = listing.items().stream()
                .filter(i -> name.equals(ClusterStatus.name(i)) && (!type.namespaced() || namespace.equals(ClusterStatus.namespace(i))))
                .findFirst().orElseThrow(() -> new ResourceNotFoundException(type.plural(), (namespace == null ? "" : namespace + "/") + name));
        ResourceRow row = row(type, item);
        Map<String, Object> fields = new LinkedHashMap<>(row.attributes());
        List<ConditionView> conditions = new ArrayList<>();
        List<ContainerView> containers = new ArrayList<>();
        details(item, fields, conditions, containers);
        return new ResourceDetail(type.plural(), name, ClusterStatus.namespace(item), row.status(), row.createdAt(), fields, labels(item),
                conditions, containers, type == KubernetesResourceType.EVENTS ? List.of() : relatedEvents(type, item), listing.retrievedAt());
    }

    // ---------------------------------------------------------------- rows

    static List<String> statusOptions(KubernetesResourceType type) {
        return switch (type) {
            case PODS -> List.of("RUNNING", "NOT_READY", "PENDING", "FAILED", "SUCCEEDED", "UNKNOWN");
            case DEPLOYMENTS, REPLICASETS, STATEFULSETS, DAEMONSETS -> List.of("READY", "DEGRADED");
            case NODES -> List.of("READY", "NOT_READY");
            case JOBS -> List.of("SUCCEEDED", "FAILED", "ACTIVE", "PENDING");
            case CRONJOBS -> List.of("ACTIVE", "SUSPENDED");
            case EVENTS -> List.of("WARNING", "NORMAL");
            case PERSISTENTVOLUMECLAIMS -> List.of("BOUND", "PENDING", "LOST");
            case NAMESPACES -> List.of("ACTIVE", "TERMINATING");
            case SERVICES -> List.of("CLUSTERIP", "NODEPORT", "LOADBALANCER", "EXTERNALNAME");
        };
    }

    private boolean matches(ResourceRow row, String needle) {
        return Stream.concat(Stream.of(row.name(), row.namespace()), row.attributes().values().stream().map(String::valueOf))
                .filter(Objects::nonNull).anyMatch(v -> v.toLowerCase(Locale.ROOT).contains(needle));
    }

    ResourceRow row(KubernetesResourceType type, HasMetadata item) {
        Map<String, Object> a = new LinkedHashMap<>();
        String status;
        String ready = null;
        boolean healthy;
        boolean tekton = false;
        switch (item) {
            case Pod pod -> {
                tekton = TektonPods.isExecutionPod(pod);
                String phase = ClusterStatus.phase(pod);
                status = "Running".equals(phase) && !ClusterStatus.ready(pod) ? "NOT_READY" : phase.toUpperCase(Locale.ROOT);
                ready = ClusterStatus.readyContainers(pod);
                healthy = ClusterStatus.healthy(pod);
                a.put("node", pod.getSpec() == null ? null : pod.getSpec().getNodeName());
                a.put("restarts", ClusterStatus.restarts(pod));
                a.put("reason", text(ClusterStatus.reason(pod), 200));
                TektonPods.executionKind(pod).ifPresent(kind -> a.put("tekton", kind));
            }
            case Deployment d -> {
                healthy = ClusterStatus.isReady(d);
                status = healthy ? "READY" : "DEGRADED";
                ready = ClusterStatus.readyReplicas(d) + "/" + ClusterStatus.desired(d);
                a.put("desired", ClusterStatus.desired(d));
                a.put("ready", ClusterStatus.readyReplicas(d));
                a.put("available", ClusterStatus.available(d));
                a.put("unavailable", ClusterStatus.unavailable(d));
                a.put("reason", text(ClusterStatus.reason(d), 200));
            }
            case ReplicaSet r -> {
                healthy = ClusterStatus.readyReplicas(r) >= ClusterStatus.desired(r);
                status = healthy ? "READY" : "DEGRADED";
                ready = ClusterStatus.readyReplicas(r) + "/" + ClusterStatus.desired(r);
                a.put("owner", owner(r));
            }
            case StatefulSet s -> {
                healthy = ClusterStatus.readyReplicas(s) >= ClusterStatus.desired(s);
                status = healthy ? "READY" : "DEGRADED";
                ready = ClusterStatus.readyReplicas(s) + "/" + ClusterStatus.desired(s);
            }
            case DaemonSet d -> {
                healthy = ClusterStatus.readyReplicas(d) >= ClusterStatus.desired(d);
                status = healthy ? "READY" : "DEGRADED";
                ready = ClusterStatus.readyReplicas(d) + "/" + ClusterStatus.desired(d);
            }
            case Service s -> {
                healthy = true;
                String kind = s.getSpec() == null ? null : s.getSpec().getType();
                status = kind == null ? "UNKNOWN" : kind.toUpperCase(Locale.ROOT);
                a.put("type", kind);
                a.put("clusterIP", s.getSpec() == null ? null : s.getSpec().getClusterIP());
                a.put("ports", s.getSpec() == null || s.getSpec().getPorts() == null ? "" : String.join(", ", s.getSpec().getPorts().stream()
                        .limit(6).map(p -> p.getPort() + "/" + p.getProtocol()).toList()));
            }
            case Node n -> {
                healthy = ClusterStatus.ready(n);
                status = healthy ? "READY" : "NOT_READY";
                a.put("roles", String.join(", ", roles(n)));
                a.put("kubeletVersion", n.getStatus() == null || n.getStatus().getNodeInfo() == null ? null : n.getStatus().getNodeInfo().getKubeletVersion());
                a.put("pressure", String.join(", ", ClusterStatus.pressures(n)));
                a.put("unschedulable", n.getSpec() != null && Boolean.TRUE.equals(n.getSpec().getUnschedulable()));
            }
            case Namespace n -> {
                String phase = n.getStatus() == null || n.getStatus().getPhase() == null ? "Unknown" : n.getStatus().getPhase();
                status = phase.toUpperCase(Locale.ROOT);
                healthy = "Active".equals(phase);
            }
            case Job j -> {
                status = ClusterStatus.status(j);
                healthy = !"FAILED".equals(status);
                a.put("succeeded", j.getStatus() == null ? 0 : ClusterStatus.zero(j.getStatus().getSucceeded()));
                a.put("failed", j.getStatus() == null ? 0 : ClusterStatus.zero(j.getStatus().getFailed()));
                ClusterStatus.condition(j, "Failed").ifPresent(c -> a.put("reason", text(c.getReason() + ": " + c.getMessage(), 200)));
                a.put("owner", owner(j));
            }
            case CronJob c -> {
                boolean suspended = c.getSpec() != null && Boolean.TRUE.equals(c.getSpec().getSuspend());
                status = suspended ? "SUSPENDED" : "ACTIVE";
                healthy = true;
                a.put("schedule", c.getSpec() == null ? null : c.getSpec().getSchedule());
                a.put("lastSchedule", c.getStatus() == null ? null : c.getStatus().getLastScheduleTime());
                a.put("lastSuccessful", c.getStatus() == null ? null : c.getStatus().getLastSuccessfulTime());
            }
            case Event e -> {
                status = e.getType() == null ? "UNKNOWN" : e.getType().toUpperCase(Locale.ROOT);
                healthy = !"Warning".equals(e.getType());
                a.put("reason", e.getReason());
                a.put("object", e.getInvolvedObject() == null ? null : e.getInvolvedObject().getKind() + "/" + e.getInvolvedObject().getName());
                a.put("message", text(e.getMessage(), 400));
                a.put("count", e.getCount());
                a.put("firstSeen", ClusterStatus.firstSeen(e));
                a.put("lastSeen", ClusterStatus.lastSeen(e));
            }
            case PersistentVolumeClaim p -> {
                String phase = p.getStatus() == null || p.getStatus().getPhase() == null ? "Unknown" : p.getStatus().getPhase();
                status = phase.toUpperCase(Locale.ROOT);
                healthy = "Bound".equals(phase);
                a.put("storageClass", p.getSpec() == null ? null : p.getSpec().getStorageClassName());
                a.put("requested", p.getSpec() == null || p.getSpec().getResources() == null || p.getSpec().getResources().getRequests() == null
                        ? null : Optional.ofNullable(p.getSpec().getResources().getRequests().get("storage")).map(Quantity::toString).orElse(null));
                a.put("volume", p.getSpec() == null ? null : p.getSpec().getVolumeName());
            }
            default -> {
                status = "UNKNOWN";
                healthy = true;
            }
        }
        a.values().removeIf(Objects::isNull);
        return new ResourceRow(ClusterStatus.name(item), ClusterStatus.namespace(item), status, ready, ClusterStatus.created(item), healthy,
                tekton, a);
    }

    // ---------------------------------------------------------------- details

    private void details(HasMetadata item, Map<String, Object> fields, List<ConditionView> conditions, List<ContainerView> containers) {
        switch (item) {
            case Pod pod -> {
                fields.put("phase", ClusterStatus.phase(pod));
                fields.put("readyCondition", ClusterStatus.ready(pod));
                fields.put("readyContainers", ClusterStatus.readyContainers(pod));
                if (pod.getStatus() != null) {
                    fields.put("startTime", pod.getStatus().getStartTime());
                    fields.put("qosClass", pod.getStatus().getQosClass());
                    fields.put("statusMessage", text(pod.getStatus().getMessage(), 400));
                    if (pod.getStatus().getConditions() != null) {
                        pod.getStatus().getConditions().forEach(c -> conditions.add(new ConditionView(c.getType(), c.getStatus(), c.getReason(),
                                text(c.getMessage(), 300), c.getLastTransitionTime())));
                    }
                }
                fields.put("owner", owner(pod));
                for (ContainerStatus c : ClusterStatus.containers(pod)) {
                    String state = "unknown";
                    String reason = null;
                    String message = null;
                    Integer exitCode = null;
                    if (c.getState() != null && c.getState().getRunning() != null) {
                        state = "running";
                        reason = "since " + c.getState().getRunning().getStartedAt();
                    } else if (c.getState() != null && c.getState().getWaiting() != null) {
                        state = "waiting";
                        reason = c.getState().getWaiting().getReason();
                        message = c.getState().getWaiting().getMessage();
                    } else if (c.getState() != null && c.getState().getTerminated() != null) {
                        state = "terminated";
                        reason = c.getState().getTerminated().getReason();
                        message = c.getState().getTerminated().getMessage();
                        exitCode = c.getState().getTerminated().getExitCode();
                    }
                    var last = c.getLastState() == null ? null : c.getLastState().getTerminated();
                    containers.add(new ContainerView(c.getName(), c.getImage(), Boolean.TRUE.equals(c.getReady()), ClusterStatus.zero(c.getRestartCount()),
                            state, reason, text(message, 300), exitCode, last == null ? null : last.getReason(), last == null ? null : last.getExitCode()));
                }
            }
            case Deployment d -> {
                fields.put("updated", d.getStatus() == null ? 0 : ClusterStatus.zero(d.getStatus().getUpdatedReplicas()));
                fields.put("strategy", d.getSpec() == null || d.getSpec().getStrategy() == null ? null : d.getSpec().getStrategy().getType());
                fields.put("images", images(d.getSpec() == null || d.getSpec().getTemplate() == null ? null : d.getSpec().getTemplate().getSpec()));
                if (d.getStatus() != null && d.getStatus().getConditions() != null) {
                    d.getStatus().getConditions().forEach(c -> conditions.add(new ConditionView(c.getType(), c.getStatus(), c.getReason(),
                            text(c.getMessage(), 300), c.getLastTransitionTime())));
                }
            }
            case StatefulSet s -> fields.put("images", images(s.getSpec() == null || s.getSpec().getTemplate() == null ? null : s.getSpec().getTemplate().getSpec()));
            case DaemonSet ds -> fields.put("images", images(ds.getSpec() == null || ds.getSpec().getTemplate() == null ? null : ds.getSpec().getTemplate().getSpec()));
            case Node n -> {
                if (n.getStatus() != null) {
                    fields.put("capacity", quantities(n.getStatus().getCapacity()));
                    fields.put("allocatable", quantities(n.getStatus().getAllocatable()));
                    if (n.getStatus().getNodeInfo() != null) {
                        fields.put("osImage", n.getStatus().getNodeInfo().getOsImage());
                        fields.put("containerRuntime", n.getStatus().getNodeInfo().getContainerRuntimeVersion());
                    }
                    if (n.getStatus().getConditions() != null) {
                        n.getStatus().getConditions().forEach(c -> conditions.add(new ConditionView(c.getType(), c.getStatus(), c.getReason(),
                                text(c.getMessage(), 300), c.getLastTransitionTime())));
                    }
                }
            }
            case Job j -> {
                fields.put("completions", j.getSpec() == null ? null : j.getSpec().getCompletions());
                fields.put("active", j.getStatus() == null ? 0 : ClusterStatus.zero(j.getStatus().getActive()));
                fields.put("startTime", j.getStatus() == null ? null : j.getStatus().getStartTime());
                fields.put("completionTime", j.getStatus() == null ? null : j.getStatus().getCompletionTime());
                if (j.getStatus() != null && j.getStatus().getConditions() != null) {
                    j.getStatus().getConditions().forEach(c -> conditions.add(new ConditionView(c.getType(), c.getStatus(), c.getReason(),
                            text(c.getMessage(), 300), c.getLastTransitionTime())));
                }
            }
            case PersistentVolumeClaim p -> {
                fields.put("accessModes", p.getSpec() == null || p.getSpec().getAccessModes() == null ? "" : String.join(", ", p.getSpec().getAccessModes()));
                fields.put("capacity", p.getStatus() == null ? null : quantities(p.getStatus().getCapacity()));
            }
            case Service s -> fields.put("selector", s.getSpec() == null || s.getSpec().getSelector() == null ? null : s.getSpec().getSelector());
            case Event e -> fields.put("source", e.getSource() == null ? null : e.getSource().getComponent());
            default -> {
            }
        }
        fields.values().removeIf(Objects::isNull);
    }

    private List<EventView> relatedEvents(KubernetesResourceType type, HasMetadata item) {
        String namespace = type.namespaced() ? ClusterStatus.namespace(item) : null;
        Listing events = inventory.listing(KubernetesResourceType.EVENTS, namespace);
        if (!events.ok() || namespace == null) {
            return List.of();
        }
        String name = ClusterStatus.name(item);
        return events.as(Event.class).stream()
                .filter(e -> e.getInvolvedObject() != null && name.equals(e.getInvolvedObject().getName()))
                .sorted(Comparator.comparing(ClusterStatus::lastSeen, Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(MAX_RELATED_EVENTS)
                .map(e -> new EventView(ClusterStatus.namespace(e), e.getType(), e.getReason(),
                        e.getInvolvedObject().getKind() + "/" + e.getInvolvedObject().getName(), text(e.getMessage(), 400),
                        ClusterStatus.firstSeen(e), ClusterStatus.lastSeen(e), e.getCount()))
                .toList();
    }

    private Map<String, String> labels(HasMetadata item) {
        Map<String, String> labels = new LinkedHashMap<>();
        if (item.getMetadata() != null && item.getMetadata().getLabels() != null) {
            item.getMetadata().getLabels().entrySet().stream().sorted(Map.Entry.comparingByKey()).limit(MAX_LABELS)
                    .forEach(e -> labels.put(e.getKey(), text(e.getValue(), 120)));
        }
        return labels;
    }

    private static String owner(HasMetadata item) {
        return item.getMetadata() == null || item.getMetadata().getOwnerReferences() == null || item.getMetadata().getOwnerReferences().isEmpty()
                ? null : item.getMetadata().getOwnerReferences().getFirst().getKind() + "/" + item.getMetadata().getOwnerReferences().getFirst().getName();
    }

    private static List<String> roles(Node node) {
        return node.getMetadata() == null || node.getMetadata().getLabels() == null ? List.of() : node.getMetadata().getLabels().keySet().stream()
                .filter(k -> k.startsWith("node-role.kubernetes.io/")).map(k -> k.substring("node-role.kubernetes.io/".length())).sorted().toList();
    }

    private static String images(io.fabric8.kubernetes.api.model.PodSpec spec) {
        return spec == null || spec.getContainers() == null ? null
                : String.join(", ", spec.getContainers().stream().map(c -> c.getName() + "=" + c.getImage()).toList());
    }

    private static Map<String, String> quantities(Map<String, Quantity> values) {
        Map<String, String> result = new LinkedHashMap<>();
        if (values != null) {
            Stream.of("cpu", "memory", "pods", "ephemeral-storage", "storage").filter(values::containsKey)
                    .forEach(k -> result.put(k, values.get(k).toString()));
        }
        return result;
    }

    private String text(String value, int max) {
        return sanitizer.sanitizeMessage(value, max);
    }
}
