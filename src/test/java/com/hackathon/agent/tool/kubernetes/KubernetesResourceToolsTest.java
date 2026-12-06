package com.hackathon.agent.tool.kubernetes;

import static org.assertj.core.api.Assertions.assertThat;

import com.hackathon.agent.config.KubernetesProperties;
import com.hackathon.agent.config.MonitoringProperties;
import com.hackathon.agent.kubernetes.KubernetesResourceReader;
import com.hackathon.agent.tool.ToolCallRecord;
import com.hackathon.agent.tool.ToolCallRecord.Status;
import com.hackathon.agent.tool.ToolHarness;
import io.fabric8.kubernetes.api.model.EventBuilder;
import io.fabric8.kubernetes.api.model.EventListBuilder;
import io.fabric8.kubernetes.api.model.NamespaceListBuilder;
import io.fabric8.kubernetes.api.model.NodeBuilder;
import io.fabric8.kubernetes.api.model.NodeListBuilder;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaimBuilder;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaimListBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodListBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentListBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobListBuilder;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * inspect_kubernetes_resources, called through the tool guard, with the real Fabric8 client against Fabric8's mock API server: the requests it sends
 * (server-side selectors, pagination, list only), how it counts, filters and normalizes, and how it fails.
 */
@EnableKubernetesMockClient
class KubernetesResourceToolsTest {

    static final String NS = "hackathon";
    static final Instant NOW = Instant.parse("2026-11-28T12:00:00Z");
    static final MonitoringProperties MONITORING = new MonitoringProperties(true, 15000, 5000, List.of(NS, "staging"), null, 200,
            new MonitoringProperties.Tekton("tekton.dev", "v1"));

    static final KubernetesProperties KUBERNETES = new KubernetesProperties(null, null, null, 5000, 5000);

    KubernetesMockServer server;
    KubernetesClient client;

    private final JsonMapper json = JsonMapper.builder().build();

    @AfterEach
    void onlyListRequestsWereSent() throws InterruptedException {
        int count = server.getRequestCount();
        for (int i = 0; i < count; i++) {
            var request = server.takeRequest(1, TimeUnit.SECONDS);
            if (request != null) {
                assertThat(request.getMethod()).as("read-only").isEqualTo("GET");
            }
        }
    }

    // ---------------------------------------------------------------- pods

    @Test
    void runningPodsAreSelectedByTheServerAndCountedWithTheirReadiness() {
        server.expect().get().withPath("/api/v1/namespaces/hackathon/pods?fieldSelector=status.phase%3DRunning&limit=250")
                .andReturn(200, new PodListBuilder().withItems(pod("web-1", "Running", true), pod("web-2", "Running", true),
                        pod("worker-1", "Running", false)).build()).always();

        JsonNode result = succeeded(Map.of("resourceType", "pods", "namespace", NS, "filters", Map.of("phase", "Running")));

        assertThat(result.get("totalCount").asInt()).isEqualTo(3);
        assertThat(result.get("countExact").asBoolean()).isTrue();
        assertThat(result.get("scope").asString()).isEqualTo("namespace hackathon");
        assertThat(result.get("serverSideSelectors").get("fieldSelector").asString()).isEqualTo("status.phase=Running");
        // Running is a phase; readiness is separate.
        assertThat(result.get("breakdown").get("phase=Running").asInt()).isEqualTo(3);
        assertThat(result.get("breakdown").get("ready=true").asInt()).isEqualTo(2);
        assertThat(result.get("breakdown").get("ready=false").asInt()).isEqualTo(1);
        JsonNode worker = result.get("items").get(2);
        assertThat(worker.get("phase").asString()).isEqualTo("Running");
        assertThat(worker.get("ready").asBoolean()).isFalse();
        assertThat(worker.get("readyContainers").asString()).isEqualTo("0/1");
        assertThat(worker.get("restartCount").asInt()).isEqualTo(4);
        assertThat(worker.get("waitingContainers").get(0).asString()).isEqualTo("app: CrashLoopBackOff");
        assertThat(worker.get("nodeName").asString()).isEqualTo("node-1");

        // Count only: the exact count without items.
        JsonNode count = succeeded(Map.of("resourceType", "pods", "namespace", NS, "filters", Map.of("phase", "Running"), "limit", 0));
        assertThat(count.get("totalCount").asInt()).isEqualTo(3);
        assertThat(count.get("items")).isEmpty();
        assertThat(count.get("truncated").asBoolean()).isTrue();
    }

    @Test
    void notReadyPodsAreFilteredAfterListingBecauseTheServerCannot() {
        server.expect().get().withPath("/api/v1/namespaces/hackathon/pods?limit=250")
                .andReturn(200, new PodListBuilder().withItems(pod("web-1", "Running", true), pod("worker-1", "Running", false),
                        pod("job-1", "Pending", false)).build()).once();

        JsonNode result = succeeded(Map.of("resourceType", "pods", "namespace", NS, "filters", Map.of("ready", false)));

        assertThat(result.get("totalCount").asInt()).isEqualTo(2);
        assertThat(result.get("items")).extracting(item -> item.get("name").asString()).containsExactly("worker-1", "job-1");
        assertThat(result.get("serverSideSelectors")).isEmpty();
    }

    @Test
    void everyPageIsCountedButOnlyTheLimitIsReturned() {
        server.expect().get().withPath("/api/v1/namespaces/hackathon/pods?limit=2")
                .andReturn(200, new PodListBuilder().withNewMetadata().withContinue("page-2").endMetadata()
                        .withItems(pod("a", "Running", true), pod("b", "Running", true)).build()).once();
        server.expect().get().withPath("/api/v1/namespaces/hackathon/pods?continue=page-2&limit=2")
                .andReturn(200, new PodListBuilder().withItems(pod("c", "Running", true)).build()).once();

        ToolCallRecord call = execute(tool(2, 100), Map.of("resourceType", "pods", "namespace", NS, "limit", 2));
        JsonNode result = json.readTree(call.result());

        assertThat(result.get("totalCount").asInt()).isEqualTo(3);
        assertThat(result.get("returnedCount").asInt()).isEqualTo(2);
        assertThat(result.get("truncated").asBoolean()).isTrue();
        assertThat(result.get("countExact").asBoolean()).isTrue();
    }

    @Test
    void theScanLimitMakesTheCountExplicitlyInexact() {
        server.expect().get().withPath("/api/v1/namespaces/hackathon/pods?limit=2")
                .andReturn(200, new PodListBuilder().withNewMetadata().withContinue("more").endMetadata()
                        .withItems(pod("a", "Running", true), pod("b", "Running", true)).build()).once();

        JsonNode result = json.readTree(execute(tool(2, 2), Map.of("resourceType", "pods", "namespace", NS)).result());

        assertThat(result.get("countExact").asBoolean()).isFalse();
        assertThat(result.get("totalCount").asInt()).isEqualTo(2);
        assertThat(result.get("notes").get(0).asString()).contains("Stopped after scanning 2 resources");
    }

    // ---------------------------------------------------------------- other types

    @Test
    void deploymentsCompareReadyWithDesiredReplicas() {
        server.expect().get().withPath("/apis/apps/v1/namespaces/hackathon/deployments?limit=250")
                .andReturn(200, new DeploymentListBuilder().withItems(deployment("web", 3, 3, true), deployment("api", 3, 1, false)).build())
                .always();

        JsonNode all = succeeded(Map.of("resourceType", "deployments", "namespace", NS));
        JsonNode notReady = succeeded(Map.of("resourceType", "deployments", "namespace", NS, "filters", Map.of("ready", false)));

        assertThat(all.get("totalCount").asInt()).isEqualTo(2);
        assertThat(all.get("breakdown").get("ready=true").asInt()).isEqualTo(1);
        assertThat(notReady.get("totalCount").asInt()).isEqualTo(1);
        JsonNode api = notReady.get("items").get(0);
        assertThat(api.get("name").asString()).isEqualTo("api");
        assertThat(api.get("desiredReplicas").asInt()).isEqualTo(3);
        assertThat(api.get("readyReplicas").asInt()).isEqualTo(1);
        assertThat(api.get("available").asBoolean()).isFalse();
    }

    @Test
    void readyNodesAreClusterScopedAndNeedNoNamespace() {
        server.expect().get().withPath("/api/v1/nodes?limit=250")
                .andReturn(200, new NodeListBuilder().withItems(node("node-1", true), node("node-2", false)).build()).once();

        JsonNode result = succeeded(Map.of("resourceType", "nodes", "filters", Map.of("ready", true)));

        assertThat(result.get("scope").asString()).isEqualTo("cluster");
        assertThat(result.has("namespaces")).isFalse();
        assertThat(result.get("totalCount").asInt()).isEqualTo(1);
        assertThat(result.get("items").get(0).get("roles").get(0).asString()).isEqualTo("worker");
        assertThat(refusal(Map.of("resourceType", "nodes", "namespace", NS))).contains("nodes are cluster-scoped; do not give a namespace");
    }

    @Test
    void namespacesAreClusterScoped() {
        server.expect().get().withPath("/api/v1/namespaces?limit=250")
                .andReturn(200, new NamespaceListBuilder().addNewItem().withNewMetadata().withName(NS).endMetadata()
                        .withNewStatus().withPhase("Active").endStatus().endItem().build()).once();

        JsonNode result = succeeded(Map.of("resourceType", "namespaces", "filters", Map.of("phase", "Active")));

        assertThat(result.get("totalCount").asInt()).isEqualTo(1);
    }

    @Test
    void failedJobsAreRecognizedByTheirFailedCondition() {
        server.expect().get().withPath("/apis/batch/v1/namespaces/hackathon/jobs?limit=250")
                .andReturn(200, new JobListBuilder().withItems(
                        new JobBuilder().withNewMetadata().withName("migrate").withNamespace(NS).endMetadata().withNewStatus().withFailed(6)
                                .addNewCondition().withType("Failed").withStatus("True").withReason("BackoffLimitExceeded")
                                .withMessage("Job has reached the specified backoff limit").endCondition().endStatus().build(),
                        new JobBuilder().withNewMetadata().withName("report").withNamespace(NS).endMetadata().withNewStatus().withSucceeded(1)
                                .addNewCondition().withType("Complete").withStatus("True").endCondition().endStatus().build()).build())
                .once();

        JsonNode result = succeeded(Map.of("resourceType", "jobs", "namespace", NS, "filters", Map.of("status", "failed")));

        assertThat(result.get("totalCount").asInt()).isEqualTo(1);
        assertThat(result.get("items").get(0).get("failureReason").asString()).startsWith("BackoffLimitExceeded");
        assertThat(result.get("items").get(0).get("failed").asInt()).isEqualTo(6);
    }

    @Test
    void warningEventsOfTheLastHourUseServerSideTypeSelection() {
        server.expect().get().withPath("/api/v1/namespaces/hackathon/events?fieldSelector=type%3DWarning&limit=250")
                .andReturn(200, new EventListBuilder().withItems(event("recent", NOW.minusSeconds(1800)), event("old", NOW.minusSeconds(3 * 3600)))
                        .build()).once();

        JsonNode result = succeeded(Map.of("resourceType", "events", "namespace", NS, "filters", Map.of("type", "Warning", "sinceMinutes", 60)));

        assertThat(result.get("totalCount").asInt()).isEqualTo(1);
        assertThat(result.get("items").get(0).get("involvedObject").asString()).isEqualTo("Pod/recent");
        assertThat(result.get("items").get(0).get("reason").asString()).isEqualTo("BackOff");
    }

    @Test
    void pendingVolumeClaims() {
        server.expect().get().withPath("/api/v1/namespaces/hackathon/persistentvolumeclaims?limit=250")
                .andReturn(200, new PersistentVolumeClaimListBuilder().withItems(
                        new PersistentVolumeClaimBuilder().withNewMetadata().withName("data").withNamespace(NS).endMetadata()
                                .withNewStatus().withPhase("Pending").endStatus().build(),
                        new PersistentVolumeClaimBuilder().withNewMetadata().withName("cache").withNamespace(NS).endMetadata()
                                .withNewStatus().withPhase("Bound").endStatus().build()).build()).once();

        JsonNode result = succeeded(Map.of("resourceType", "persistentvolumeclaims", "namespace", NS, "filters", Map.of("phase", "Pending")));

        assertThat(result.get("totalCount").asInt()).isEqualTo(1);
        assertThat(result.get("items").get(0).get("name").asString()).isEqualTo("data");
    }

    // ---------------------------------------------------------------- namespaces and failures

    @Test
    void allMonitoredNamespacesAreListedOneByOneAndForbiddenOnesAreReported() {
        server.expect().get().withPath("/api/v1/namespaces/hackathon/pods?limit=250")
                .andReturn(200, new PodListBuilder().withItems(pod("web-1", "Running", true)).build()).once();
        server.expect().get().withPath("/api/v1/namespaces/staging/pods?limit=250").andReturn(403, "{}").once();

        JsonNode result = succeeded(Map.of("resourceType", "pods", "allMonitoredNamespaces", true));

        assertThat(result.get("scope").asString()).isEqualTo("all monitored namespaces");
        assertThat(result.get("namespaces")).extracting(JsonNode::asString).containsExactly(NS);
        assertThat(result.get("totalCount").asInt()).isEqualTo(1);
        assertThat(result.get("notes").get(0).asString())
                .isEqualTo("list pods in namespace staging is not permitted for the application's service account (HTTP 403)");
    }

    @Test
    void aForbiddenListIsReportedAsAFailure() {
        server.expect().get().withPath("/api/v1/namespaces/hackathon/pods?limit=250").andReturn(403, "{\"message\": \"secret detail\"}").once();

        ToolCallRecord call = execute(tool(250, 5000), Map.of("resourceType", "pods", "namespace", NS));

        assertThat(call.status()).isEqualTo(Status.FAILED);
        assertThat(call.modelText()).isEqualTo("Tool failed: list pods in namespace hackathon is not permitted for the application's "
                + "service account (HTTP 403)").doesNotContain("secret detail");
    }

    @Test
    void anUnreachableApiIsReportedAsAFailure() {
        KubernetesClient unreachable = new KubernetesClientBuilder().withConfig(new ConfigBuilder().withMasterUrl("http://127.0.0.1:1")
                .withConnectionTimeout(500).withRequestTimeout(1000).withRequestRetryBackoffLimit(0).build()).build();
        try (unreachable) {
            KubernetesResourceTools tool = new KubernetesResourceTools(new KubernetesResourceReader(unreachable, KUBERNETES), MONITORING,
                    Clock.fixed(NOW, ZoneOffset.UTC));

            ToolCallRecord call = execute(tool, Map.of("resourceType", "nodes"));

            assertThat(call.status()).isEqualTo(Status.FAILED);
            assertThat(call.modelText()).contains("list nodes").contains("could not be reached");
        }
    }

    @Test
    void invalidRequestsAreRefusedBeforeAnyRequestIsSent() {
        assertThat(refusal(Map.of("resourceType", "secrets", "namespace", NS))).contains("resourceType must be one of");
        assertThat(refusal(Map.of("resourceType", "configmaps", "namespace", NS))).contains("resourceType must be one of");
        assertThat(refusal(Map.of("resourceType", "pods", "namespace", "kube-system"))).contains("namespace kube-system is not monitored");
        assertThat(refusal(Map.of("resourceType", "pods"))).contains("namespace is required for pods (or set allMonitoredNamespaces to true)");
        assertThat(refusal(Map.of("resourceType", "pods", "namespace", NS, "allMonitoredNamespaces", true))).contains("not both");
        assertThat(refusal(Map.of("resourceType", "deployments", "namespace", NS, "filters", Map.of("phase", "Running"))))
                .contains("filter 'phase' does not apply to deployments");
        assertThat(refusal(Map.of("resourceType", "persistentvolumeclaims", "namespace", NS, "filters", Map.of("phase", "Running"))))
                .contains("phase of persistentvolumeclaims must be one of Pending, Bound, Lost");
        assertThat(refusal(Map.of("resourceType", "pods", "namespace", NS, "filters", Map.of("phase", "Crashing")))).contains("phase must be one of");
        assertThat(refusal(Map.of("resourceType", "pods", "namespace", NS, "filters", Map.of("fieldSelector", "spec.nodeName=x"))))
                .contains("unknown argument 'filters.fieldSelector'");
        assertThat(refusal(Map.of("resourceType", "pods", "namespace", NS, "filters", Map.of("labelSelector", "app in (a,b)"))))
                .contains("labelSelector has an invalid format");
        assertThat(refusal(Map.of("resourceType", "pods", "namespace", NS, "filters", Map.of("labelSelector", "app=x&watch=true"))))
                .contains("labelSelector has an invalid format");
        assertThat(refusal(Map.of("resourceType", "pods", "namespace", NS, "filters", Map.of("ready", "yes")))).contains("ready must be true or false");
        assertThat(refusal(Map.of("resourceType", "pods", "namespace", NS, "path", "/api/v1/secrets"))).contains("unknown argument 'path'");
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void validLabelSelectorsAreSentToTheServer() {
        server.expect().get().withPath("/api/v1/namespaces/hackathon/pods?labelSelector=app%3Ddemo%2Ctier%21%3Ddb%2C%21canary&limit=250")
                .andReturn(200, new PodListBuilder().withItems(pod("web-1", "Running", true)).build()).once();

        JsonNode result = succeeded(Map.of("resourceType", "pods", "namespace", NS, "filters", Map.of("labelSelector", "app=demo,tier!=db,!canary")));

        assertThat(result.get("totalCount").asInt()).isEqualTo(1);
    }

    @Test
    void theSchemaOffersOnlyTheAllowlistAndStrictFilters() {
        Map<String, Object> schema;
        try (ToolHarness harness = new ToolHarness(MONITORING, tool(250, 5000))) {
            schema = definition(harness);
        }

        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> properties = (Map<String, Map<String, Object>>) schema.get("properties");
        assertThat(properties.get("resourceType").get("enum")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST)
                .contains("pods", "nodes", "persistentvolumeclaims").doesNotContain("secrets", "configmaps");
        assertThat(properties.get("filters")).containsEntry("type", "object").containsEntry("additionalProperties", false);
        assertThat(properties.get("namespace").get("enum")).isEqualTo(List.of(NS, "staging"));
        // Filters show a length limit instead of a pattern; the pattern is still enforced by validation.
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> filters = (Map<String, Map<String, Object>>) properties.get("filters").get("properties");
        assertThat(filters.get("labelSelector")).doesNotContainKey("pattern").containsEntry("maxLength", 200);
        assertThat(filters.get("name")).doesNotContainKey("pattern").containsEntry("maxLength", 253);
        assertThat(filters.get("phase")).containsKey("enum");
    }

    @Test
    void theSchemaEnumMatchesTheSupportedResourceTypes() {
        assertThat(java.util.Arrays.stream(KubernetesResourceTools.ResourceType.values()).map(Enum::name))
                .containsExactlyElementsOf(com.hackathon.agent.kubernetes.KubernetesResourceType.plurals());
    }

    // ---------------------------------------------------------------- helpers

    private KubernetesResourceTools tool(int pageSize, int maxScan) {
        return new KubernetesResourceTools(new KubernetesResourceReader(client, KUBERNETES), MONITORING, Clock.fixed(NOW, ZoneOffset.UTC), pageSize, maxScan);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> definition(ToolHarness harness) {
        return json.readValue(harness.guard().approved(List.of(KubernetesResourceTools.NAME)).getFirst()
                .getToolDefinition().inputSchema(), Map.class);
    }

    /** One call through the guard, with results bounded as for the reliability agent's model. */
    private ToolCallRecord execute(KubernetesResourceTools tool, Map<String, Object> arguments) {
        try (ToolHarness harness = new ToolHarness(MONITORING, tool)) {
            return harness.call(KubernetesResourceTools.NAME, arguments, 20000);
        }
    }

    private JsonNode succeeded(Map<String, Object> arguments) {
        ToolCallRecord call = execute(tool(250, 5000), arguments);
        assertThat(call.status()).as(String.valueOf(call.error())).isEqualTo(Status.SUCCEEDED);
        return json.readTree(call.result());
    }

    private String refusal(Map<String, Object> arguments) {
        ToolCallRecord call = execute(tool(250, 5000), arguments);
        assertThat(call.status()).isEqualTo(Status.REJECTED);
        return call.error();
    }

    static Pod pod(String name, String phase, boolean ready) {
        return new PodBuilder().withNewMetadata().withName(name).withNamespace(NS).endMetadata()
                .withNewSpec().withNodeName("node-1").endSpec()
                .withNewStatus().withPhase(phase)
                .addNewCondition().withType("Ready").withStatus(ready ? "True" : "False").endCondition()
                .addNewContainerStatus().withName("app").withReady(ready).withRestartCount(ready ? 0 : 4)
                .withNewState().withNewWaitingLike(ready ? null : new io.fabric8.kubernetes.api.model.ContainerStateWaitingBuilder()
                        .withReason("CrashLoopBackOff").build()).endWaiting().endState()
                .endContainerStatus().endStatus().build();
    }

    private static io.fabric8.kubernetes.api.model.apps.Deployment deployment(String name, int desired, int ready, boolean available) {
        return new DeploymentBuilder().withNewMetadata().withName(name).withNamespace(NS).endMetadata()
                .withNewSpec().withReplicas(desired).endSpec()
                .withNewStatus().withReadyReplicas(ready).withAvailableReplicas(ready).withUpdatedReplicas(desired)
                .addNewCondition().withType("Available").withStatus(available ? "True" : "False").endCondition().endStatus().build();
    }

    private static io.fabric8.kubernetes.api.model.Node node(String name, boolean ready) {
        return new NodeBuilder().withNewMetadata().withName(name).addToLabels("node-role.kubernetes.io/worker", "").endMetadata()
                .withNewStatus().addNewCondition().withType("Ready").withStatus(ready ? "True" : "False").endCondition()
                .withNewNodeInfo().withKubeletVersion("v1.31.0").endNodeInfo().endStatus().build();
    }

    private static io.fabric8.kubernetes.api.model.Event event(String pod, Instant lastSeen) {
        return new EventBuilder().withNewMetadata().withName(pod + ".1").withNamespace(NS).endMetadata().withType("Warning").withReason("BackOff")
                .withMessage("Back-off restarting failed container").withNewInvolvedObject().withKind("Pod").withName(pod).endInvolvedObject()
                .withCount(5).withLastTimestamp(lastSeen.toString()).build();
    }
}
