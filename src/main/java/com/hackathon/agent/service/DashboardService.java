package com.hackathon.agent.service;

import com.hackathon.agent.dto.DashboardSummaryResponse;
import com.hackathon.agent.dto.TrendResponse;
import com.hackathon.agent.enums.TrendGranularity;
import com.hackathon.agent.ai.investigate.model.InvestigationModel.InvestigationStatus;
import com.hackathon.agent.ai.investigate.repository.AgentInvestigationRepository;
import com.hackathon.agent.mapper.ExecutionMapper;
import com.hackathon.agent.resolution.repository.ResolutionCountRepository;
import jakarta.persistence.criteria.Predicate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * Facade used by the dashboard controller: resolves the time window and delegates to the metrics services. The summary
 * also counts the window's failed TaskRuns by resolution status, read-only and with the same filters.
 */
@Service
public class DashboardService {

    private final TimeRangeResolver timeRangeResolver;
    private final ReliabilityMetricsService metricsService;
    private final ExecutionTrendService trendService;
    private final ResolutionCountRepository resolutionCounts;
    private final AgentInvestigationRepository investigations;

    public DashboardService(TimeRangeResolver timeRangeResolver, ReliabilityMetricsService metricsService,
                            ExecutionTrendService trendService, ResolutionCountRepository resolutionCounts,
                            AgentInvestigationRepository investigations) {
        this.resolutionCounts = resolutionCounts;
        this.investigations = investigations;
        this.timeRangeResolver = timeRangeResolver;
        this.metricsService = metricsService;
        this.trendService = trendService;
    }

    public DashboardSummaryResponse summary(String range, Instant from, Instant to, String namespace,
                                            String pipelineName) {
        TimeRange timeRange = timeRangeResolver.resolve(range, from, to, null);
        return ExecutionMapper.toResponse(metricsService.calculate(timeRange, namespace, pipelineName),
                resolutionCounts.failedTaskRunsByResolution(timeRange.from(), timeRange.to(), namespace, pipelineName),
                completedInvestigations(timeRange, namespace));
    }

    /** Agent investigations completed within the window; read-only, also when the feature is disabled now. */
    private long completedInvestigations(TimeRange timeRange, String namespace) {
        return investigations.count((root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("status"), InvestigationStatus.COMPLETED));
            predicates.add(cb.greaterThanOrEqualTo(root.get("completedAt"), timeRange.from()));
            predicates.add(cb.lessThan(root.get("completedAt"), timeRange.to()));
            if (namespace != null && !namespace.isBlank()) {
                predicates.add(cb.equal(root.get("namespace"), namespace));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        });
    }

    public TrendResponse trends(String range, Instant from, Instant to, TrendGranularity granularity,
                                String namespace, String pipelineName) {
        TimeRange timeRange = timeRangeResolver.resolve(range, from, to, granularity);
        return ExecutionMapper.toResponse(timeRange, trendService.trend(timeRange, namespace, pipelineName));
    }
}
