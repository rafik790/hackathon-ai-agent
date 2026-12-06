package com.hackathon.agent.ai.pattern.service;

import com.hackathon.agent.config.ai.AiUsage;
import com.hackathon.agent.ai.pattern.FailurePatternProperties;
import com.hackathon.agent.ai.pattern.entity.FailurePatternAnalysisEntity;
import com.hackathon.agent.ai.pattern.entity.FailurePatternStepEntity;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport;
import com.hackathon.agent.ai.pattern.model.PatternModel.PatternAnalysisStatus;
import com.hackathon.agent.ai.pattern.repository.FailurePatternAnalysisRepository;
import com.hackathon.agent.ai.pattern.repository.FailurePatternStepRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Short transactions for running analyses. A worker owns an analysis through its claim token; writes with another
 * token are refused, so two workers never record the same analysis.
 */
@Component
@ConditionalOnBooleanProperty(name = "agent.patterns.enabled")
public class FailurePatternStore {

    static final String ABANDONED = "The worker stopped before the analysis finished";
    static final int MAX_ERROR = 4000;
    static final int MAX_SUMMARY = 2000;

    public record Claim(Long id, String token) {
    }

    /** The claim expired or was taken over; the worker must stop. */
    public static class LostClaimException extends RuntimeException {

        LostClaimException(Long id) {
            super("Pattern analysis " + id + " is no longer owned by this worker");
        }
    }

    private final FailurePatternAnalysisRepository analyses;
    private final FailurePatternStepRepository steps;
    private final FailurePatternProperties properties;
    private final Clock clock;

    public FailurePatternStore(FailurePatternAnalysisRepository analyses, FailurePatternStepRepository steps,
                               FailurePatternProperties properties, Clock clock) {
        this.analyses = analyses;
        this.steps = steps;
        this.properties = properties;
        this.clock = clock;
    }

    /** Fails abandoned analyses, then claims the oldest pending one. */
    @Transactional
    public Optional<Claim> claimNext() {
        Instant now = clock.instant();
        analyses.failAbandoned(now, ABANDONED);
        Optional<FailurePatternAnalysisEntity> next = analyses.findFirstByStatusOrderByIdAsc(PatternAnalysisStatus.PENDING);
        if (next.isEmpty()) {
            return Optional.empty();
        }
        String token = UUID.randomUUID().toString();
        int claimed = analyses.claim(next.get().getId(), token, now.plus(Duration.ofSeconds(properties.leaseSeconds())), now);
        return claimed == 1 ? Optional.of(new Claim(next.get().getId(), token)) : Optional.empty();
    }

    @Transactional(readOnly = true)
    public FailurePatternAnalysisEntity get(Claim claim) {
        return owned(claim);
    }

    /** Stores one step of the agent with the usage of the model call that produced it. */
    @Transactional
    public void recordStep(Claim claim, FailurePatternStepEntity step, int toolCalls, AiUsage usage, String provider, String model) {
        FailurePatternAnalysisEntity analysis = owned(claim);
        step.setAnalysisId(claim.id());
        step.setCreatedAt(clock.instant());
        steps.save(step);
        analysis.setStepCount(step.getStepNumber());
        analysis.setToolCallCount(toolCalls);
        store(analysis, null, usage, provider, model);
        analysis.setUpdatedAt(clock.instant());
    }

    @Transactional
    public void complete(Claim claim, FailurePatternReport report, AiUsage usage, String provider, String model) {
        FailurePatternAnalysisEntity analysis = owned(claim);
        store(analysis, report, usage, provider, model);
        finish(analysis, PatternAnalysisStatus.COMPLETED, null);
    }

    /** @param report what was computed before the failure, or null */
    @Transactional
    public void fail(Claim claim, String error, FailurePatternReport report, AiUsage usage, String provider, String model) {
        FailurePatternAnalysisEntity analysis = owned(claim);
        store(analysis, report, usage, provider, model);
        finish(analysis, PatternAnalysisStatus.FAILED, error);
    }

    private static void store(FailurePatternAnalysisEntity analysis, FailurePatternReport report, AiUsage usage, String provider,
                              String model) {
        if (report != null) {
            analysis.setReport(report);
            analysis.setSummary(shorten(report.summary(), MAX_SUMMARY));
            analysis.setFailedTaskRuns((int) Math.min(Integer.MAX_VALUE, report.statistics().failedTaskRuns()));
            analysis.setPatternCount(report.patterns().size());
        }
        if (usage != null) {
            analysis.setInputTokens(analysis.getInputTokens() + usage.inputTokens());
            analysis.setOutputTokens(analysis.getOutputTokens() + usage.outputTokens());
        }
        if (provider != null) {
            analysis.setProvider(shorten(provider, 32));
        }
        if (model != null) {
            analysis.setModel(shorten(model, 128));
        }
    }

    private void finish(FailurePatternAnalysisEntity analysis, PatternAnalysisStatus status, String error) {
        Instant now = clock.instant();
        analysis.setStatus(status);
        analysis.setActiveKey(null);
        analysis.setErrorMessage(shorten(error, MAX_ERROR));
        analysis.setClaimToken(null);
        analysis.setLeaseUntil(null);
        analysis.setCompletedAt(now);
        analysis.setUpdatedAt(now);
    }

    private FailurePatternAnalysisEntity owned(Claim claim) {
        FailurePatternAnalysisEntity analysis = analyses.findById(claim.id()).orElseThrow(() -> new LostClaimException(claim.id()));
        if (analysis.getStatus() != PatternAnalysisStatus.RUNNING || !claim.token().equals(analysis.getClaimToken())) {
            throw new LostClaimException(claim.id());
        }
        return analysis;
    }

    private static String shorten(String text, int max) {
        return text == null || text.length() <= max ? text : text.substring(0, max);
    }
}
