package com.hackathon.agent.cluster;

import com.hackathon.agent.config.KubernetesProperties;
import com.hackathon.agent.reliability.tool.KubernetesResourceType;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.KubernetesResourceList;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.api.model.ListOptionsBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.RequestConfigBuilder;
import java.util.List;

/**
 * Lists one allowed resource type in one namespace or across all namespaces, one page at a time. Only list requests:
 * no method creates, changes, deletes, executes or reads Secrets or ConfigMaps (they are not in
 * {@link KubernetesResourceType}). Uses the application's Kubernetes client and credentials, with a request timeout
 * and no retries.
 */
public class ClusterResourceReader {

    /** One page and the token of the next one (null when there is none). */
    public record Page(List<? extends HasMetadata> items, String continueToken) {
    }

    /** The request was refused or failed; the message names the operation and status only. */
    public static class ClusterReadException extends RuntimeException {

        private final boolean forbidden;

        ClusterReadException(String message, boolean forbidden) {
            super(message);
            this.forbidden = forbidden;
        }

        public boolean forbidden() {
            return forbidden;
        }
    }

    private final KubernetesClient client;

    public ClusterResourceReader(KubernetesClient client, KubernetesProperties kubernetes) {
        // Not a bean and never closed: closing it would close the connection shared with the collector.
        this(client.newClient(new RequestConfigBuilder(client.getConfiguration().getRequestConfig())
                        .withRequestTimeout(kubernetes.requestTimeoutMs())
                        .withRequestRetryBackoffLimit(0)
                        .build())
                .adapt(KubernetesClient.class));
    }

    ClusterResourceReader(KubernetesClient client) {
        this.client = client;
    }

    /** @param namespace a namespace, or null for all namespaces (cluster-scoped types ignore it) */
    public Page list(KubernetesResourceType type, String namespace, int limit, String continueToken) {
        ListOptions options = new ListOptionsBuilder().withLimit((long) limit).withContinue(continueToken).build();
        boolean all = namespace == null;
        String operation = "list " + type.plural() + (!type.namespaced() ? "" : all ? " in all namespaces" : " in namespace " + namespace);
        try {
            KubernetesResourceList<? extends HasMetadata> list = switch (type) {
                case PODS -> all ? client.pods().inAnyNamespace().list(options) : client.pods().inNamespace(namespace).list(options);
                case DEPLOYMENTS -> all ? client.apps().deployments().inAnyNamespace().list(options)
                        : client.apps().deployments().inNamespace(namespace).list(options);
                case REPLICASETS -> all ? client.apps().replicaSets().inAnyNamespace().list(options)
                        : client.apps().replicaSets().inNamespace(namespace).list(options);
                case STATEFULSETS -> all ? client.apps().statefulSets().inAnyNamespace().list(options)
                        : client.apps().statefulSets().inNamespace(namespace).list(options);
                case DAEMONSETS -> all ? client.apps().daemonSets().inAnyNamespace().list(options)
                        : client.apps().daemonSets().inNamespace(namespace).list(options);
                case SERVICES -> all ? client.services().inAnyNamespace().list(options) : client.services().inNamespace(namespace).list(options);
                case JOBS -> all ? client.batch().v1().jobs().inAnyNamespace().list(options)
                        : client.batch().v1().jobs().inNamespace(namespace).list(options);
                case CRONJOBS -> all ? client.batch().v1().cronjobs().inAnyNamespace().list(options)
                        : client.batch().v1().cronjobs().inNamespace(namespace).list(options);
                case EVENTS -> all ? client.v1().events().inAnyNamespace().list(options) : client.v1().events().inNamespace(namespace).list(options);
                case PERSISTENTVOLUMECLAIMS -> all ? client.persistentVolumeClaims().inAnyNamespace().list(options)
                        : client.persistentVolumeClaims().inNamespace(namespace).list(options);
                case NODES -> client.nodes().list(options);
                case NAMESPACES -> client.namespaces().list(options);
            };
            String next = list.getMetadata() == null ? null : list.getMetadata().getContinue();
            return new Page(list.getItems() == null ? List.of() : list.getItems(), next == null || next.isBlank() ? null : next);
        } catch (KubernetesClientException e) {
            throw new ClusterReadException(describe(operation, e.getCode()), e.getCode() == 401 || e.getCode() == 403);
        } catch (RuntimeException e) {
            throw new ClusterReadException(operation + " failed: " + e.getClass().getSimpleName(), false);
        }
    }

    /** Only the operation and the HTTP status: response bodies may contain anything. */
    static String describe(String operation, int code) {
        if (code <= 0) {
            return operation + " failed: the Kubernetes API could not be reached";
        }
        return switch (code) {
            case 401, 403 -> operation + " is not permitted for the application's service account (HTTP " + code + ")";
            case 404 -> operation + " failed: not found (HTTP 404)";
            default -> operation + " failed: HTTP " + code;
        };
    }
}
