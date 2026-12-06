package com.hackathon.agent.ai.pattern.service;

import com.hackathon.agent.config.ai.AiClient;
import com.hackathon.agent.config.ai.ProviderPause;
import com.hackathon.agent.ai.pattern.FailurePatternProperties;
import com.hackathon.agent.ai.pattern.agent.PatternReportBuilder;
import com.hackathon.agent.ai.pattern.data.FailureGrouping;
import com.hackathon.agent.ai.pattern.data.FailureGrouping.Group;
import com.hackathon.agent.ai.pattern.data.FailureHistoryRepository;
import com.hackathon.agent.ai.pattern.data.FailureHistoryRepository.FailureHistory;
import com.hackathon.agent.ai.pattern.entity.FailurePatternAnalysisEntity;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport.Statistics;
import com.hackathon.agent.ai.pattern.service.FailurePatternStore.Claim;
import com.hackathon.agent.ai.pattern.service.FailurePatternStore.LostClaimException;
import com.hackathon.agent.ai.pattern.service.PatternAgent.Answer;
import com.hackathon.agent.ai.pattern.service.PatternAgent.Failure;
import com.hackathon.agent.ai.pattern.tool.PatternDataset;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * Runs one analysis: read the history of the period from the database, group the failures and compute the statistics
 * (deterministic, without AI), then let the {@link PatternAgent} explore that snapshot with its tools and propose the
 * recurring patterns, and validate its report against the data. Read-only: nothing but the analysis and its steps is
 * written, no Kubernetes request is made and no resolution status is changed.
 * <p>
 * The model is not asked when there is nothing to analyse. When it cannot be asked or its answer cannot be used, the
 * analysis fails but keeps the statistics and the signature groups computed without AI.
 */
@Component
@ConditionalOnBooleanProperty(name = "agent.patterns.enabled")
public class FailurePatternRunner {

    private static final Logger log = LoggerFactory.getLogger(FailurePatternRunner.class);

    private final FailurePatternStore store;
    private final FailureHistoryRepository history;
    private final FailureGrouping grouping;
    private final PatternReportBuilder reports;
    private final PatternAgent agent;
    private final ObjectProvider<AiClient> providers;
    private final ProviderPause pause;
    private final FailurePatternProperties properties;

    public FailurePatternRunner(FailurePatternStore store, FailureHistoryRepository history, FailureGrouping grouping,
                                PatternReportBuilder reports, PatternAgent agent, ObjectProvider<AiClient> providers,
                                ProviderPause pause, FailurePatternProperties properties) {
        this.store = store;
        this.history = history;
        this.grouping = grouping;
        this.reports = reports;
        this.agent = agent;
        this.providers = providers;
        this.pause = pause;
        this.properties = properties;
    }

    public void run(Claim claim) {
        try {
            analyse(claim);
        } catch (LostClaimException e) {
            log.warn("{}", e.getMessage());
        } catch (RuntimeException e) {
            log.error("Pattern analysis {} failed unexpectedly", claim.id(), e);
            failQuietly(claim, "Unexpected error: " + e.getClass().getSimpleName());
        }
    }

    private void analyse(Claim claim) {
        FailurePatternAnalysisEntity analysis = store.get(claim);
        FailureHistory data = history.load(analysis.getPeriodFrom(), analysis.getPeriodTo(), analysis.getNamespace(),
                analysis.getPipelineName(), properties.maxTaskRuns());
        List<Group> groups = grouping.group(data.records());
        Statistics statistics = reports.statistics(analysis.getPeriodFrom(), analysis.getPeriodTo(), analysis.getNamespace(),
                analysis.getPipelineName(), data, groups.size());

        List<String> limitations = new ArrayList<>();
        limitations.add("Based on the PipelineRuns and TaskRuns collected by the monitor; runs deleted before collection are missing.");
        if (statistics.sampled()) {
            limitations.add("Only the %d most recent of %d failed TaskRuns were grouped; percentages refer to them."
                    .formatted(statistics.sampledTaskRuns(), statistics.failedTaskRuns()));
        }
        for (String source : data.missing()) {
            limitations.add("The " + source + " could not be read; the analysis is based on the remaining data.");
        }
        if (statistics.taskRunsWithAiAnalysis() < statistics.sampledTaskRuns()) {
            limitations.add("%d of %d failed TaskRuns have no AI failure analysis; their cause is known only from status messages."
                    .formatted(statistics.sampledTaskRuns() - statistics.taskRunsWithAiAnalysis(), statistics.sampledTaskRuns()));
        }

        if (statistics.failedTaskRuns() == 0) {
            store.complete(claim, reports.withoutAi(statistics, groups, statistics.failedPipelineRuns() == 0
                    ? "No PipelineRun or TaskRun failed in this period."
                    : "No failed TaskRun was collected in this period; failed PipelineRuns without TaskRun details cannot be grouped.",
                    limitations), null, null, null);
            log.info("Pattern analysis {} completed without AI: no failed TaskRuns", claim.id());
            return;
        }
        if (statistics.sampledTaskRuns() < 2) {
            store.complete(claim, reports.withoutAi(statistics, groups,
                    "Only one TaskRun failed in this period; a recurring pattern needs at least two failures.", limitations),
                    null, null, null);
            return;
        }

        AiClient provider = providers.getIfAvailable();
        if (provider == null) {
            fail(claim, "AI analysis is disabled (AI_ENABLED=false); pattern analysis needs its LLM provider", statistics, groups,
                    limitations, null);
            return;
        }
        if (pause.isActive()) {
            fail(claim, "The AI provider is paused after an account or rate-limit error; try again later", statistics, groups,
                    limitations, provider.name());
            return;
        }
        List<Group> visible = groups.subList(0, Math.min(properties.maxGroups(), groups.size()));
        if (visible.size() < groups.size()) {
            limitations.add("%d smaller failure groups were not available to the agent (agent.patterns.max-groups)."
                    .formatted(groups.size() - visible.size()));
        }
        PatternDataset dataset = new PatternDataset(statistics, visible, groups.size() - visible.size(), data.missing());
        Instant deadline = analysis.getStartedAt().plus(Duration.ofSeconds(properties.timeoutSeconds()));
        log.info("Pattern analysis {} started: {} failed TaskRuns in {} groups", claim.id(), statistics.sampledTaskRuns(), groups.size());
        switch (agent.run(claim, provider, dataset, deadline)) {
            case Failure failure -> {
                log.warn("Pattern analysis {} failed: {}", claim.id(), failure.error());
                store.fail(claim, failure.error(), partial(statistics, groups, limitations), failure.usage(), provider.name(), null);
            }
            case Answer answer -> {
                long recurring = visible.stream().filter(g -> g.members().size() >= 2).count();
                long examined = visible.stream().filter(g -> g.members().size() >= 2 && answer.examined().contains(g.id())).count();
                if (examined < recurring) {
                    limitations.add("The agent examined %d of %d recurring failure groups; the others appear only under repeated identical errors."
                            .formatted(examined, recurring));
                }
                FailurePatternReport report = reports.build(answer.answer(), statistics, groups, new HashSet<>(answer.examined()), limitations);
                store.complete(claim, report, null, answer.provider(), answer.model());
                log.info("Pattern analysis {} completed: {} failed TaskRuns, {} groups, {} patterns", claim.id(),
                        statistics.failedTaskRuns(), groups.size(), report.patterns().size());
            }
        }
    }

    private FailurePatternReport partial(Statistics statistics, List<Group> groups, List<String> limitations) {
        List<String> notes = new ArrayList<>(limitations);
        notes.add("The AI did not produce patterns; the failure groups below were computed without AI.");
        return reports.withoutAi(statistics, groups, "The AI analysis did not complete. %d failed TaskRuns form %d groups of identical errors."
                .formatted(statistics.sampledTaskRuns(), groups.size()), notes);
    }

    private void fail(Claim claim, String error, Statistics statistics, List<Group> groups, List<String> limitations, String provider) {
        log.warn("Pattern analysis {} failed: {}", claim.id(), error);
        store.fail(claim, error, partial(statistics, groups, limitations), null, provider, null);
    }

    private void failQuietly(Claim claim, String error) {
        // The thread may have been interrupted, but database access needs an uninterrupted one.
        Thread.interrupted();
        try {
            store.fail(claim, error, null, null, null, null);
        } catch (RuntimeException e) {
            log.warn("Pattern analysis {} could not be marked as failed; its lease will expire", claim.id());
        }
    }
}
