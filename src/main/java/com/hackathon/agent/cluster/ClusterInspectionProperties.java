package com.hackathon.agent.cluster;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Read-only Kubernetes inspection for the Overview and the Kubernetes page ({@code cluster-inspection.*}).
 *
 * @param cacheSeconds         how long one list of a resource type is reused by every request
 * @param pageSize             items per list request ({@code limit}/{@code continue} paging)
 * @param maxItems             items read per resource type and scope; beyond it results are marked incomplete
 * @param warningWindowMinutes warning events counted by the health summary
 * @param historyEnabled       store a health snapshot of the whole cluster at an interval, for the trend
 * @param historyIntervalMs    snapshot interval
 * @param historyRetentionDays snapshots older than this are deleted
 */
@Validated
@ConfigurationProperties(prefix = "cluster-inspection")
public record ClusterInspectionProperties(
        @DefaultValue("30") @Min(5) @Max(600) int cacheSeconds,
        @DefaultValue("500") @Min(10) @Max(1000) int pageSize,
        @DefaultValue("5000") @Min(100) @Max(50000) int maxItems,
        @DefaultValue("60") @Min(5) @Max(1440) int warningWindowMinutes,
        @DefaultValue("true") boolean historyEnabled,
        @DefaultValue("300000") @Min(60000) long historyIntervalMs,
        @DefaultValue("30") @Min(1) @Max(365) int historyRetentionDays) {
}
