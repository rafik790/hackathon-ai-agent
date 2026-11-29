package com.hackathon.agent.cluster.history;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Map;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** One stored health snapshot of the whole cluster (application workloads; Tekton execution Pods excluded). */
@Entity
@Table(name = "cluster_health_snapshot")
public class ClusterHealthSnapshotEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Instant capturedAt;

    @Column(nullable = false)
    private int pods;

    @Column(nullable = false)
    private int unhealthyPods;

    @Column(nullable = false)
    private int failedPods;

    @Column(nullable = false)
    private int pendingPods;

    @Column(nullable = false)
    private int runningNotReady;

    @Column(nullable = false)
    private int unreadyDeployments;

    @Column(nullable = false)
    private int warnings;

    @Column(nullable = false)
    private int unhealthyWorkloads;

    @Column(nullable = false)
    private int tektonPodsExcluded;

    @Column(nullable = false)
    private boolean incomplete;

    @JdbcTypeCode(SqlTypes.JSON)
    private Map<String, Map<String, Long>> namespaces;

    public Long getId() {
        return id;
    }

    public Instant getCapturedAt() {
        return capturedAt;
    }

    public void setCapturedAt(Instant capturedAt) {
        this.capturedAt = capturedAt;
    }

    public int getPods() {
        return pods;
    }

    public void setPods(int pods) {
        this.pods = pods;
    }

    public int getUnhealthyPods() {
        return unhealthyPods;
    }

    public void setUnhealthyPods(int unhealthyPods) {
        this.unhealthyPods = unhealthyPods;
    }

    public int getFailedPods() {
        return failedPods;
    }

    public void setFailedPods(int failedPods) {
        this.failedPods = failedPods;
    }

    public int getPendingPods() {
        return pendingPods;
    }

    public void setPendingPods(int pendingPods) {
        this.pendingPods = pendingPods;
    }

    public int getRunningNotReady() {
        return runningNotReady;
    }

    public void setRunningNotReady(int runningNotReady) {
        this.runningNotReady = runningNotReady;
    }

    public int getUnreadyDeployments() {
        return unreadyDeployments;
    }

    public void setUnreadyDeployments(int unreadyDeployments) {
        this.unreadyDeployments = unreadyDeployments;
    }

    public int getWarnings() {
        return warnings;
    }

    public void setWarnings(int warnings) {
        this.warnings = warnings;
    }

    public int getUnhealthyWorkloads() {
        return unhealthyWorkloads;
    }

    public void setUnhealthyWorkloads(int unhealthyWorkloads) {
        this.unhealthyWorkloads = unhealthyWorkloads;
    }

    public int getTektonPodsExcluded() {
        return tektonPodsExcluded;
    }

    public void setTektonPodsExcluded(int tektonPodsExcluded) {
        this.tektonPodsExcluded = tektonPodsExcluded;
    }

    public boolean isIncomplete() {
        return incomplete;
    }

    public void setIncomplete(boolean incomplete) {
        this.incomplete = incomplete;
    }

    public Map<String, Map<String, Long>> getNamespaces() {
        return namespaces;
    }

    public void setNamespaces(Map<String, Map<String, Long>> namespaces) {
        this.namespaces = namespaces;
    }
}
