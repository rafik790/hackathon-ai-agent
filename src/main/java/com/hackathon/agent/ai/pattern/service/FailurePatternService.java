package com.hackathon.agent.ai.pattern.service;

import com.hackathon.agent.config.ai.AiClient;
import com.hackathon.agent.config.ai.QuotaStatus;
import com.hackathon.agent.config.ai.AiQuotaService;
import com.hackathon.agent.config.MonitoringProperties;
import com.hackathon.agent.dto.PageResponse;
import com.hackathon.agent.exception.ConflictException;
import com.hackathon.agent.exception.InvalidRequestException;
import com.hackathon.agent.exception.QuotaExceededException;
import com.hackathon.agent.exception.ResourceNotFoundException;
import com.hackathon.agent.ai.pattern.FailurePatternProperties;
import com.hackathon.agent.ai.pattern.api.FailurePatternDtos.PatternAnalysisResponse;
import com.hackathon.agent.ai.pattern.api.FailurePatternDtos.PatternStepResponse;
import com.hackathon.agent.ai.pattern.api.FailurePatternDtos.StartPatternAnalysisRequest;
import com.hackathon.agent.ai.pattern.entity.FailurePatternAnalysisEntity;
import com.hackathon.agent.ai.pattern.model.PatternModel.AnalysisPeriod;
import com.hackathon.agent.ai.pattern.model.PatternModel.PatternAnalysisStatus;
import com.hackathon.agent.ai.pattern.repository.FailurePatternAnalysisRepository;
import com.hackathon.agent.ai.pattern.repository.FailurePatternStepRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Starts pattern analyses on request and reads them. Starting only queues an analysis; the worker runs it. One
 * analysis is queued or running at a time: a repeated request for the same period joins it, a different one is
 * refused until it is finished.
 */
@Service
@ConditionalOnBooleanProperty(name = "agent.patterns.enabled")
public class FailurePatternService {

    private static final Pattern PIPELINE_NAME = Pattern.compile("[a-z0-9]([-a-z0-9.]*[a-z0-9])?");
    private static final Set<String> SORTABLE = Set.of("id", "createdAt", "status", "completedAt");

    private final FailurePatternAnalysisRepository analyses;
    private final FailurePatternStepRepository steps;
    private final ObjectProvider<AiClient> providers;
    private final AiQuotaService quota;
    private final MonitoringProperties monitoring;
    private final FailurePatternProperties properties;
    private final Clock clock;

    public FailurePatternService(FailurePatternAnalysisRepository analyses, FailurePatternStepRepository steps,
                                 ObjectProvider<AiClient> providers, AiQuotaService quota, MonitoringProperties monitoring,
                                 FailurePatternProperties properties, Clock clock) {
        this.analyses = analyses;
        this.steps = steps;
        this.providers = providers;
        this.quota = quota;
        this.monitoring = monitoring;
        this.properties = properties;
        this.clock = clock;
    }

    private record Range(AnalysisPeriod period, Instant from, Instant to, String namespace, String pipelineName) {
    }

    public PatternAnalysisResponse start(StartPatternAnalysisRequest request) {
        Range range = range(request);
        AiClient provider = providers.getIfAvailable();
        if (provider == null) {
            throw new ConflictException("Failure pattern analysis needs AI analysis; it is disabled (AI_ENABLED=false)");
        }
        Optional<FailurePatternAnalysisEntity> active = analyses.findFirstByActiveKey(FailurePatternAnalysisEntity.ACTIVE);
        if (active.isPresent()) {
            return joinOrRefuse(active.get(), range);
        }
        QuotaStatus status = quota.status(provider);
        if (status.isExhausted()) {
            throw new QuotaExceededException("The daily AI quota of %d invocations is exhausted; it becomes available again at %s"
                    .formatted(status.limit(), status.availableAt()), status.availableAt());
        }
        Instant now = clock.instant();
        FailurePatternAnalysisEntity analysis = new FailurePatternAnalysisEntity();
        analysis.setPeriod(range.period());
        analysis.setPeriodFrom(range.from());
        analysis.setPeriodTo(range.to());
        analysis.setNamespace(range.namespace());
        analysis.setPipelineName(range.pipelineName());
        analysis.setStatus(PatternAnalysisStatus.PENDING);
        analysis.setActiveKey(FailurePatternAnalysisEntity.ACTIVE);
        analysis.setCreatedAt(now);
        analysis.setUpdatedAt(now);
        try {
            return toResponse(analyses.saveAndFlush(analysis), true);
        } catch (DataIntegrityViolationException e) {
            // Another request started one at the same moment.
            return analyses.findFirstByActiveKey(FailurePatternAnalysisEntity.ACTIVE).map(other -> joinOrRefuse(other, range))
                    .orElseThrow(() -> new ConflictException("Another failure pattern analysis was started at the same time; try again"));
        }
    }

    @Transactional(readOnly = true)
    public PatternAnalysisResponse get(long id) {
        return toResponse(analyses.findById(id).orElseThrow(() -> new ResourceNotFoundException("FailurePatternAnalysis", id)), true);
    }

    /** The agent's steps in order; empty for analyses made before the agent and while none was taken. */
    @Transactional(readOnly = true)
    public List<PatternStepResponse> steps(long id) {
        if (!analyses.existsById(id)) {
            throw new ResourceNotFoundException("FailurePatternAnalysis", id);
        }
        return steps.findByAnalysisIdOrderByStepNumberAsc(id).stream()
                .map(s -> new PatternStepResponse(s.getStepNumber(), s.getAction(), s.getToolName(), s.getArguments(), s.getReasoning(),
                        s.getStatus(), s.getResultSummary(), s.getErrorMessage(), s.getDurationMs(), s.getCreatedAt()))
                .toList();
    }

    /** Newest first by default; without reports. */
    @Transactional(readOnly = true)
    public PageResponse<PatternAnalysisResponse> list(PatternAnalysisStatus status, Pageable pageable) {
        for (Sort.Order order : pageable.getSort()) {
            if (!SORTABLE.contains(order.getProperty())) {
                throw new InvalidRequestException("Cannot sort by '" + order.getProperty() + "'. Sortable: "
                        + String.join(", ", SORTABLE.stream().sorted().toList()));
            }
        }
        return PageResponse.from(status == null ? analyses.findAll(pageable) : analyses.findByStatus(status, pageable),
                analysis -> toResponse(analysis, false));
    }

    private PatternAnalysisResponse joinOrRefuse(FailurePatternAnalysisEntity active, Range range) {
        boolean same = active.getPeriod() == range.period()
                && Objects.equals(active.getNamespace(), range.namespace())
                && Objects.equals(active.getPipelineName(), range.pipelineName())
                && (range.period() != AnalysisPeriod.CUSTOM || active.getPeriodFrom().equals(range.from()));
        if (!same) {
            throw new ConflictException("Failure pattern analysis %d is %s; wait until it is finished before starting another one"
                    .formatted(active.getId(), active.getStatus().name().toLowerCase(Locale.ROOT)));
        }
        return toResponse(active, true);
    }

    private Range range(StartPatternAnalysisRequest request) {
        if (request == null || request.period() == null || request.period().isBlank()) {
            throw new InvalidRequestException("period is required: one of " + periods());
        }
        AnalysisPeriod period;
        try {
            period = AnalysisPeriod.valueOf(request.period().trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException("period must be one of " + periods());
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        Instant from;
        Instant to;
        if (period == AnalysisPeriod.CUSTOM) {
            if (request.from() == null || request.to() == null) {
                throw new InvalidRequestException("from and to are required for a CUSTOM period");
            }
            if (!request.from().isBefore(request.to())) {
                throw new InvalidRequestException("from must be before to");
            }
            if (!request.from().isBefore(now)) {
                throw new InvalidRequestException("from must be in the past");
            }
            from = request.from();
            to = request.to().isAfter(now) ? now : request.to();
            if (Duration.between(from, to).compareTo(Duration.ofDays(properties.maxPeriodDays())) > 0) {
                throw new InvalidRequestException("A custom period may cover at most " + properties.maxPeriodDays() + " days");
            }
        } else {
            if (request.from() != null || request.to() != null) {
                throw new InvalidRequestException("from and to are only allowed for a CUSTOM period");
            }
            to = now;
            from = now.minus(Duration.ofDays(period.days()));
        }
        String namespace = blankToNull(request.namespace());
        if (namespace != null && !monitoring.namespaces().contains(namespace)) {
            throw new InvalidRequestException("namespace " + namespace + " is not monitored; monitored: "
                    + String.join(", ", monitoring.namespaces()));
        }
        String pipelineName = blankToNull(request.pipelineName());
        if (pipelineName != null && (pipelineName.length() > 253 || !PIPELINE_NAME.matcher(pipelineName).matches())) {
            throw new InvalidRequestException("pipelineName must be a Kubernetes object name");
        }
        return new Range(period, from, to, namespace, pipelineName);
    }

    private static String periods() {
        return String.join(", ", Arrays.stream(AnalysisPeriod.values()).map(Enum::name).toList());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    static PatternAnalysisResponse toResponse(FailurePatternAnalysisEntity e, boolean withReport) {
        return new PatternAnalysisResponse(e.getId(), e.getPeriod().name(), e.getPeriodFrom(), e.getPeriodTo(), e.getNamespace(),
                e.getPipelineName(), e.getStatus(), e.getFailedTaskRuns(), e.getPatternCount(), e.getSummary(),
                withReport ? e.getReport() : null, e.getErrorMessage(), e.getProvider(), e.getModel(), e.getInputTokens(),
                e.getOutputTokens(), e.getCreatedAt(), e.getStartedAt(), e.getCompletedAt(), e.getStepCount(), e.getToolCallCount());
    }
}
