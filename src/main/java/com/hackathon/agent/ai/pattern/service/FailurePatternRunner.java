package com.hackathon.agent.ai.pattern.service;

import com.hackathon.agent.config.ai.AiClient;
import com.hackathon.agent.config.ai.AiProviderException;
import com.hackathon.agent.config.ai.AiResponse;
import com.hackathon.agent.config.ai.AiQuotaService;
import com.hackathon.agent.config.ai.ProviderPause;
import com.hackathon.agent.ai.pattern.FailurePatternProperties;
import com.hackathon.agent.ai.pattern.agent.PatternAnswerParser;
import com.hackathon.agent.ai.pattern.agent.PatternAnswerParser.InvalidAnswerException;
import com.hackathon.agent.ai.pattern.agent.PatternAnswerParser.PatternAnswer;
import com.hackathon.agent.ai.pattern.agent.PatternPromptBuilder;
import com.hackathon.agent.ai.pattern.agent.PatternPromptBuilder.Prompt;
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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * Runs one analysis: read the history of the period from the database, group the failures, ask the model once to
 * identify recurring patterns among the groups, and validate its answer. Read-only: nothing but the analysis itself
 * is written, no Kubernetes request is made and no resolution status is changed.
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
    private final PatternPromptBuilder prompts;
    private final PatternAnswerParser parser;
    private final PatternReportBuilder reports;
    private final ObjectProvider<AiClient> providers;
    private final AiQuotaService quota;
    private final ProviderPause pause;
    private final FailurePatternProperties properties;

    public FailurePatternRunner(FailurePatternStore store, FailureHistoryRepository history, FailureGrouping grouping,
                                PatternPromptBuilder prompts, PatternAnswerParser parser, PatternReportBuilder reports,
                                ObjectProvider<AiClient> providers, AiQuotaService quota, ProviderPause pause,
                                FailurePatternProperties properties) {
        this.store = store;
        this.history = history;
        this.grouping = grouping;
        this.prompts = prompts;
        this.parser = parser;
        this.reports = reports;
        this.providers = providers;
        this.quota = quota;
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
        Prompt prompt = prompts.build(statistics, groups, properties.maxGroups(), properties.maxPromptChars());
        if (prompt.includedGroups() < groups.size()) {
            limitations.add("%d smaller failure groups were not given to the AI because of the prompt size."
                    .formatted(groups.size() - prompt.includedGroups()));
        }
        if (!quota.tryReserve(provider, null)) {
            fail(claim, "The daily AI quota is exhausted", statistics, groups, limitations, provider.name());
            return;
        }
        AiResponse response;
        try {
            response = provider.generate(prompt.request());
        } catch (AiProviderException e) {
            pause.startIfNeeded(e);
            FailurePatternReport partial = partial(statistics, groups, limitations);
            store.fail(claim, "The LLM request failed: " + e.category() + ": " + e.getMessage(), partial, e.usage(), provider.name(), null);
            log.warn("Pattern analysis {} failed: LLM {}", claim.id(), e.category());
            return;
        }
        PatternAnswer answer;
        try {
            answer = parser.parse(response.text());
        } catch (InvalidAnswerException e) {
            store.fail(claim, "The AI answer could not be used: " + e.getMessage(), partial(statistics, groups, limitations),
                    response.usage(), response.provider(), response.model());
            return;
        }
        Set<String> offered = new HashSet<>();
        groups.subList(0, prompt.includedGroups()).forEach(g -> offered.add(g.id()));
        FailurePatternReport report = reports.build(answer, statistics, groups, offered, limitations);
        store.complete(claim, report, response.usage(), response.provider(), response.model());
        log.info("Pattern analysis {} completed: {} failed TaskRuns, {} groups, {} patterns", claim.id(),
                statistics.failedTaskRuns(), groups.size(), report.patterns().size());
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
