package com.hackathon.agent.cluster.history;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Stores a Kubernetes health snapshot at {@code cluster-inspection.history-interval-ms} for the Overview trend. Exists
 * with the other collectors ({@code monitoring.enabled}) and while {@code cluster-inspection.history-enabled} is true;
 * reads the cluster only (list requests through the shared inventory).
 */
@Component
@ConditionalOnBooleanProperty(name = {"monitoring.enabled", "cluster-inspection.history-enabled"}, matchIfMissing = true)
public class ClusterHealthCollector {

    private static final Logger log = LoggerFactory.getLogger(ClusterHealthCollector.class);

    private final ClusterHealthHistory history;

    public ClusterHealthCollector(ClusterHealthHistory history) {
        this.history = history;
    }

    @Scheduled(fixedDelayString = "${cluster-inspection.history-interval-ms:300000}", initialDelayString = "${cluster-inspection.history-interval-ms:300000}")
    public void collect() {
        try {
            history.capture();
        } catch (RuntimeException e) {
            // A failed snapshot must not cancel the schedule.
            log.warn("Kubernetes health snapshot failed: {}", e.getClass().getSimpleName());
        }
    }
}
