package com.hackathon.agent.ai.reliability.tool;

import com.hackathon.agent.kubernetes.KubernetesResourceType;

import com.hackathon.agent.config.KubernetesProperties;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.KubernetesResourceList;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.api.model.ListOptionsBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.RequestConfigBuilder;
import java.util.List;

/**
 * Lists the allowed Kubernetes resource types for the reliability agent, one page at a time. Only list requests are
 * made: there is no method that creates, changes, deletes or executes anything, and no way to pass an API path, a
 * field selector or a query string. Selectors are built by the caller from validated values.
 * <p>
 * Uses the application's Kubernetes client (same connection and credentials) with a request timeout and no retries.
 */
public class KubernetesResourceReader {

    /** One page of a list and the token for the next one (null when there is none). */
    public record Page(List<? extends HasMetadata> items, String continueToken) {
    }

    private final KubernetesClient client;

    public KubernetesResourceReader(KubernetesClient client, KubernetesProperties kubernetes) {
        // Not a bean and never closed: closing it would close the connection shared with the collector.
        this(client.newClient(new RequestConfigBuilder(client.getConfiguration().getRequestConfig())
                        .withRequestTimeout(kubernetes.requestTimeoutMs())
                        .withRequestRetryBackoffLimit(0)
                        .build())
                .adapt(KubernetesClient.class));
    }

    /** For tests: uses the given client as it is. */
    KubernetesResourceReader(KubernetesClient client) {
        this.client = client;
    }

    /**
     * @param namespace     the namespace of a namespaced type; ignored for cluster-scoped types
     * @param labelSelector a validated label selector, or null
     * @param fieldSelector a selector built from validated values, or null
     * @throws ReliabilityToolException when the request is refused or the API cannot be reached
     */
    public Page list(KubernetesResourceType type, String namespace, String labelSelector, String fieldSelector, int limit,
                     String continueToken) {
        ListOptions options = new ListOptionsBuilder().withLimit((long) limit).withContinue(continueToken)
                .withLabelSelector(labelSelector).withFieldSelector(fieldSelector).build();
        String operation = "list " + type.plural() + (type.namespaced() ? " in namespace " + namespace : "");
        try {
            KubernetesResourceList<? extends HasMetadata> list = switch (type) {
                case PODS -> client.pods().inNamespace(namespace).list(options);
                case DEPLOYMENTS -> client.apps().deployments().inNamespace(namespace).list(options);
                case REPLICASETS -> client.apps().replicaSets().inNamespace(namespace).list(options);
                case STATEFULSETS -> client.apps().statefulSets().inNamespace(namespace).list(options);
                case DAEMONSETS -> client.apps().daemonSets().inNamespace(namespace).list(options);
                case SERVICES -> client.services().inNamespace(namespace).list(options);
                case NODES -> client.nodes().list(options);
                case NAMESPACES -> client.namespaces().list(options);
                case JOBS -> client.batch().v1().jobs().inNamespace(namespace).list(options);
                case CRONJOBS -> client.batch().v1().cronjobs().inNamespace(namespace).list(options);
                case EVENTS -> client.v1().events().inNamespace(namespace).list(options);
                case PERSISTENTVOLUMECLAIMS -> client.persistentVolumeClaims().inNamespace(namespace).list(options);
            };
            String next = list.getMetadata() == null ? null : list.getMetadata().getContinue();
            return new Page(list.getItems() == null ? List.of() : list.getItems(), next == null || next.isBlank() ? null : next);
        } catch (KubernetesClientException e) {
            throw new ReliabilityToolException(describe(operation, e.getCode()));
        } catch (RuntimeException e) {
            throw new ReliabilityToolException(operation + " failed: " + e.getClass().getSimpleName());
        }
    }

    /** Only the operation and the HTTP status: response bodies may contain anything. */
    static String describe(String operation, int code) {
        if (code <= 0) {
            // Fabric8 reports connection failures and timeouts without an HTTP status (0 or -1).
            return operation + " failed: the Kubernetes API could not be reached";
        }
        return switch (code) {
            case 401, 403 -> operation + " is not permitted for the application's service account (HTTP " + code + ")";
            case 404 -> operation + " failed: not found (HTTP 404; the namespace or resource type may not exist)";
            default -> operation + " failed: HTTP " + code;
        };
    }
}
