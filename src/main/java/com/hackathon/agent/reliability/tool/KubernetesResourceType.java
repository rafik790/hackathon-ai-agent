package com.hackathon.agent.reliability.tool;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * The only Kubernetes resource types the reliability agent may inspect, with the filters that apply to each. Secrets
 * and ConfigMaps are deliberately not listed.
 */
public enum KubernetesResourceType {
    PODS("pods", true, Set.of("name", "labelSelector", "phase", "ready", "nodeName"), List.of("Pending", "Running", "Succeeded", "Failed", "Unknown")),
    DEPLOYMENTS("deployments", true, Set.of("name", "labelSelector", "ready", "available"), List.of()),
    REPLICASETS("replicasets", true, Set.of("name", "labelSelector", "ready"), List.of()),
    STATEFULSETS("statefulsets", true, Set.of("name", "labelSelector", "ready"), List.of()),
    DAEMONSETS("daemonsets", true, Set.of("name", "labelSelector", "ready"), List.of()),
    SERVICES("services", true, Set.of("name", "labelSelector", "serviceType"), List.of()),
    NODES("nodes", false, Set.of("name", "labelSelector", "ready"), List.of()),
    NAMESPACES("namespaces", false, Set.of("name", "labelSelector", "phase"), List.of("Active", "Terminating")),
    JOBS("jobs", true, Set.of("name", "labelSelector", "status"), List.of()),
    CRONJOBS("cronjobs", true, Set.of("name", "labelSelector", "suspended"), List.of()),
    EVENTS("events", true, Set.of("type", "reason", "involvedObjectName", "sinceMinutes"), List.of()),
    PERSISTENTVOLUMECLAIMS("persistentvolumeclaims", true, Set.of("name", "labelSelector", "phase"), List.of("Pending", "Bound", "Lost"));

    private final String plural;
    private final boolean namespaced;
    private final Set<String> filters;
    private final List<String> phases;

    KubernetesResourceType(String plural, boolean namespaced, Set<String> filters, List<String> phases) {
        this.plural = plural;
        this.namespaced = namespaced;
        this.filters = filters;
        this.phases = phases;
    }

    public String plural() {
        return plural;
    }

    /** Namespaced resources are listed per namespace; nodes and namespaces are cluster-scoped. */
    public boolean namespaced() {
        return namespaced;
    }

    public Set<String> filters() {
        return filters;
    }

    /** Values the phase filter accepts for this type; empty when it has no phase. */
    public List<String> phases() {
        return phases;
    }

    public static List<String> plurals() {
        return Arrays.stream(values()).map(KubernetesResourceType::plural).toList();
    }

    public static Optional<KubernetesResourceType> of(String plural) {
        return Arrays.stream(values()).filter(t -> t.plural.equals(plural == null ? null : plural.toLowerCase(Locale.ROOT))).findFirst();
    }
}
