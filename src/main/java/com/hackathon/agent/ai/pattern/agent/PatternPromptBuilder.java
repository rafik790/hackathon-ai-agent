package com.hackathon.agent.ai.pattern.agent;

import com.hackathon.agent.config.ai.AiRequest;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.ai.pattern.data.FailureGrouping;
import com.hackathon.agent.ai.pattern.data.FailureGrouping.Group;
import com.hackathon.agent.ai.pattern.data.FailureRecord;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport.PatternResolution;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport.Statistics;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.json.JsonMapper;

/**
 * Builds the single question to the model: the statistics of the period and the failure groups the backend formed,
 * with sanitized and bounded examples. The prompt contains no logs, only status messages and earlier AI analyses.
 */
public class PatternPromptBuilder {

    static final int MAX_EXAMPLES = 3;
    static final int MAX_ROOT_CAUSES = 3;
    static final int MAX_MESSAGE = 300;
    static final int MAX_ROOT_CAUSE = 400;

    static final String SYSTEM_PROMPT = """
            You are a CI/CD reliability engineer. You analyse the failure history of Tekton pipelines over a period and \
            identify RECURRING failure patterns, their common root causes, who should fix them, and how to prevent them.

            Input: statistics of the period and failure groups. The backend formed each group from failures of one task \
            with the same AI analysis category and the same normalized error message and, where AI root causes exist, \
            matching root causes (groupedBecause says why). Each group has an id (G1, G2, ...), \
            counts, dates, resolution statuses, earlier AI root causes and a few sanitized examples. All counts are exact.

            Rules:
            - A pattern is a problem that occurred at least twice. Build each pattern from one or more groups by listing \
            their ids in groupIds. Combine groups only when they clearly share one root cause (for example the same \
            missing permission in different tasks, or the same registry error in different pipelines). Never combine \
            groups only because they fail in the same task or step or have the same broad category: an assertion \
            failure in one test class and a connection error in another are different patterns.
            - Use only the ids given. Each group may belong to at most one pattern. Leave out groups that are unrelated \
            one-off failures; do not force them into patterns.
            - Do not invent patterns, causes, resources, permissions, configuration values or evidence. Base every \
            statement on the input. When the input does not show the cause, say so and lower the confidence.
            - Typical patterns: repeated unit test failures, service account or RBAC errors, image build failures, image \
            pull or registry authentication failures, deployment and rollout failures, timeouts or resource exhaustion, \
            the same error in different PipelineRuns, failures that recur after being marked resolved, failures that \
            stay unresolved.
            - failureCategory is one of the listed categories.
            - responsibleTeam: DEVELOPER for application code, tests and build scripts of the application; \
            DEVOPS_PLATFORM for cluster, RBAC, service accounts, registries, secrets, quotas and infrastructure; \
            CICD_ENGINEER for Tekton pipeline and task definitions, parameters, workspaces and pipeline configuration; \
            UNKNOWN when the input does not show it. Explain the choice in teamReason.
            - preventiveActions: specific, technically concrete steps that stop the pattern from recurring (a test to \
            fix, a permission to grant with its scope, a timeout to change in a named task, a check to add). Never \
            propose deleting resources, force operations, disabling TLS verification, cluster-admin or wildcard \
            permissions. Never include secrets.
            - confidence: HIGH only when several failures and their AI root causes agree; MEDIUM when the error \
            messages agree but the cause is partly inferred; LOW when the evidence is thin.
            - evidence: short facts from the input that support the pattern (error messages, root causes, counts).
            - evidenceGaps: what is missing for a more certain analysis.
            - summary: two to four sentences for developers and DevOps engineers about the most important patterns.

            Answer with one JSON object only, matching the schema, without markdown.""";

    private final JsonMapper mapper = JsonMapper.builder().build();
    private final LogSanitizer sanitizer;

    public PatternPromptBuilder(LogSanitizer sanitizer) {
        this.sanitizer = sanitizer;
    }

    /** The prompt and how many groups did not fit. */
    public record Prompt(AiRequest request, int includedGroups) {
    }

    public Prompt build(Statistics statistics, List<Group> groups, int maxGroups, int maxPromptChars) {
        List<Group> included = new ArrayList<>(groups.subList(0, Math.min(maxGroups, groups.size())));
        int examples = MAX_EXAMPLES;
        int rootCauses = MAX_ROOT_CAUSES;
        while (true) {
            String user = userPrompt(statistics, groups, included, examples, rootCauses);
            if (user.length() + SYSTEM_PROMPT.length() <= maxPromptChars || included.size() <= 1) {
                return new Prompt(new AiRequest(SYSTEM_PROMPT, user, PatternAnswerParser.schema()), included.size());
            }
            if (examples > 1) {
                examples--;
            } else if (rootCauses > 1) {
                rootCauses--;
            } else {
                included.removeLast();
            }
        }
    }

    private String userPrompt(Statistics statistics, List<Group> all, List<Group> included, int examples, int rootCauses) {
        Map<String, Object> input = new LinkedHashMap<>();
        Map<String, Object> period = new LinkedHashMap<>();
        period.put("from", text(statistics.from()));
        period.put("to", text(statistics.to()));
        period.put("namespace", statistics.namespace() == null ? "all monitored namespaces" : statistics.namespace());
        period.put("pipeline", statistics.pipelineName() == null ? "all pipelines" : statistics.pipelineName());
        input.put("period", period);

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("pipelineRuns", statistics.totalPipelineRuns());
        stats.put("failedPipelineRuns", statistics.failedPipelineRuns());
        stats.put("taskRuns", statistics.totalTaskRuns());
        stats.put("failedTaskRuns", statistics.failedTaskRuns());
        stats.put("failedTaskRunsInGroups", statistics.sampledTaskRuns());
        stats.put("failedTaskRunsWithAiAnalysis", statistics.taskRunsWithAiAnalysis());
        stats.put("failuresByCategory", statistics.failuresByCategory());
        stats.put("failuresByResolution", statistics.failuresByResolution());
        stats.put("reopenedTaskRuns", statistics.reopenedTaskRuns());
        input.put("statistics", stats);

        List<Map<String, Object>> groups = new ArrayList<>();
        for (Group group : included) {
            groups.add(group(group, examples, rootCauses));
        }
        input.put("groups", groups);
        int omitted = all.size() - included.size();
        if (omitted > 0) {
            input.put("omittedGroups", omitted);
            input.put("omittedFailures", all.subList(included.size(), all.size()).stream().mapToInt(g -> g.members().size()).sum());
        }
        input.put("failureCategories", List.of(com.hackathon.agent.ai.analysis.model.FailureCategory.values()));
        return "Failure history to analyse:\n" + mapper.writeValueAsString(input);
    }

    private Map<String, Object> group(Group group, int examples, int rootCauses) {
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("id", group.id());
        g.put("task", group.taskName());
        g.put("category", group.category());
        g.put("signature", group.signature());
        g.put("groupedBecause", group.basis());
        g.put("occurrences", group.members().size());
        g.put("pipelineRuns", group.pipelineRuns());
        g.put("pipelines", group.members().stream().map(FailureRecord::pipelineName).filter(Objects::nonNull).distinct().limit(5).toList());
        g.put("namespaces", group.members().stream().map(FailureRecord::namespace).filter(Objects::nonNull).distinct().limit(5).toList());
        g.put("firstOccurrence", text(group.first()));
        g.put("lastOccurrence", text(group.last()));
        PatternResolution resolution = FailureGrouping.resolution(group.members());
        g.put("resolution", resolution.byStatus());
        g.put("reopenCount", resolution.reopenCount());
        g.put("recurrencesAfterResolution", resolution.recurrencesAfterResolution());
        g.put("aiRootCauses", group.members().stream().map(FailureRecord::analysisRootCause)
                .map(cause -> sanitizer.sanitizeMessage(cause, MAX_ROOT_CAUSE)).filter(Objects::nonNull).distinct().limit(rootCauses).toList());
        List<Map<String, Object>> list = new ArrayList<>();
        for (FailureRecord member : group.members().subList(0, Math.min(examples, group.members().size()))) {
            Map<String, Object> example = new LinkedHashMap<>();
            example.put("taskRun", member.taskRunName());
            example.put("pipelineRun", member.pipelineRunName());
            example.put("started", text(member.startTime()));
            example.put("reason", member.failureReason());
            example.put("message", sanitizer.sanitizeMessage(firstNonBlank(member.containerMessage(), member.failureMessage(),
                    member.podMessage()), MAX_MESSAGE));
            if (member.stepName() != null) {
                example.put("step", member.stepName());
            }
            if (member.exitCode() != null) {
                example.put("exitCode", member.exitCode());
            }
            list.add(example);
        }
        g.put("examples", list);
        return g;
    }

    private static String text(Instant instant) {
        return instant == null ? null : instant.toString();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }
}
