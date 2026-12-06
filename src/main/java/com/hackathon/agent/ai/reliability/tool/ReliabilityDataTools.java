package com.hackathon.agent.ai.reliability.tool;

import com.hackathon.agent.ai.analysis.api.FailureAnalysisResponse;
import com.hackathon.agent.ai.analysis.model.FailureCategory;
import com.hackathon.agent.ai.analysis.service.FailureAnalysisQueryService;
import com.hackathon.agent.ai.pattern.entity.FailurePatternAnalysisEntity;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport;
import com.hackathon.agent.ai.pattern.model.PatternModel.PatternAnalysisStatus;
import com.hackathon.agent.ai.pattern.repository.FailurePatternAnalysisRepository;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.ReferenceType;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.RunReference;
import com.hackathon.agent.ai.reliability.tool.ReliabilityQueries.FailedTaskRun;
import com.hackathon.agent.ai.reliability.tool.ReliabilityQueries.LatestAnalysis;
import com.hackathon.agent.config.MonitoringProperties;
import com.hackathon.agent.entity.PipelineRunEntity;
import com.hackathon.agent.entity.TaskRunEntity;
import com.hackathon.agent.enums.ExecutionStatus;
import com.hackathon.agent.exception.ResourceNotFoundException;
import com.hackathon.agent.repository.AgentPipelineRunLookup;
import com.hackathon.agent.repository.AgentTaskRunLookup;
import com.hackathon.agent.repository.TaskRunRepository;
import com.hackathon.agent.resolution.model.ResolutionStatus;
import com.hackathon.agent.resolution.service.ResolutionService;
import com.hackathon.agent.tool.AgentToolException;
import com.hackathon.agent.tool.validation.KubernetesName;
import com.hackathon.agent.tool.validation.MonitoredNamespace;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.validation.annotation.Validated;

/**
 * The reliability agent's own read-only tools over the monitor's database: runs, failures, AI analyses, failure
 * patterns and resolution history. They reuse the existing query services and repositories; none writes or accepts
 * query text. The runs a result refers to are collected in the {@code ToolContext} (see {@link #REFERENCES}), so the
 * answer can link to them.
 */
@Validated
public class ReliabilityDataTools {

    /** Key of the list in the {@code ToolContext} that collects the runs the results refer to. */
    public static final String REFERENCES = "reliability.references";

    static final int MAX_LIMIT = 20;
    static final int SCAN_LIMIT = 500;
    static final int MAX_MESSAGE = 300;
    /** Words for a search: letters, digits, spaces and a few separators; no quotes or wildcards. */
    static final String SEARCH_TEXT = "[\\p{L}\\p{N} ._:/-]{2,80}";

    private final ReliabilityQueries queries;
    private final ResolutionService resolutions;
    private final MonitoringProperties monitoring;
    private final AgentTaskRunLookup taskRuns;
    private final AgentPipelineRunLookup pipelineRuns;
    private final TaskRunRepository taskRunRepository;
    private final FailureAnalysisQueryService analyses;
    private final FailurePatternAnalysisRepository patterns;
    private final Clock clock;

    public ReliabilityDataTools(ReliabilityQueries queries, ResolutionService resolutions, MonitoringProperties monitoring,
                                AgentTaskRunLookup taskRuns, AgentPipelineRunLookup pipelineRuns, TaskRunRepository taskRunRepository,
                                FailureAnalysisQueryService analyses, FailurePatternAnalysisRepository patterns, Clock clock) {
        this.queries = queries;
        this.resolutions = resolutions;
        this.monitoring = monitoring;
        this.taskRuns = taskRuns;
        this.pipelineRuns = pipelineRuns;
        this.taskRunRepository = taskRunRepository;
        this.analyses = analyses;
        this.patterns = patterns;
        this.clock = clock;
    }

    @Tool(name = "search_pipeline_runs", description = "PipelineRuns collected by the monitor, newest first, with status, failure reason and derived resolution status. Filter by namespace, pipeline, status and age. Use it to find runs, e.g. the latest successful or the last failed runs of a pipeline.")
    public Map<String, Object> searchPipelineRuns(
            @ToolParam(required = false, description = "Monitored Kubernetes namespace") @MonitoredNamespace String namespace,
            @ToolParam(required = false, description = "Tekton pipeline name (not a PipelineRun name)") @KubernetesName String pipelineName,
            @ToolParam(required = false, description = "Execution status") ExecutionStatus status,
            @ToolParam(required = false, description = "Only runs started within this many days (default 30)") @Min(1) @Max(90) Integer sinceDays,
            @ToolParam(required = false, description = "Number of runs (default 10)") @Min(1) @Max(MAX_LIMIT) Integer limit,
            ToolContext context) {
        List<PipelineRunEntity> runs = queries.pipelineRuns(since(sinceDays), namespace,
                pipelineName, status,
                monitoring.namespaces(), value(limit, 10));
        Map<Long, ResolutionStatus> resolution = new LinkedHashMap<>();
        resolutions.pipelineRunSummaries(runs.stream().map(PipelineRunEntity::getId).toList())
                .forEach(s -> resolution.put(s.runId(), s.status()));
        List<Map<String, Object>> items = runs.stream().map(run -> {
            Map<String, Object> item = runFields(run);
            item.put("resolutionStatus", resolution.get(run.getId()));
            return item;
        }).toList();
        return result(context, Map.of("count", items.size(), "pipelineRuns", items, "note", items.isEmpty() ? "No PipelineRun matches." : ""),
                runs.stream().map(ReliabilityDataTools::ref).toList());
    }

    @Tool(name = "search_failed_task_runs", description = "Failed TaskRuns, newest first, with failure message, resolution status and the category, summary and root cause of their AI failure analysis. Filter by namespace, pipeline, task, AI failure category (e.g. IMAGE_PULL, PERMISSION_DENIED, DEPLOYMENT), resolution status, words in the message or analysis, and age. Scans at most the 500 most recent failures.")
    public Map<String, Object> searchFailedTaskRuns(
            @ToolParam(required = false, description = "Monitored Kubernetes namespace") @MonitoredNamespace String namespace,
            @ToolParam(required = false, description = "Tekton pipeline name") @KubernetesName String pipelineName,
            @ToolParam(required = false, description = "Pipeline task name, e.g. build or deploy") @KubernetesName String taskName,
            @ToolParam(required = false, description = "AI failure analysis category") FailureCategory category,
            @ToolParam(required = false, description = "Resolution status; failures without a record are OPEN") ResolutionStatus resolutionStatus,
            @ToolParam(required = false, description = "Words that must occur in the failure message, AI summary or root cause (case-insensitive)") @Pattern(regexp = SEARCH_TEXT, message = "has an invalid format") String text,
            @ToolParam(required = false, description = "Only failures started within this many days (default 30)") @Min(1) @Max(90) Integer sinceDays,
            @ToolParam(required = false, description = "Number of failures (default 10)") @Min(1) @Max(MAX_LIMIT) Integer limit,
            ToolContext context) {
        List<FailedTaskRun> candidates = queries.failedTaskRuns(since(sinceDays), namespace,
                pipelineName, taskName, monitoring.namespaces(), SCAN_LIMIT);
        Map<Long, LatestAnalysis> analyses = queries.latestAnalyses(candidates.stream().map(c -> c.taskRun().getId()).toList());
                                String words = Optional.ofNullable(text).map(t -> t.toLowerCase(Locale.ROOT)).orElse(null);
        List<FailedTaskRun> matches = candidates.stream().filter(c -> {
            LatestAnalysis analysis = analyses.get(c.taskRun().getId());
            if (category != null && (analysis == null || !category.name().equals(analysis.category()))) {
                return false;
            }
            if (resolutionStatus != null && resolutionStatus != c.resolution()) {
                return false;
            }
            if (words != null) {
                String haystack = String.join(" ", Objects.toString(c.taskRun().getFailureMessage(), ""),
                        analysis == null ? "" : Objects.toString(analysis.summary(), ""),
                        analysis == null ? "" : Objects.toString(analysis.rootCause(), "")).toLowerCase(Locale.ROOT);
                return haystack.contains(words);
            }
            return true;
        }).limit(value(limit, 10)).toList();
        List<Map<String, Object>> items = matches.stream().map(c -> {
            Map<String, Object> item = taskFields(c.taskRun());
            item.put("resolutionStatus", c.resolution());
            LatestAnalysis analysis = analyses.get(c.taskRun().getId());
            item.put("aiCategory", analysis == null ? "NOT_ANALYSED" : analysis.category());
            if (analysis != null) {
                item.put("aiSummary", shorten(analysis.summary(), MAX_MESSAGE));
                item.put("aiRootCause", shorten(analysis.rootCause(), MAX_MESSAGE));
            }
            return item;
        }).toList();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("count", items.size());
        data.put("scannedFailures", candidates.size());
        data.put("failedTaskRuns", items);
        if (items.isEmpty()) {
            data.put("note", "No failed TaskRun matches these filters.");
        }
        return result(context, data, matches.stream().map(c -> ref(c.taskRun())).toList());
    }

    @Tool(name = "get_failure_analysis", description = "The latest completed AI failure analysis of a failed TaskRun: category, severity, confidence, summary, root cause, observed facts and recommended actions.")
    public Map<String, Object> getFailureAnalysis(
            @ToolParam(description = "TaskRun name") @NotNull @KubernetesName String taskRunName,
            @ToolParam(description = "Monitored Kubernetes namespace") @NotNull @MonitoredNamespace String namespace,
            ToolContext context) {
        TaskRunEntity taskRun = taskRun(taskRunName, namespace);
        FailureAnalysisResponse analysis;
        try {
            analysis = analyses.latestOfTaskRun(taskRun.getId());
        } catch (ResourceNotFoundException e) {
            throw new AgentToolException("TaskRun " + taskRun.getTaskRunName() + " has no completed AI failure analysis");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("taskRun", taskRun.getTaskRunName());
        data.put("analysisStatus", analysis.status());
        data.put("category", analysis.failureCategory());
        data.put("severity", analysis.severity());
        data.put("confidence", analysis.confidence());
        data.put("summary", analysis.summary());
        data.put("rootCause", analysis.rootCause());
        data.put("observedFacts", limit(analysis.observedFacts(), 10));
        data.put("recommendedActions", limit(analysis.recommendedActions(), 8));
        return result(context, data, List.of(ref(taskRun)));
    }

    @Tool(name = "get_failure_patterns", description = "Recurring failure patterns from the latest completed Failure Pattern Analysis (started by users on the Failure Patterns page): frequency, first/last occurrence, common root cause, responsible team, unresolved failures and recurrence after resolution.")
    public Map<String, Object> getFailurePatterns(
            @ToolParam(required = false, description = "Monitored Kubernetes namespace") @MonitoredNamespace String namespace,
            ToolContext context) {
                    FailurePatternAnalysisEntity analysis = patterns.findByStatus(PatternAnalysisStatus.COMPLETED,
                        PageRequest.of(0, 10, Sort.by(Sort.Direction.DESC, "createdAt"))).stream()
                .filter(a -> a.getReport() != null && (namespace == null || a.getNamespace() == null || namespace.equals(a.getNamespace())))
                .findFirst()
                .orElseThrow(() -> new AgentToolException("No completed failure pattern analysis exists for this scope; "
                        + "one can be started on the Failure Patterns page"));
        FailurePatternReport report = analysis.getReport();
        List<RunReference> references = new ArrayList<>();
        references.add(new RunReference(ReferenceType.FAILURE_PATTERN_ANALYSIS, analysis.getId(), "Pattern analysis #" + analysis.getId(),
                analysis.getNamespace()));
        List<Map<String, Object>> items = report.patterns().stream().limit(10).map(p -> {
            p.affectedTaskRuns().stream().limit(3).filter(r -> r.id() != null)
                    .forEach(r -> references.add(new RunReference(ReferenceType.TASK_RUN, r.id(), r.name(), r.namespace())));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("title", p.title());
            item.put("category", p.failureCategory());
            item.put("occurrences", p.occurrences());
            item.put("percentage", p.percentage());
            item.put("firstOccurrence", p.firstOccurrence());
            item.put("lastOccurrence", p.lastOccurrence());
            item.put("taskNames", p.taskNames());
            item.put("commonRootCause", p.commonRootCause());
            item.put("responsibleTeam", p.responsibleTeam());
            item.put("confidence", p.confidence());
            item.put("unresolved", p.resolution().unresolved());
            item.put("reopenCount", p.resolution().reopenCount());
            item.put("recurrencesAfterResolution", p.resolution().recurrencesAfterResolution());
            item.put("affectedTaskRuns", p.affectedTaskRuns().stream().limit(5).map(r -> r.name()).toList());
            return item;
        }).toList();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("analysisId", analysis.getId());
        data.put("period", analysis.getPeriod());
        data.put("from", analysis.getPeriodFrom());
        data.put("to", analysis.getPeriodTo());
        data.put("namespace", analysis.getNamespace() == null ? "all monitored namespaces" : analysis.getNamespace());
        data.put("completedAt", analysis.getCompletedAt());
        data.put("summary", report.summary());
        data.put("patterns", items);
        return result(context, data, references);
    }

    @Tool(name = "get_resolution_history", description = "Resolution status (OPEN, INVESTIGATING, FIX_IN_PROGRESS, RESOLVED, REOPENED) of a failed TaskRun or the derived status of a PipelineRun, with the full history of changes: who changed what and when, including reopenings.")
    public Map<String, Object> getResolutionHistory(
            @ToolParam(required = false, description = "TaskRun name (give this or pipelineRunName)") @KubernetesName String taskRunName,
            @ToolParam(required = false, description = "PipelineRun name (give this or taskRunName)") @KubernetesName String pipelineRunName,
            @ToolParam(description = "Monitored Kubernetes namespace") @NotNull @MonitoredNamespace String namespace,
            ToolContext context) {
        boolean byTask = taskRunName != null;
        if (byTask == (pipelineRunName != null)) {
            throw new AgentToolException("Exactly one of taskRunName and pipelineRunName is required");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        if (byTask) {
            TaskRunEntity taskRun = taskRun(taskRunName, namespace);
            data.put("resolution", resolutions.taskRun(taskRun.getId()));
            data.put("history", resolutions.taskRunHistory(taskRun.getId()));
            return result(context, data, List.of(ref(taskRun)));
        }
        PipelineRunEntity run = pipelineRun(pipelineRunName, namespace);
        data.put("resolution", resolutions.pipelineRun(run.getId()));
        data.put("history", resolutions.pipelineRunHistory(run.getId()));
        return result(context, data, List.of(ref(run)));
    }

    @Tool(name = "compare_pipeline_runs", description = "Compares 2 or 3 PipelineRuns of one namespace side by side: status, timing, failed tasks with their failure messages and AI categories, and which tasks failed in all or only some of them.")
    public Map<String, Object> comparePipelineRuns(
            @ToolParam(description = "Names of the PipelineRuns to compare") @NotNull @Size(min = 2, max = 3) List<@KubernetesName String> pipelineRunNames,
            @ToolParam(description = "Monitored Kubernetes namespace") @NotNull @MonitoredNamespace String namespace,
            ToolContext context) {
                    List<Map<String, Object>> runs = new ArrayList<>();
        List<RunReference> references = new ArrayList<>();
        Map<String, Set<String>> failedTasksByRun = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        for (String name : pipelineRunNames) {
            Optional<PipelineRunEntity> found = pipelineRuns.findFirstByNamespaceAndPipelineRunNameOrderByIdDesc(namespace, name);
            if (found.isEmpty()) {
                missing.add(name);
                continue;
            }
            PipelineRunEntity run = found.get();
            references.add(ref(run));
            List<TaskRunEntity> tasks = taskRunRepository.findByPipelineRun(run.getPipelineRunUid(), run.getNamespace(), run.getPipelineRunName());
            List<TaskRunEntity> failed = tasks.stream().filter(t -> t.getStatus() == ExecutionStatus.FAILED).toList();
            Map<Long, LatestAnalysis> analyses = queries.latestAnalyses(failed.stream().map(TaskRunEntity::getId).toList());
            Map<String, Object> item = runFields(run);
            item.put("taskCount", tasks.size());
            item.put("failedTasks", failed.stream().limit(10).map(t -> {
                Map<String, Object> task = new LinkedHashMap<>();
                task.put("task", t.getTaskName());
                task.put("taskRun", t.getTaskRunName());
                task.put("failureReason", t.getFailureReason());
                task.put("failureMessage", shorten(t.getFailureMessage(), MAX_MESSAGE));
                LatestAnalysis analysis = analyses.get(t.getId());
                task.put("aiCategory", analysis == null ? "NOT_ANALYSED" : analysis.category());
                return task;
            }).toList());
            failed.forEach(t -> references.add(ref(t)));
            runs.add(item);
            failedTasksByRun.put(run.getPipelineRunName(),
                    failed.stream().map(t -> Objects.toString(t.getTaskName(), t.getTaskRunName())).collect(Collectors.toCollection(LinkedHashSet::new)));
        }
        if (runs.isEmpty()) {
            throw new AgentToolException("None of the PipelineRuns was found in namespace " + namespace);
        }
        Set<String> all = new LinkedHashSet<>();
        failedTasksByRun.values().forEach(all::addAll);
        Map<String, Object> comparison = new LinkedHashMap<>();
        comparison.put("tasksFailingInAll", all.stream().filter(t -> failedTasksByRun.values().stream().allMatch(s -> s.contains(t))).toList());
        Map<String, List<String>> some = new LinkedHashMap<>();
        all.stream().filter(t -> !failedTasksByRun.values().stream().allMatch(s -> s.contains(t))).forEach(t ->
                some.put(t, failedTasksByRun.entrySet().stream().filter(e -> e.getValue().contains(t)).map(Map.Entry::getKey).toList()));
        comparison.put("tasksFailingInSome", some);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pipelineRuns", runs);
        data.put("comparison", comparison);
        if (!missing.isEmpty()) {
            data.put("notFound", missing);
        }
        return result(context, data, references.stream().distinct().limit(20).toList());
    }

    // ---------------------------------------------------------------- helpers

    /** Adds the runs a result refers to to the collector in the tool context; returns the result. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> result(ToolContext context, Map<String, Object> data, List<RunReference> references) {
        if (context != null && context.getContext().get(REFERENCES) instanceof List<?> collector) {
            ((List<RunReference>) collector).addAll(references);
        }
        return data;
    }

    private Instant since(Integer sinceDays) {
        return clock.instant().minus(Duration.ofDays(value(sinceDays, 30)));
    }

    private static int value(Integer value, int defaultValue) {
        return value == null ? defaultValue : value;
    }

    private TaskRunEntity taskRun(String name, String namespace) {
        return taskRuns.findFirstByNamespaceAndTaskRunNameOrderByIdDesc(namespace, name)
                .orElseThrow(() -> new AgentToolException("TaskRun " + name + " is not stored in namespace " + namespace));
    }

    private PipelineRunEntity pipelineRun(String name, String namespace) {
        return pipelineRuns.findFirstByNamespaceAndPipelineRunNameOrderByIdDesc(namespace, name)
                .orElseThrow(() -> new AgentToolException("PipelineRun " + name + " is not stored in namespace " + namespace));
    }

    static RunReference ref(PipelineRunEntity run) {
        return new RunReference(ReferenceType.PIPELINE_RUN, run.getId(), run.getPipelineRunName(), run.getNamespace());
    }

    static RunReference ref(TaskRunEntity run) {
        return new RunReference(ReferenceType.TASK_RUN, run.getId(), run.getTaskRunName(), run.getNamespace());
    }

    private static Map<String, Object> runFields(PipelineRunEntity run) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("pipelineRunName", run.getPipelineRunName());
        item.put("namespace", run.getNamespace());
        item.put("pipeline", run.getPipelineName());
        item.put("status", run.getStatus());
        item.put("startTime", run.getStartTime());
        item.put("completionTime", run.getCompletionTime());
        item.put("durationMs", run.getDurationMs());
        item.put("failureReason", run.getFailureReason());
        item.put("failureMessage", shorten(run.getFailureMessage(), MAX_MESSAGE));
        return item;
    }

    private static Map<String, Object> taskFields(TaskRunEntity run) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("taskRunName", run.getTaskRunName());
        item.put("namespace", run.getNamespace());
        item.put("task", run.getTaskName());
        item.put("pipeline", run.getPipelineName());
        item.put("pipelineRunName", run.getPipelineRunName());
        item.put("startTime", run.getStartTime());
        item.put("failureReason", run.getFailureReason());
        item.put("failureMessage", shorten(run.getFailureMessage(), MAX_MESSAGE));
        return item;
    }

    private static <T> List<T> limit(List<T> items, int max) {
        return items == null ? List.of() : items.stream().limit(max).toList();
    }

    private static String shorten(String text, int max) {
        return text == null || text.length() <= max ? text : text.substring(0, max - 3) + "...";
    }
}
