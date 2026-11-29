package com.hackathon.agent.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.hackathon.agent.cluster.ClusterHealthService.Snapshot;
import com.hackathon.agent.cluster.api.ClusterDtos.ClusterHealth;
import com.hackathon.agent.cluster.api.ClusterDtos.DeploymentSummary;
import com.hackathon.agent.cluster.api.ClusterDtos.HealthTrend;
import com.hackathon.agent.cluster.api.ClusterDtos.Issue;
import com.hackathon.agent.cluster.api.ClusterDtos.NodeSummary;
import com.hackathon.agent.cluster.api.ClusterDtos.PodSummary;
import com.hackathon.agent.cluster.api.ClusterDtos.WarningSummary;
import com.hackathon.agent.cluster.history.ClusterHealthHistory;
import com.hackathon.agent.cluster.history.ClusterHealthSnapshotRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** Health history stored through the Flyway schema (H2), read back per cluster and namespace, and the REST API. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ClusterHealthHistoryTest {

    @MockitoBean
    ClusterHealthService health;

    @Autowired
    ClusterHealthHistory history;

    @Autowired
    ClusterHealthSnapshotRepository snapshots;

    @Autowired
    Clock clock;

    @Autowired
    MockMvc mvc;

    @BeforeEach
    void clean() {
        snapshots.deleteAll();
    }

    @Test
    void snapshotsAreStoredAndReadPerClusterAndNamespace() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        when(health.snapshot()).thenReturn(snapshot(now.minusSeconds(600), null, List.of()), snapshot(now.minusSeconds(300), null,
                List.of(new Issue("Events", "list events is not permitted", true))));

        assertThat(history.capture()).isTrue();
        assertThat(history.capture()).isTrue();

        HealthTrend cluster = history.trend(null, now.minusSeconds(3600), now, true);
        assertThat(cluster.scope()).isEqualTo("all namespaces");
        assertThat(cluster.points()).hasSize(2);
        // 10 Pods: 6 Running of which 1 not ready, 1 Succeeded -> 4 unhealthy (1 not ready, 2 pending, 1 failed).
        assertThat(cluster.points().getFirst().pods()).isEqualTo(10);
        assertThat(cluster.points().getFirst().unhealthyPods()).isEqualTo(4);
        assertThat(cluster.points().getFirst().warnings()).isEqualTo(3);
        assertThat(snapshots.findAll()).extracting(s -> s.isIncomplete()).containsExactlyInAnyOrder(false, true);

        HealthTrend shop = history.trend("shop", now.minusSeconds(3600), now, true);
        assertThat(shop.points().getFirst().pods()).isEqualTo(7);
        assertThat(shop.points().getFirst().unhealthyPods()).isEqualTo(2);
        // A namespace missing from a snapshot had nothing then.
        assertThat(history.trend("other", now.minusSeconds(3600), now, true).points().getFirst().pods()).isZero();
    }

    @Test
    void aSnapshotIsNotStoredWhenPodsCannotBeRead() {
        when(health.snapshot()).thenReturn(snapshot(clock.instant(), "list pods in all namespaces is not permitted", List.of()));

        assertThat(history.capture()).isFalse();
        assertThat(snapshots.count()).isZero();
    }

    @Test
    void theApiServesTheTrendAndRefusesUnsupportedTypes() throws Exception {
        // monitoring.enabled is false in tests, so nothing collects and the response says so.
        mvc.perform(get("/api/v1/kubernetes/health/trend").param("range", "24h"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.collecting").value(false))
                .andExpect(jsonPath("$.points").isEmpty());
        mvc.perform(get("/api/v1/kubernetes/resources").param("type", "secrets")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/kubernetes/health").param("namespace", "Not_Valid")).andExpect(status().isBadRequest());
    }

    private static Snapshot snapshot(Instant at, String podError, List<Issue> issues) {
        ClusterHealth h = new ClusterHealth("all namespaces", null, at,
                new PodSummary(10, 6, 2, 1, 1, 0, 5, 1, 3, podError),
                new DeploymentSummary(4, 3, 1, 8, 6, 2, null),
                new NodeSummary(2, 2, 0, null),
                new WarningSummary(60, 3, 1, List.of(), List.of(), null),
                List.of(), List.of(), List.of(), 3, issues);
        return new Snapshot(h, Map.of("shop", Map.of("pods", 7L, "unhealthyPods", 2L), "batch", Map.of("pods", 3L, "unhealthyPods", 2L)));
    }
}
