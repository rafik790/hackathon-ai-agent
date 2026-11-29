package com.hackathon.agent.cluster.api;

import com.hackathon.agent.cluster.ClusterExplorerService;
import com.hackathon.agent.cluster.ClusterHealthService;
import com.hackathon.agent.cluster.api.ClusterDtos.ClusterHealth;
import com.hackathon.agent.cluster.api.ClusterDtos.HealthTrend;
import com.hackathon.agent.cluster.api.ClusterDtos.NamespaceList;
import com.hackathon.agent.cluster.api.ClusterDtos.ResourceDetail;
import com.hackathon.agent.cluster.api.ClusterDtos.ResourcePage;
import com.hackathon.agent.cluster.history.ClusterHealthCollector;
import com.hackathon.agent.cluster.history.ClusterHealthHistory;
import com.hackathon.agent.dto.ErrorResponse;
import com.hackathon.agent.service.TimeRange;
import com.hackathon.agent.service.TimeRangeResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Live, read-only Kubernetes state for the Overview and the Kubernetes page. Every response is built from shared,
 * cached list requests; nothing is changed in the cluster. Lists that cannot be read are reported in the response.
 */
@RestController
@RequestMapping("/api/v1/kubernetes")
@Tag(name = "Kubernetes", description = "Read-only cluster health and resource explorer")
public class ClusterController {

    private final ClusterHealthService health;
    private final ClusterExplorerService explorer;
    private final ClusterHealthHistory history;
    private final ObjectProvider<ClusterHealthCollector> collector;
    private final TimeRangeResolver timeRanges;

    public ClusterController(ClusterHealthService health, ClusterExplorerService explorer, ClusterHealthHistory history,
                             ObjectProvider<ClusterHealthCollector> collector, TimeRangeResolver timeRanges) {
        this.health = health;
        this.explorer = explorer;
        this.history = history;
        this.collector = collector;
        this.timeRanges = timeRanges;
    }

    @GetMapping("/health")
    @Operation(summary = "Application workload health", description = "Pods by phase and readiness, Deployment readiness, Nodes, warning "
            + "events, per-namespace workloads and unhealthy workloads of all namespaces or one. Tekton execution Pods are excluded and "
            + "counted separately. Unreadable lists are reported in issues; the response is still 200.")
    @ApiResponse(responseCode = "400", description = "Invalid namespace name", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public ClusterHealth health(@Parameter(description = "A namespace; all namespaces when omitted") @RequestParam(required = false) String namespace) {
        return health.health(ClusterExplorerService.namespace(namespace));
    }

    @GetMapping("/health/trend")
    @Operation(summary = "Stored health history", description = "Snapshots of application workload health stored at an interval; empty "
            + "until the first snapshot. Never estimated.")
    public HealthTrend trend(@RequestParam(required = false) String namespace,
                             @Parameter(description = "24h, 7d or 30d") @RequestParam(required = false) String range) {
        TimeRange window = timeRanges.resolve(range, null, null, null);
        return history.trend(ClusterExplorerService.namespace(namespace), window.from(), window.to(), collector.getIfAvailable() != null);
    }

    @GetMapping("/namespaces")
    @Operation(summary = "Namespaces", description = "All namespaces of the cluster, or the monitored ones when listing namespaces is not permitted.")
    public NamespaceList namespaces() {
        return explorer.namespaces();
    }

    @GetMapping("/resources")
    @Operation(summary = "List resources", description = "One resource type, searched, filtered by status and paged. Nodes and namespaces "
            + "are cluster-scoped and ignore the namespace.")
    @ApiResponse(responseCode = "400", description = "Unsupported type or invalid parameter", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public ResourcePage resources(@RequestParam String type, @RequestParam(required = false) String namespace,
                                  @RequestParam(required = false) String search, @RequestParam(required = false) String status,
                                  @Parameter(description = "Pods: leave out Tekton execution Pods") @RequestParam(defaultValue = "false") boolean hideTekton,
                                  @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return explorer.list(ClusterExplorerService.type(type), ClusterExplorerService.namespace(namespace), search, status, hideTekton, page, size);
    }

    @GetMapping("/resources/detail")
    @Operation(summary = "Resource details", description = "Status, conditions, containers (Pods) and recent events of one resource.")
    @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public ResourceDetail detail(@RequestParam String type, @RequestParam(required = false) String namespace, @RequestParam String name) {
        return explorer.detail(ClusterExplorerService.type(type), ClusterExplorerService.namespace(namespace), name);
    }
}
