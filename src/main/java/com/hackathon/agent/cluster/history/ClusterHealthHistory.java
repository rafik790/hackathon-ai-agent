package com.hackathon.agent.cluster.history;

import com.hackathon.agent.cluster.ClusterHealthService;
import com.hackathon.agent.cluster.ClusterHealthService.Snapshot;
import com.hackathon.agent.cluster.ClusterInspectionProperties;
import com.hackathon.agent.cluster.api.ClusterDtos.ClusterHealth;
import com.hackathon.agent.cluster.api.ClusterDtos.HealthPoint;
import com.hackathon.agent.cluster.api.ClusterDtos.HealthTrend;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Stores and reads the Kubernetes health history. A snapshot is stored only when Pods could be read; sections that
 * could not be read mark it incomplete. Points are thinned to at most {@link #MAX_POINTS} per request.
 */
@Service
public class ClusterHealthHistory {

    private static final Logger log = LoggerFactory.getLogger(ClusterHealthHistory.class);
    static final int MAX_POINTS = 300;

    private final ClusterHealthService health;
    private final ClusterHealthSnapshotRepository snapshots;
    private final ClusterInspectionProperties properties;
    private final Clock clock;

    public ClusterHealthHistory(ClusterHealthService health, ClusterHealthSnapshotRepository snapshots, ClusterInspectionProperties properties,
                                Clock clock) {
        this.health = health;
        this.snapshots = snapshots;
        this.properties = properties;
        this.clock = clock;
    }

    /** @return whether a snapshot was stored */
    public boolean capture() {
        Snapshot snapshot = health.snapshot();
        ClusterHealth h = snapshot.health();
        if (h.pods().error() != null) {
            log.debug("Kubernetes health snapshot skipped: {}", h.pods().error());
            return false;
        }
        ClusterHealthSnapshotEntity entity = new ClusterHealthSnapshotEntity();
        entity.setCapturedAt(h.retrievedAt());
        entity.setPods((int) h.pods().total());
        entity.setUnhealthyPods((int) (h.pods().total() - h.pods().succeeded() - (h.pods().running() - h.pods().runningNotReady())));
        entity.setFailedPods((int) h.pods().failed());
        entity.setPendingPods((int) h.pods().pending());
        entity.setRunningNotReady((int) h.pods().runningNotReady());
        entity.setUnreadyDeployments((int) h.deployments().unready());
        entity.setWarnings((int) h.warnings().count());
        entity.setUnhealthyWorkloads(h.unhealthyWorkloadCount());
        entity.setTektonPodsExcluded((int) h.pods().tektonExcluded());
        entity.setIncomplete(!h.issues().isEmpty());
        entity.setNamespaces(snapshot.namespaces());
        snapshots.save(entity);
        snapshots.deleteOlderThan(clock.instant().minusSeconds(properties.historyRetentionDays() * 86_400L));
        return true;
    }

    /** @param namespace null for the whole cluster */
    public HealthTrend trend(String namespace, Instant from, Instant to, boolean collecting) {
        List<ClusterHealthSnapshotEntity> rows = snapshots.findByCapturedAtGreaterThanEqualAndCapturedAtLessThanOrderByCapturedAtAsc(from, to);
        int step = Math.max(1, (int) Math.ceil(rows.size() / (double) MAX_POINTS));
        List<HealthPoint> points = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            if (i % step == 0 || i == rows.size() - 1) {
                points.add(point(rows.get(i), namespace));
            }
        }
        return new HealthTrend(namespace == null ? "all namespaces" : "namespace " + namespace, from, to,
                properties.historyIntervalMs() / 60_000, collecting, points);
    }

    private static HealthPoint point(ClusterHealthSnapshotEntity s, String namespace) {
        if (namespace == null) {
            return new HealthPoint(s.getCapturedAt(), s.getPods(), s.getUnhealthyPods(), s.getFailedPods(), s.getPendingPods(),
                    s.getRunningNotReady(), s.getUnreadyDeployments(), s.getWarnings(), s.getUnhealthyWorkloads());
        }
        // A namespace absent from a snapshot had no application Pods, unready Deployments or warnings then.
        Map<String, Long> c = Optional.ofNullable(s.getNamespaces()).map(n -> n.get(namespace)).orElse(Map.of());
        return new HealthPoint(s.getCapturedAt(), get(c, "pods"), get(c, "unhealthyPods"), get(c, "failedPods"), get(c, "pendingPods"),
                get(c, "runningNotReady"), get(c, "unreadyDeployments"), get(c, "warnings"), get(c, "unhealthyWorkloads"));
    }

    private static long get(Map<String, ? extends Number> counts, String key) {
        Number value = counts.get(key);
        return value == null ? 0 : value.longValue();
    }
}
