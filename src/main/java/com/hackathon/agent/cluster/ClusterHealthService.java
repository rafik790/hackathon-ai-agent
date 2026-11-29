package com.hackathon.agent.cluster;

import static com.hackathon.agent.reliability.tool.KubernetesResourceType.DAEMONSETS;
import static com.hackathon.agent.reliability.tool.KubernetesResourceType.DEPLOYMENTS;
import static com.hackathon.agent.reliability.tool.KubernetesResourceType.EVENTS;
import static com.hackathon.agent.reliability.tool.KubernetesResourceType.NODES;
import static com.hackathon.agent.reliability.tool.KubernetesResourceType.PODS;
import static com.hackathon.agent.reliability.tool.KubernetesResourceType.STATEFULSETS;

import com.hackathon.agent.cluster.ClusterInventory.Listing;
import com.hackathon.agent.cluster.api.ClusterDtos.ClusterHealth;
import com.hackathon.agent.cluster.api.ClusterDtos.Count;
import com.hackathon.agent.cluster.api.ClusterDtos.DeploymentReadiness;
import com.hackathon.agent.cluster.api.ClusterDtos.DeploymentSummary;
import com.hackathon.agent.cluster.api.ClusterDtos.Issue;
import com.hackathon.agent.cluster.api.ClusterDtos.NamespaceWorkloads;
import com.hackathon.agent.cluster.api.ClusterDtos.NodeSummary;
import com.hackathon.agent.cluster.api.ClusterDtos.PodSummary;
import com.hackathon.agent.cluster.api.ClusterDtos.UnhealthyWorkload;
import com.hackathon.agent.cluster.api.ClusterDtos.WarningSummary;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.reliability.tool.KubernetesResourceType;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * Health of application workloads, aggregated from the shared {@link ClusterInventory} (one paged list per type and
 * scope, cached). Tekton execution Pods are left out of every application number and counted on their own, as are
 * warning events about Tekton runs and their Pods.
 */
@Service
public class ClusterHealthService {

    static final int MAX_DEPLOYMENTS = 20;
    static final int MAX_NAMESPACES = 15;
    static final int MAX_UNHEALTHY = 50;
    static final int MAX_REASONS = 8;

    private final ClusterInventory inventory;
    private final ClusterInspectionProperties properties;
    private final LogSanitizer sanitizer;
    private final Clock clock;

    public ClusterHealthService(ClusterInventory inventory, ClusterInspectionProperties properties, LogSanitizer sanitizer, Clock clock) {
        this.inventory = inventory;
        this.properties = properties;
        this.sanitizer = sanitizer;
        this.clock = clock;
    }

    /** Health of the whole cluster with the counts of every namespace, for the stored history. */
    public record Snapshot(ClusterHealth health, Map<String, Map<String, Long>> namespaces) {
    }

    /** @param namespace a namespace, or null for all namespaces */
    public ClusterHealth health(String namespace) {
        return compute(namespace, false).health();
    }

    public Snapshot snapshot() {
        return compute(null, true);
    }

    private Snapshot compute(String namespace, boolean everyNamespace) {
        List<Issue> issues = new ArrayList<>();
        Listing podList = read(PODS, namespace, "Pods", issues);
        Listing deploymentList = read(DEPLOYMENTS, namespace, "Deployments", issues);
        Listing statefulSetList = read(STATEFULSETS, namespace, "StatefulSets", issues);
        Listing daemonSetList = read(DAEMONSETS, namespace, "DaemonSets", issues);
        Listing eventList = read(EVENTS, namespace, "Events", issues);
        Listing nodeList = read(NODES, null, "Nodes", issues);

        List<Pod> allPods = podList.as(Pod.class);
        Set<String> tektonPodKeys = new HashSet<>();
        List<Pod> pods = new ArrayList<>();
        for (Pod pod : allPods) {
            if (TektonPods.isExecutionPod(pod)) {
                tektonPodKeys.add(ClusterStatus.namespace(pod) + "/" + ClusterStatus.name(pod));
            } else {
                pods.add(pod);
            }
        }
        PodSummary podSummary = !podList.ok() ? new PodSummary(0, 0, 0, 0, 0, 0, 0, 0, 0, podList.error()) : new PodSummary(
                pods.size(), phase(pods, "Running"), phase(pods, "Pending"), phase(pods, "Failed"), phase(pods, "Succeeded"),
                pods.stream().filter(p -> !List.of("Running", "Pending", "Failed", "Succeeded").contains(ClusterStatus.phase(p))).count(),
                pods.stream().filter(ClusterStatus::ready).count(),
                pods.stream().filter(p -> "Running".equals(ClusterStatus.phase(p)) && !ClusterStatus.ready(p)).count(),
                tektonPodKeys.size(), null);

        List<Deployment> deployments = deploymentList.as(Deployment.class);
        DeploymentSummary deploymentSummary = !deploymentList.ok() ? new DeploymentSummary(0, 0, 0, 0, 0, 0, deploymentList.error())
                : new DeploymentSummary(deployments.size(), deployments.stream().filter(ClusterStatus::isReady).count(),
                        deployments.stream().filter(d -> !ClusterStatus.isReady(d)).count(),
                        deployments.stream().mapToLong(ClusterStatus::desired).sum(),
                        deployments.stream().mapToLong(ClusterStatus::readyReplicas).sum(),
                        deployments.stream().mapToLong(ClusterStatus::unavailable).sum(), null);

        List<Node> nodes = nodeList.as(Node.class);
        NodeSummary nodeSummary = !nodeList.ok() ? new NodeSummary(0, 0, 0, nodeList.error())
                : new NodeSummary(nodes.size(), nodes.stream().filter(ClusterStatus::ready).count(),
                        nodes.stream().filter(n -> !ClusterStatus.ready(n)).count(), null);

        Instant since = clock.instant().minusSeconds(properties.warningWindowMinutes() * 60L);
        List<Event> recentWarnings = eventList.as(Event.class).stream()
                .filter(e -> "Warning".equals(e.getType()))
                .filter(e -> {
                    Instant seen = ClusterStatus.lastSeen(e);
                    return seen != null && !seen.isBefore(since);
                })
                .toList();
        List<Event> warnings = recentWarnings.stream().filter(e -> !aboutTekton(e, tektonPodKeys)).toList();
        WarningSummary warningSummary = !eventList.ok()
                ? new WarningSummary(properties.warningWindowMinutes(), 0, 0, List.of(), List.of(), eventList.error())
                : new WarningSummary(properties.warningWindowMinutes(), warnings.size(), recentWarnings.size() - warnings.size(),
                        top(warnings, e -> Objects.requireNonNullElse(e.getReason(), "Unknown"), MAX_REASONS),
                        top(warnings, e -> Objects.requireNonNullElse(ClusterStatus.namespace(e), "(cluster)"), MAX_REASONS), null);

        List<DeploymentReadiness> readiness = deployments.stream()
                .sorted(Comparator.comparingInt(ClusterStatus::unavailable).reversed()
                        .thenComparing(ClusterStatus::namespace, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(ClusterStatus::name, Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(MAX_DEPLOYMENTS)
                .map(d -> new DeploymentReadiness(ClusterStatus.namespace(d), ClusterStatus.name(d), ClusterStatus.desired(d),
                        ClusterStatus.readyReplicas(d), ClusterStatus.available(d), ClusterStatus.unavailable(d)))
                .toList();

        List<UnhealthyWorkload> unhealthy = unhealthy(deployments, statefulSetList.as(StatefulSet.class), daemonSetList.as(DaemonSet.class), pods);
        Map<String, Map<String, Long>> perNamespace = everyNamespace ? namespaceCounts(pods, deployments, warnings, unhealthy) : Map.of();
        return new Snapshot(new ClusterHealth(namespace == null ? "all namespaces" : "namespace " + namespace, namespace, clock.instant(), podSummary,
                deploymentSummary, nodeSummary, warningSummary, readiness, namespaces(pods, deployments, warnings, everyNamespace),
                unhealthy.stream().limit(MAX_UNHEALTHY).toList(), unhealthy.size(), List.copyOf(issues)), perNamespace);
    }

    private static Map<String, Map<String, Long>> namespaceCounts(List<Pod> pods, List<Deployment> deployments, List<Event> warnings,
                                                                  List<UnhealthyWorkload> unhealthy) {
        Map<String, Map<String, Long>> counts = new TreeMap<>();
        Function<String, Map<String, Long>> of = ns -> counts.computeIfAbsent(Objects.requireNonNullElse(ns, "(cluster)"), k -> new TreeMap<>());
        for (Pod pod : pods) {
            Map<String, Long> c = of.apply(ClusterStatus.namespace(pod));
            c.merge("pods", 1L, Long::sum);
            if (!ClusterStatus.healthy(pod)) {
                c.merge("unhealthyPods", 1L, Long::sum);
            }
            switch (ClusterStatus.phase(pod)) {
                case "Failed" -> c.merge("failedPods", 1L, Long::sum);
                case "Pending" -> c.merge("pendingPods", 1L, Long::sum);
                case "Running" -> {
                    if (!ClusterStatus.ready(pod)) {
                        c.merge("runningNotReady", 1L, Long::sum);
                    }
                }
                default -> {
                }
            }
        }
        deployments.stream().filter(d -> !ClusterStatus.isReady(d)).forEach(d -> of.apply(ClusterStatus.namespace(d)).merge("unreadyDeployments", 1L, Long::sum));
        warnings.forEach(e -> of.apply(ClusterStatus.namespace(e)).merge("warnings", 1L, Long::sum));
        unhealthy.forEach(w -> of.apply(w.namespace()).merge("unhealthyWorkloads", 1L, Long::sum));
        return counts;
    }

    private Listing read(KubernetesResourceType type, String namespace, String section,
                         List<Issue> issues) {
        Listing listing = inventory.listing(type, namespace);
        if (!listing.ok()) {
            issues.add(new Issue(section, listing.error(), listing.forbidden()));
        } else if (!listing.complete()) {
            issues.add(new Issue(section, "Only the first " + listing.items().size() + " " + type.plural()
                    + " were read (cluster-inspection.max-items); numbers cover those", false));
        }
        return listing;
    }

    private static long phase(List<Pod> pods, String phase) {
        return pods.stream().filter(p -> phase.equals(ClusterStatus.phase(p))).count();
    }

    /** Events about TaskRuns, PipelineRuns or their execution Pods. */
    private static boolean aboutTekton(Event event, Set<String> tektonPodKeys) {
        if (event.getInvolvedObject() == null) {
            return false;
        }
        String kind = event.getInvolvedObject().getKind();
        if (("TaskRun".equals(kind) || "PipelineRun".equals(kind)) && event.getInvolvedObject().getApiVersion() != null
                && event.getInvolvedObject().getApiVersion().startsWith("tekton.dev/")) {
            return true;
        }
        String namespace = event.getInvolvedObject().getNamespace() != null ? event.getInvolvedObject().getNamespace() : ClusterStatus.namespace(event);
        return "Pod".equals(kind) && tektonPodKeys.contains(namespace + "/" + event.getInvolvedObject().getName());
    }

    private static <T> List<Count> top(List<T> items, Function<T, String> key, int max) {
        return items.stream().collect(Collectors.groupingBy(key, TreeMap::new, Collectors.counting())).entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .limit(max).map(e -> new Count(e.getKey(), e.getValue())).toList();
    }

    private List<NamespaceWorkloads> namespaces(List<Pod> pods, List<Deployment> deployments, List<Event> warnings, boolean all) {
        Map<String, long[]> byNamespace = new TreeMap<>();
        for (Pod pod : pods) {
            long[] counts = byNamespace.computeIfAbsent(ClusterStatus.namespace(pod), k -> new long[5]);
            counts[0]++;
            if (ClusterStatus.healthy(pod)) {
                counts[1]++;
            } else {
                counts[2]++;
            }
        }
        deployments.stream().filter(d -> !ClusterStatus.isReady(d))
                .forEach(d -> byNamespace.computeIfAbsent(ClusterStatus.namespace(d), k -> new long[5])[3]++);
        warnings.forEach(e -> byNamespace.computeIfAbsent(Objects.requireNonNullElse(ClusterStatus.namespace(e), "(cluster)"), k -> new long[5])[4]++);
        return byNamespace.entrySet().stream()
                .map(e -> new NamespaceWorkloads(e.getKey(), e.getValue()[0], e.getValue()[1], e.getValue()[2], e.getValue()[3], e.getValue()[4]))
                .sorted(Comparator.comparingLong((NamespaceWorkloads n) -> n.unhealthyPods() + n.unreadyDeployments()).reversed()
                        .thenComparing(Comparator.comparingLong(NamespaceWorkloads::pods).reversed())
                        .thenComparing(NamespaceWorkloads::namespace))
                .limit(all ? Long.MAX_VALUE : MAX_NAMESPACES)
                .toList();
    }

    private List<UnhealthyWorkload> unhealthy(List<Deployment> deployments, List<StatefulSet> statefulSets, List<DaemonSet> daemonSets,
                                              List<Pod> pods) {
        List<UnhealthyWorkload> result = new ArrayList<>();
        deployments.stream().filter(d -> !ClusterStatus.isReady(d)).forEach(d -> result.add(new UnhealthyWorkload("Deployment",
                ClusterStatus.namespace(d), ClusterStatus.name(d), "DEGRADED", ClusterStatus.readyReplicas(d) + "/" + ClusterStatus.desired(d),
                text(ClusterStatus.reason(d)))));
        statefulSets.stream().filter(s -> ClusterStatus.readyReplicas(s) < ClusterStatus.desired(s)).forEach(s -> result.add(new UnhealthyWorkload(
                "StatefulSet", ClusterStatus.namespace(s), ClusterStatus.name(s), "DEGRADED", ClusterStatus.readyReplicas(s) + "/" + ClusterStatus.desired(s),
                "Ready replicas below desired")));
        daemonSets.stream().filter(d -> ClusterStatus.readyReplicas(d) < ClusterStatus.desired(d)).forEach(d -> result.add(new UnhealthyWorkload(
                "DaemonSet", ClusterStatus.namespace(d), ClusterStatus.name(d), "DEGRADED", ClusterStatus.readyReplicas(d) + "/" + ClusterStatus.desired(d),
                "Ready Pods below scheduled")));
        Map<String, Integer> order = new LinkedHashMap<>(Map.of("Failed", 0, "Unknown", 1, "Pending", 2, "Running", 3));
        pods.stream().filter(p -> !ClusterStatus.healthy(p))
                .sorted(Comparator.comparingInt((Pod p) -> order.getOrDefault(ClusterStatus.phase(p), 4))
                        .thenComparing(ClusterStatus::namespace, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(ClusterStatus::name, Comparator.nullsLast(Comparator.naturalOrder())))
                .forEach(p -> result.add(new UnhealthyWorkload("Pod", ClusterStatus.namespace(p), ClusterStatus.name(p),
                        "Running".equals(ClusterStatus.phase(p)) ? "NOT_READY" : ClusterStatus.phase(p).toUpperCase(Locale.ROOT),
                        ClusterStatus.readyContainers(p), text(ClusterStatus.reason(p)))));
        return result;
    }

    private String text(String value) {
        return sanitizer.sanitizeMessage(value, 300);
    }
}
