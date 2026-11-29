package com.hackathon.agent.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hackathon.agent.cluster.api.ClusterDtos.ClusterHealth;
import com.hackathon.agent.cluster.api.ClusterDtos.Count;
import com.hackathon.agent.cluster.api.ClusterDtos.NamespaceWorkloads;
import com.hackathon.agent.cluster.api.ClusterDtos.ResourceDetail;
import com.hackathon.agent.cluster.api.ClusterDtos.ResourcePage;
import com.hackathon.agent.cluster.api.ClusterDtos.UnhealthyWorkload;
import com.hackathon.agent.config.MonitoringProperties;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.exception.InvalidRequestException;
import com.hackathon.agent.exception.ResourceNotFoundException;
import com.hackathon.agent.reliability.tool.KubernetesResourceType;
import io.fabric8.kubernetes.api.model.ContainerStateWaitingBuilder;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.EventBuilder;
import io.fabric8.kubernetes.api.model.EventListBuilder;
import io.fabric8.kubernetes.api.model.NamespaceListBuilder;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeBuilder;
import io.fabric8.kubernetes.api.model.NodeListBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodListBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.apps.DaemonSetListBuilder;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentListBuilder;
import io.fabric8.kubernetes.api.model.apps.StatefulSetListBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Health and explorer with the real Fabric8 client against Fabric8's mock API server: cluster-wide list requests,
 * Tekton Pod exclusion, aggregation, namespace scope, caching, permissions and details.
 */
@EnableKubernetesMockClient
class ClusterInspectionTest {

    static final Instant NOW = Instant.parse("2026-11-29T12:00:00Z");
    static final ClusterInspectionProperties PROPERTIES = new ClusterInspectionProperties(30, 500, 5000, 60, false, 300_000, 30);
    static final MonitoringProperties MONITORING = new MonitoringProperties(true, 15000, 5000, List.of("hackathon"), null, 200,
            new MonitoringProperties.Tekton("tekton.dev", "v1"));

    KubernetesMockServer server;
    KubernetesClient client;

    @AfterEach
    void onlyListRequestsWereSent() throws InterruptedException {
        int count = server.getRequestCount();
        for (int i = 0; i < count; i++) {
            var request = server.takeRequest(1, TimeUnit.SECONDS);
            if (request != null) {
                assertThat(request.getMethod()).as("read-only").isEqualTo("GET");
                assertThat(request.getPath()).doesNotContain("secrets").doesNotContain("configmaps");
            }
        }
    }

    // ---------------------------------------------------------------- health

    @Test
    void aggregatesApplicationWorkloadsOfAllNamespacesWithoutTektonExecutionPods() {
        clusterWide();

        ClusterHealth health = healthService(inventory()).health(null);

        assertThat(health.scope()).isEqualTo("all namespaces");
        // 6 application Pods in 3 namespaces; 3 Tekton execution Pods left out.
        assertThat(health.pods().total()).isEqualTo(6);
        assertThat(health.pods().tektonExcluded()).isEqualTo(3);
        assertThat(health.pods().running()).isEqualTo(3);
        assertThat(health.pods().pending()).isEqualTo(1);
        assertThat(health.pods().failed()).isEqualTo(1);
        assertThat(health.pods().succeeded()).isEqualTo(1);
        // Running is not ready: one Running Pod fails its Ready condition.
        assertThat(health.pods().ready()).isEqualTo(2);
        assertThat(health.pods().runningNotReady()).isEqualTo(1);
        assertThat(health.deployments().total()).isEqualTo(2);
        assertThat(health.deployments().unready()).isEqualTo(1);
        assertThat(health.deployments().desiredReplicas()).isEqualTo(5);
        assertThat(health.deployments().readyReplicas()).isEqualTo(3);
        assertThat(health.deployments().unavailableReplicas()).isEqualTo(2);
        assertThat(health.nodes().total()).isEqualTo(2);
        assertThat(health.nodes().notReady()).isEqualTo(1);
        // Warnings of the last hour about application objects; the one about a TaskRun Pod and the old one do not count.
        assertThat(health.warnings().count()).isEqualTo(2);
        assertThat(health.warnings().tektonExcluded()).isEqualTo(1);
        assertThat(health.warnings().byReason()).containsExactly(new Count("BackOff", 1), new Count("FailedScheduling", 1));
        assertThat(health.warnings().byNamespace()).extracting(Count::name).containsExactly("payments", "shop");
        assertThat(health.deploymentReadiness().getFirst().name()).isEqualTo("api");
        assertThat(health.deploymentReadiness().getFirst().unavailable()).isEqualTo(2);
        assertThat(health.namespaces()).extracting(NamespaceWorkloads::namespace).containsExactly("shop", "batch", "payments");
        assertThat(health.namespaces().getFirst().unhealthyPods()).isEqualTo(1);
        assertThat(health.unhealthyWorkloads()).extracting(UnhealthyWorkload::kind, UnhealthyWorkload::name).containsExactly(
                org.assertj.core.groups.Tuple.tuple("Deployment", "api"),
                org.assertj.core.groups.Tuple.tuple("Pod", "report-x1"),
                org.assertj.core.groups.Tuple.tuple("Pod", "worker-0"),
                org.assertj.core.groups.Tuple.tuple("Pod", "api-2"));
        assertThat(health.unhealthyWorkloads().get(3).status()).isEqualTo("NOT_READY");
        assertThat(health.unhealthyWorkloads().get(3).reason()).isEqualTo("app: CrashLoopBackOff");
        assertThat(health.issues()).isEmpty();
    }

    @Test
    void oneNamespaceIsListedInThatNamespaceOnly() {
        server.expect().get().withPath("/api/v1/namespaces/shop/pods?limit=500").andReturn(200, new PodListBuilder()
                .withItems(pod("shop", "api-1", "Running", true), taskRunPod("shop", "build-x-unit-test-pod")).build()).once();
        server.expect().get().withPath("/apis/apps/v1/namespaces/shop/deployments?limit=500").andReturn(200, new DeploymentListBuilder().build()).once();
        server.expect().get().withPath("/apis/apps/v1/namespaces/shop/statefulsets?limit=500").andReturn(200, new StatefulSetListBuilder().build()).once();
        server.expect().get().withPath("/apis/apps/v1/namespaces/shop/daemonsets?limit=500").andReturn(200, new DaemonSetListBuilder().build()).once();
        server.expect().get().withPath("/api/v1/namespaces/shop/events?limit=500").andReturn(200, new EventListBuilder().build()).once();
        server.expect().get().withPath("/api/v1/nodes?limit=500").andReturn(200, new NodeListBuilder().build()).once();

        ClusterHealth health = healthService(inventory()).health("shop");

        assertThat(health.scope()).isEqualTo("namespace shop");
        assertThat(health.pods().total()).isEqualTo(1);
        assertThat(health.pods().tektonExcluded()).isEqualTo(1);
    }

    @Test
    void aMissingClusterPermissionIsReportedPerSection() {
        server.expect().get().withPath("/api/v1/pods?limit=500").andReturn(403, "{}").once();
        server.expect().get().withPath("/apis/apps/v1/deployments?limit=500").andReturn(200, new DeploymentListBuilder()
                .withItems(deployment("shop", "web", 1, 1)).build()).once();
        server.expect().get().withPath("/apis/apps/v1/statefulsets?limit=500").andReturn(200, new StatefulSetListBuilder().build()).once();
        server.expect().get().withPath("/apis/apps/v1/daemonsets?limit=500").andReturn(200, new DaemonSetListBuilder().build()).once();
        server.expect().get().withPath("/api/v1/events?limit=500").andReturn(403, "{}").once();
        server.expect().get().withPath("/api/v1/nodes?limit=500").andReturn(403, "{}").once();

        ClusterHealth health = healthService(inventory()).health(null);

        assertThat(health.pods().error()).isEqualTo("list pods in all namespaces is not permitted for the application's service account (HTTP 403)");
        assertThat(health.deployments().error()).isNull();
        assertThat(health.deployments().total()).isEqualTo(1);
        assertThat(health.issues()).extracting(i -> i.section() + ":" + i.forbidden()).containsExactly("Pods:true", "Events:true", "Nodes:true");
    }

    @Test
    void listsArePagedSharedAndBounded() {
        ClusterInspectionProperties small = new ClusterInspectionProperties(30, 2, 100, 60, false, 300_000, 30);
        server.expect().get().withPath("/api/v1/pods?limit=2").andReturn(200, new PodListBuilder().withNewMetadata().withContinue("p2").endMetadata()
                .withItems(pod("shop", "a", "Running", true), pod("shop", "b", "Running", true)).build()).once();
        server.expect().get().withPath("/api/v1/pods?continue=p2&limit=2").andReturn(200, new PodListBuilder()
                .withItems(pod("shop", "c", "Running", true)).build()).once();
        ClusterInventory inventory = new ClusterInventory(new ClusterResourceReader(client), small, Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(inventory.listing(KubernetesResourceType.PODS, null).items()).hasSize(3);
        assertThat(inventory.listing(KubernetesResourceType.PODS, null).complete()).isTrue();
        // The second request is served from the shared list.
        assertThat(server.getRequestCount()).isEqualTo(2);

        ClusterInspectionProperties capped = new ClusterInspectionProperties(30, 2, 100, 60, false, 300_000, 30);
        server.expect().get().withPath("/api/v1/namespaces/shop/pods?limit=2").andReturn(200, new PodListBuilder().withNewMetadata()
                .withContinue("more").endMetadata().withItems(pod("shop", "a", "Running", true), pod("shop", "b", "Running", true)).build()).always();
        ClusterInventory cappedInventory = new ClusterInventory(new ClusterResourceReader(client),
                new ClusterInspectionProperties(30, 2, 2, 60, false, 300_000, 30), Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(capped.maxItems()).isEqualTo(100);
        assertThat(cappedInventory.listing(KubernetesResourceType.PODS, "shop").complete()).isFalse();
    }

    // ---------------------------------------------------------------- explorer

    @Test
    void theExplorerSearchesFiltersAndPagesOneTypeAndMarksTektonPods() {
        clusterWide();
        ClusterExplorerService explorer = explorer(inventory());

        ResourcePage all = explorer.list(KubernetesResourceType.PODS, null, null, null, false, 0, 20);
        assertThat(all.totalElements()).isEqualTo(9);
        assertThat(all.items().getFirst().healthy()).isFalse();
        assertThat(all.items()).filteredOn(r -> r.tektonExecution()).hasSize(3);
        assertThat(all.statusOptions()).contains("NOT_READY");

        assertThat(explorer.list(KubernetesResourceType.PODS, null, null, null, true, 0, 20).totalElements()).isEqualTo(6);
        ResourcePage notReady = explorer.list(KubernetesResourceType.PODS, null, null, "not_ready", true, 0, 20);
        assertThat(notReady.items()).extracting(r -> r.name()).containsExactly("api-2");
        assertThat(notReady.items().getFirst().attributes()).containsEntry("restarts", 4).containsEntry("node", "node-1");
        ResourcePage search = explorer.list(KubernetesResourceType.PODS, null, "payments", null, false, 0, 20);
        assertThat(search.items()).allMatch(r -> "payments".equals(r.namespace()));
        ResourcePage paged = explorer.list(KubernetesResourceType.PODS, null, null, null, false, 1, 4);
        assertThat(paged.items()).hasSize(4);
        assertThat(paged.page()).isEqualTo(1);
    }

    @Test
    void podDetailsShowContainersConditionsAndRecentEvents() {
        clusterWide();
        server.expect().get().withPath("/api/v1/namespaces/shop/pods?limit=500").andReturn(200, new PodListBuilder()
                .withItems(pod("shop", "api-2", "Running", false)).build()).once();
        server.expect().get().withPath("/api/v1/namespaces/shop/events?limit=500").andReturn(200, new EventListBuilder()
                .withItems(event("shop", "Pod", "api-2", "BackOff", NOW.minusSeconds(600))).build()).once();

        ResourceDetail detail = explorer(inventory()).detail(KubernetesResourceType.PODS, "shop", "api-2");

        assertThat(detail.status()).isEqualTo("NOT_READY");
        assertThat(detail.fields()).containsEntry("phase", "Running").containsEntry("readyCondition", false).containsEntry("readyContainers", "0/1");
        assertThat(detail.containers()).singleElement().satisfies(c -> {
            assertThat(c.state()).isEqualTo("waiting");
            assertThat(c.reason()).isEqualTo("CrashLoopBackOff");
            assertThat(c.restartCount()).isEqualTo(4);
        });
        assertThat(detail.conditions()).extracting(c -> c.type()).contains("Ready");
        assertThat(detail.events()).singleElement().satisfies(e -> assertThat(e.reason()).isEqualTo("BackOff"));
    }

    @Test
    void nodesAreClusterScopedAndShowCapacity() {
        clusterWide();
        ClusterExplorerService explorer = explorer(inventory());

        ResourcePage nodes = explorer.list(KubernetesResourceType.NODES, "shop", null, null, false, 0, 20);
        ResourceDetail node = explorer.detail(KubernetesResourceType.NODES, null, "node-1");

        assertThat(nodes.clusterScoped()).isTrue();
        assertThat(nodes.scope()).isEqualTo("cluster");
        assertThat(nodes.totalElements()).isEqualTo(2);
        @SuppressWarnings("unchecked")
        Map<String, String> capacity = (Map<String, String>) node.fields().get("capacity");
        assertThat(capacity).containsEntry("cpu", "4").containsEntry("memory", "16Gi");
        assertThat(node.status()).isEqualTo("READY");
    }

    @Test
    void invalidRequestsAndUnknownResourcesAreRefused() {
        assertThatThrownBy(() -> ClusterExplorerService.type("secrets")).isInstanceOf(InvalidRequestException.class);
        assertThatThrownBy(() -> ClusterExplorerService.namespace("Bad_NS")).isInstanceOf(InvalidRequestException.class);
        assertThat(ClusterExplorerService.namespace(" ")).isNull();
        ClusterExplorerService explorer = explorer(inventory());
        assertThatThrownBy(() -> explorer.list(KubernetesResourceType.PODS, null, null, null, false, 0, 500)).isInstanceOf(InvalidRequestException.class);
        assertThatThrownBy(() -> explorer.detail(KubernetesResourceType.PODS, null, "x")).isInstanceOf(InvalidRequestException.class);
        server.expect().get().withPath("/api/v1/namespaces/shop/pods?limit=500").andReturn(200, new PodListBuilder().build()).once();
        assertThatThrownBy(() -> explorer.detail(KubernetesResourceType.PODS, "shop", "missing")).isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void namespacesComeFromTheClusterOrFallBackToTheMonitoredOnes() {
        server.expect().get().withPath("/api/v1/namespaces?limit=500").andReturn(200, new NamespaceListBuilder()
                .addNewItem().withNewMetadata().withName("shop").endMetadata().endItem()
                .addNewItem().withNewMetadata().withName("batch").endMetadata().endItem().build()).once();
        assertThat(explorer(inventory()).namespaces().namespaces()).containsExactly("batch", "shop");

        server.expect().get().withPath("/api/v1/namespaces?limit=500").andReturn(403, "{}").once();
        var fallback = explorer(inventory()).namespaces();
        assertThat(fallback.source()).isEqualTo("monitored");
        assertThat(fallback.namespaces()).containsExactly("hackathon");
        assertThat(fallback.error()).contains("not permitted");
    }

    // ---------------------------------------------------------------- fixtures

    /** Pods, workloads, events and nodes of three namespaces, listed across all namespaces. */
    private void clusterWide() {
        server.expect().get().withPath("/api/v1/pods?limit=500").andReturn(200, new PodListBuilder().withItems(
                pod("shop", "api-1", "Running", true), pod("shop", "api-2", "Running", false), pod("shop", "web-1", "Running", true),
                pod("payments", "worker-0", "Pending", false), pod("batch", "report-x1", "Failed", false), pod("batch", "report-x0", "Succeeded", false),
                taskRunPod("shop", "build-abc-unit-test-pod"), taskRunPod("payments", "deploy-xyz-deploy-pod"), affinityAssistant("shop")).build()).always();
        server.expect().get().withPath("/apis/apps/v1/deployments?limit=500").andReturn(200, new DeploymentListBuilder()
                .withItems(deployment("shop", "web", 2, 2), deployment("shop", "api", 3, 1)).build()).always();
        server.expect().get().withPath("/apis/apps/v1/statefulsets?limit=500").andReturn(200, new StatefulSetListBuilder().build()).always();
        server.expect().get().withPath("/apis/apps/v1/daemonsets?limit=500").andReturn(200, new DaemonSetListBuilder().build()).always();
        server.expect().get().withPath("/api/v1/events?limit=500").andReturn(200, new EventListBuilder().withItems(
                event("shop", "Pod", "api-2", "BackOff", NOW.minusSeconds(300)),
                event("payments", "Pod", "worker-0", "FailedScheduling", NOW.minusSeconds(600)),
                event("shop", "Pod", "build-abc-unit-test-pod", "Failed", NOW.minusSeconds(120)),
                event("shop", "Pod", "api-2", "Unhealthy", NOW.minusSeconds(7200))).build()).always();
        server.expect().get().withPath("/api/v1/nodes?limit=500").andReturn(200, new NodeListBuilder()
                .withItems(node("node-1", true), node("node-2", false)).build()).always();
    }

    private ClusterInventory inventory() {
        return new ClusterInventory(new ClusterResourceReader(client), PROPERTIES, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static ClusterHealthService healthService(ClusterInventory inventory) {
        return new ClusterHealthService(inventory, PROPERTIES, new LogSanitizer(), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static ClusterExplorerService explorer(ClusterInventory inventory) {
        return new ClusterExplorerService(inventory, MONITORING, new LogSanitizer());
    }

    static Pod pod(String namespace, String name, String phase, boolean ready) {
        boolean crash = "Running".equals(phase) && !ready;
        return new PodBuilder().withNewMetadata().withName(name).withNamespace(namespace).withCreationTimestamp(NOW.minusSeconds(3600).toString())
                .addToLabels("app", name.replaceAll("-.*", "")).endMetadata()
                .withNewSpec().withNodeName("node-1").endSpec()
                .withNewStatus().withPhase(phase).addNewCondition().withType("Ready").withStatus(ready ? "True" : "False").endCondition()
                .addNewContainerStatus().withName("app").withImage("registry/app:1").withReady(ready).withRestartCount(crash ? 4 : 0)
                .withNewState().withWaiting(crash ? new ContainerStateWaitingBuilder().withReason("CrashLoopBackOff").withMessage("back-off").build() : null)
                .endState().endContainerStatus().endStatus().build();
    }

    /** Owned by a TaskRun and labelled like Tekton does; deliberately failed. */
    static Pod taskRunPod(String namespace, String name) {
        return new PodBuilder(pod(namespace, name, "Failed", false)).editMetadata()
                .addToLabels("tekton.dev/taskRun", name.replace("-pod", "")).addToLabels("app.kubernetes.io/managed-by", "tekton-pipelines")
                .addNewOwnerReference().withApiVersion("tekton.dev/v1").withKind("TaskRun").withName(name.replace("-pod", "")).withUid("u").endOwnerReference()
                .endMetadata().build();
    }

    static Pod affinityAssistant(String namespace) {
        return new PodBuilder(pod(namespace, "affinity-assistant-3f1c-0", "Pending", false)).editMetadata()
                .addToLabels("app.kubernetes.io/component", "affinity-assistant").addToLabels("app.kubernetes.io/part-of", "tekton-pipelines")
                .endMetadata().build();
    }

    static Deployment deployment(String namespace, String name, int desired, int ready) {
        return new DeploymentBuilder().withNewMetadata().withName(name).withNamespace(namespace).endMetadata()
                .withNewSpec().withReplicas(desired).endSpec()
                .withNewStatus().withReadyReplicas(ready).withAvailableReplicas(ready).withUpdatedReplicas(desired)
                .addNewCondition().withType("Available").withStatus(ready >= desired ? "True" : "False").withReason("MinimumReplicasUnavailable").endCondition()
                .endStatus().build();
    }

    static Event event(String namespace, String kind, String object, String reason, Instant lastSeen) {
        return new EventBuilder().withNewMetadata().withName(object + "." + reason).withNamespace(namespace).endMetadata().withType("Warning")
                .withReason(reason).withMessage(reason + " for " + object).withCount(2)
                .withNewInvolvedObject().withKind(kind).withName(object).withNamespace(namespace).endInvolvedObject()
                .withFirstTimestamp(lastSeen.minusSeconds(60).toString()).withLastTimestamp(lastSeen.toString()).build();
    }

    static Node node(String name, boolean ready) {
        return new NodeBuilder().withNewMetadata().withName(name).addToLabels("node-role.kubernetes.io/worker", "").endMetadata()
                .withNewStatus().addNewCondition().withType("Ready").withStatus(ready ? "True" : "False").endCondition()
                .addToCapacity("cpu", new Quantity("4")).addToCapacity("memory", new Quantity("16Gi"))
                .addToAllocatable("cpu", new Quantity("3800m")).withNewNodeInfo().withKubeletVersion("v1.31.0").endNodeInfo().endStatus().build();
    }
}
