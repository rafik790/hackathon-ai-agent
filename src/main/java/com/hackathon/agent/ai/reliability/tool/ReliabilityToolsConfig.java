package com.hackathon.agent.ai.reliability.tool;

import com.hackathon.agent.ai.analysis.model.FailureCategory;
import com.hackathon.agent.config.KubernetesProperties;
import com.hackathon.agent.config.MonitoringProperties;
import com.hackathon.agent.ai.analysis.api.FailureAnalysisResponse;
import com.hackathon.agent.entity.PipelineRunEntity;
import com.hackathon.agent.entity.TaskRunEntity;
import com.hackathon.agent.enums.ExecutionStatus;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.exception.ResourceNotFoundException;
import com.hackathon.agent.repository.AgentPipelineRunLookup;
import com.hackathon.agent.repository.AgentTaskRunLookup;
import com.hackathon.agent.kubernetes.tool.AgentTool;
import com.hackathon.agent.ai.pattern.entity.FailurePatternAnalysisEntity;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport;
import com.hackathon.agent.ai.pattern.model.PatternModel.PatternAnalysisStatus;
import com.hackathon.agent.ai.pattern.repository.FailurePatternAnalysisRepository;
import com.hackathon.agent.ai.reliability.ReliabilityAgentProperties;
import com.hackathon.agent.ai.reliability.agent.ReliabilityAnswerParser;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.ReferenceType;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.RunReference;
import com.hackathon.agent.ai.reliability.tool.ReliabilityQueries.FailedTaskRun;
import com.hackathon.agent.ai.reliability.tool.ReliabilityQueries.LatestAnalysis;
import com.hackathon.agent.ai.reliability.tool.ReliabilityTool.Arguments;
import com.hackathon.agent.ai.reliability.tool.ReliabilityTool.Parameter;
import com.hackathon.agent.ai.reliability.tool.ReliabilityTool.Result;
import com.hackathon.agent.repository.TaskRunRepository;
import com.hackathon.agent.resolution.model.ResolutionStatus;
import com.hackathon.agent.resolution.service.ResolutionService;
import com.hackathon.agent.ai.analysis.service.FailureAnalysisQueryService;
import io.fabric8.kubernetes.client.KubernetesClient;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

/**
 * The read-only tools of the interactive reliability agent. Kubernetes and Tekton tools reuse the investigation's
 * tools; database tools reuse the existing query services and repositories. None writes, runs commands or accepts
 * query text.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty(name = "agent.reliability.enabled")
public class ReliabilityToolsConfig {

    private static final Logger log = LoggerFactory.getLogger(ReliabilityToolsConfig.class);

    static final int MAX_LIMIT = 20;
    static final int SCAN_LIMIT = 500;
    static final int MAX_MESSAGE = 300;
    static final List<String> STATUSES = Arrays.stream(ExecutionStatus.values()).map(Enum::name).toList();
    static final List<String> CATEGORIES = Arrays.stream(FailureCategory.values()).map(Enum::name).toList();
    static final List<String> RESOLUTIONS = Arrays.stream(ResolutionStatus.values()).map(Enum::name).toList();

    /** A tool defined by a function. */
    record FunctionTool(String name, String description, String activity, List<Parameter> parameters,
                        Function<Arguments, Result> body) implements ReliabilityTool {

        @Override
        public Result execute(Arguments arguments) {
            return body.apply(arguments);
        }
    }

    @Bean
    ReliabilityAnswerParser reliabilityAnswerParser(LogSanitizer sanitizer) {
        return new ReliabilityAnswerParser(sanitizer);
    }

    @Bean
    ReliabilityQueries reliabilityQueries(EntityManager entityManager) {
        return new ReliabilityQueries(entityManager);
    }

    /** The adapted investigation tools; a holder, because a bean of type List would not be collected with the others. */
    record KubernetesTools(List<ReliabilityTool> tools) {
    }

    @Bean
    ReliabilityToolRegistry reliabilityToolRegistry(Collection<ReliabilityTool> tools, KubernetesTools kubernetes,
                                                    MonitoringProperties monitoring, LogSanitizer sanitizer,
                                                    ReliabilityAgentProperties properties) {
        List<ReliabilityTool> all = new ArrayList<>(tools);
        all.addAll(kubernetes.tools());
        return new ReliabilityToolRegistry(all, monitoring, sanitizer, properties);
    }

    // ---------------------------------------------------------------- Kubernetes and Tekton (existing tools)

    /** The investigation tools offered under the reliability agent's names; missing ones are left out. */
    @Bean
    KubernetesTools kubernetesTools(ObjectProvider<AgentTool> agentTools, AgentPipelineRunLookup pipelineRuns, AgentTaskRunLookup taskRuns) {
        Map<String, AgentTool> byName = agentTools.orderedStream().collect(Collectors.toMap(AgentTool::name, Function.identity(), (a, b) -> a));
        List<ReliabilityTool> tools = new ArrayList<>();
        adapt(tools, byName, "get_pipelinerun_details", d -> new KubernetesToolAdapter("get_pipeline_run_details",
                "Live and stored details of one PipelineRun: status, pipeline, parameters (sensitive values removed), timestamps and the status of every task.",
                "Retrieved PipelineRun details", d, "pipelineRunName", "PipelineRun name", false,
                (name, ns) -> pipelineRuns.findFirstByNamespaceAndPipelineRunNameOrderByIdDesc(ns, name).map(ReliabilityToolsConfig::ref).stream().toList()));
        adapt(tools, byName, "get_taskrun_details", d -> new KubernetesToolAdapter("get_task_run_details",
                "Live details of one TaskRun from the cluster: status, task, PipelineRun, Pod name, service account, failure reason and the outcome of every step.",
                "Retrieved TaskRun details", d, "taskRunName", "TaskRun name", false,
                (name, ns) -> taskRuns.findFirstByNamespaceAndTaskRunNameOrderByIdDesc(ns, name).map(ReliabilityToolsConfig::ref).stream().toList()));
        adapt(tools, byName, "get_taskrun_logs", d -> new KubernetesToolAdapter("get_task_run_logs",
                "The end of the logs (secrets redacted) of the failed steps of a TaskRun, with exit code and termination reason. Use it for build, test, script and permission errors.",
                "Read TaskRun logs", d, "taskRunName", "TaskRun name", true,
                (name, ns) -> taskRuns.findFirstByNamespaceAndTaskRunNameOrderByIdDesc(ns, name).map(ReliabilityToolsConfig::ref).stream().toList()));
        adapt(tools, byName, "get_serviceaccount_details", d -> new KubernetesToolAdapter("inspect_service_account_permissions",
                "A service account and the RoleBindings and ClusterRoleBindings that grant it permissions, with the rules of the referenced roles. Read-only; use it for Forbidden or RBAC errors.",
                "Inspected service account permissions", d, "serviceAccountName", "Service account name", false, (name, ns) -> List.of()));
        adapt(tools, byName, "get_deployment_status", d -> new KubernetesToolAdapter("inspect_deployment_status",
                "Desired, ready, available and updated replicas, conditions, images and rollout state of a Deployment.",
                "Inspected deployment status", d, "deploymentName", "Deployment name", false, (name, ns) -> List.of()));
        adapt(tools, byName, "get_pod_events", d -> new KubernetesToolAdapter("get_related_kubernetes_events",
                "Kubernetes events of one object (usually a Pod; the Pod name of a TaskRun is in its details), newest first: scheduling, image pulls, mounts, probes, evictions, OOM kills. Events expire after about an hour.",
                "Read related Kubernetes events", d, "objectName", "Name of the Pod (or other object) the events are about", false, (name, ns) -> List.of()));
        return new KubernetesTools(List.copyOf(tools));
    }

    private static void adapt(List<ReliabilityTool> tools, Map<String, AgentTool> byName, String existing,
                              Function<AgentTool, ReliabilityTool> adapter) {
        AgentTool delegate = byName.get(existing);
        if (delegate == null) {
            log.warn("Reliability agent: investigation tool {} is not available; its reliability tool is left out", existing);
            return;
        }
        tools.add(adapter.apply(delegate));
    }

    // ---------------------------------------------------------------- live Kubernetes resources

    @Bean
    KubernetesResourceReader kubernetesResourceReader(KubernetesClient client, KubernetesProperties kubernetes) {
        return new KubernetesResourceReader(client, kubernetes);
    }

    @Bean
    ReliabilityTool inspectKubernetesResources(KubernetesResourceReader reader, MonitoringProperties monitoring, Clock clock) {
        return new KubernetesResourceTool(reader, monitoring, clock);
    }

    // ---------------------------------------------------------------- database tools

    @Bean
    ReliabilityTool searchPipelineRuns(ReliabilityQueries queries, ResolutionService resolutions, MonitoringProperties monitoring,
                                       Clock clock) {
        return new FunctionTool("search_pipeline_runs",
                "PipelineRuns collected by the monitor, newest first, with status, failure reason and derived resolution status. Filter by namespace, pipeline, status and age. Use it to find runs, e.g. the latest successful or the last failed runs of a pipeline.",
                "Searched PipelineRuns",
                List.of(Parameter.namespace(false), Parameter.name("pipelineName", "Tekton pipeline name (not a PipelineRun name)", false),
                        Parameter.choice("status", "Execution status", STATUSES),
                        Parameter.integer("sinceDays", "Only runs started within this many days (default 30)", 1, 90),
                        Parameter.integer("limit", "Number of runs (default 10)", 1, MAX_LIMIT)),
                arguments -> {
                    List<PipelineRunEntity> runs = queries.pipelineRuns(since(clock, arguments), arguments.string("namespace"),
                            arguments.string("pipelineName"), Optional.ofNullable(arguments.string("status")).map(ExecutionStatus::valueOf).orElse(null),
                            monitoring.namespaces(), arguments.integer("limit", 10));
                    Map<Long, ResolutionStatus> resolution = new LinkedHashMap<>();
                    resolutions.pipelineRunSummaries(runs.stream().map(PipelineRunEntity::getId).toList())
                            .forEach(s -> resolution.put(s.runId(), s.status()));
                    List<Map<String, Object>> items = runs.stream().map(run -> {
                        Map<String, Object> item = runFields(run);
                        item.put("resolutionStatus", resolution.get(run.getId()));
                        return item;
                    }).toList();
                    return new Result(Map.of("count", items.size(), "pipelineRuns", items, "note", items.isEmpty() ? "No PipelineRun matches." : ""),
                            runs.stream().map(ReliabilityToolsConfig::ref).toList());
                });
    }

    @Bean
    ReliabilityTool searchFailedTaskRuns(ReliabilityQueries queries, MonitoringProperties monitoring, Clock clock) {
        return new FunctionTool("search_failed_task_runs",
                "Failed TaskRuns, newest first, with failure message, resolution status and the category, summary and root cause of their AI failure analysis. Filter by namespace, pipeline, task, AI failure category (e.g. IMAGE_PULL, PERMISSION_DENIED, DEPLOYMENT), resolution status, words in the message or analysis, and age. Scans at most the 500 most recent failures.",
                "Searched failed TaskRuns",
                List.of(Parameter.namespace(false), Parameter.name("pipelineName", "Tekton pipeline name", false),
                        Parameter.name("taskName", "Pipeline task name, e.g. build or deploy", false),
                        Parameter.choice("category", "AI failure analysis category", CATEGORIES),
                        Parameter.choice("resolutionStatus", "Resolution status; failures without a record are OPEN", RESOLUTIONS),
                        Parameter.text("text", "Words that must occur in the failure message, AI summary or root cause (case-insensitive)"),
                        Parameter.integer("sinceDays", "Only failures started within this many days (default 30)", 1, 90),
                        Parameter.integer("limit", "Number of failures (default 10)", 1, MAX_LIMIT)),
                arguments -> {
                    List<FailedTaskRun> candidates = queries.failedTaskRuns(since(clock, arguments), arguments.string("namespace"),
                            arguments.string("pipelineName"), arguments.string("taskName"), monitoring.namespaces(), SCAN_LIMIT);
                    Map<Long, LatestAnalysis> analyses = queries.latestAnalyses(candidates.stream().map(c -> c.taskRun().getId()).toList());
                    String category = arguments.string("category");
                    String resolution = arguments.string("resolutionStatus");
                    String text = Optional.ofNullable(arguments.string("text")).map(t -> t.toLowerCase(Locale.ROOT)).orElse(null);
                    List<FailedTaskRun> matches = candidates.stream().filter(c -> {
                        LatestAnalysis analysis = analyses.get(c.taskRun().getId());
                        if (category != null && (analysis == null || !category.equals(analysis.category()))) {
                            return false;
                        }
                        if (resolution != null && !resolution.equals(c.resolution().name())) {
                            return false;
                        }
                        if (text != null) {
                            String haystack = String.join(" ", Objects.toString(c.taskRun().getFailureMessage(), ""),
                                    analysis == null ? "" : Objects.toString(analysis.summary(), ""),
                                    analysis == null ? "" : Objects.toString(analysis.rootCause(), "")).toLowerCase(Locale.ROOT);
                            return haystack.contains(text);
                        }
                        return true;
                    }).limit(arguments.integer("limit", 10)).toList();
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
                    return new Result(data, matches.stream().map(c -> ref(c.taskRun())).toList());
                });
    }

    @Bean
    ReliabilityTool getFailureAnalysis(AgentTaskRunLookup taskRuns, FailureAnalysisQueryService analyses) {
        return new FunctionTool("get_failure_analysis",
                "The latest completed AI failure analysis of a failed TaskRun: category, severity, confidence, summary, root cause, observed facts and recommended actions.",
                "Read the AI failure analysis",
                List.of(Parameter.name("taskRunName", "TaskRun name", true), Parameter.namespace(true)),
                arguments -> {
                    TaskRunEntity taskRun = taskRun(taskRuns, arguments);
                    FailureAnalysisResponse analysis;
                    try {
                        analysis = analyses.latestOfTaskRun(taskRun.getId());
                    } catch (ResourceNotFoundException e) {
                        throw new ReliabilityToolException("TaskRun " + taskRun.getTaskRunName() + " has no completed AI failure analysis");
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
                    return new Result(data, List.of(ref(taskRun)));
                });
    }

    @Bean
    ReliabilityTool getFailurePatterns(FailurePatternAnalysisRepository patterns) {
        return new FunctionTool("get_failure_patterns",
                "Recurring failure patterns from the latest completed Failure Pattern Analysis (started by users on the Failure Patterns page): frequency, first/last occurrence, common root cause, responsible team, unresolved failures and recurrence after resolution.",
                "Checked recurring failure patterns",
                List.of(Parameter.namespace(false)),
                arguments -> {
                    String namespace = arguments.string("namespace");
                    FailurePatternAnalysisEntity analysis = patterns.findByStatus(PatternAnalysisStatus.COMPLETED,
                                    PageRequest.of(0, 10, Sort.by(Sort.Direction.DESC, "createdAt"))).stream()
                            .filter(a -> a.getReport() != null && (namespace == null || a.getNamespace() == null || namespace.equals(a.getNamespace())))
                            .findFirst()
                            .orElseThrow(() -> new ReliabilityToolException("No completed failure pattern analysis exists for this scope; "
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
                    return new Result(data, references);
                });
    }

    @Bean
    ReliabilityTool getResolutionHistory(AgentTaskRunLookup taskRuns, AgentPipelineRunLookup pipelineRuns, ResolutionService resolutions) {
        return new FunctionTool("get_resolution_history",
                "Resolution status (OPEN, INVESTIGATING, FIX_IN_PROGRESS, RESOLVED, REOPENED) of a failed TaskRun or the derived status of a PipelineRun, with the full history of changes: who changed what and when, including reopenings.",
                "Checked resolution history",
                List.of(Parameter.name("taskRunName", "TaskRun name (give this or pipelineRunName)", false),
                        Parameter.name("pipelineRunName", "PipelineRun name (give this or taskRunName)", false), Parameter.namespace(true)),
                arguments -> {
                    boolean byTask = arguments.string("taskRunName") != null;
                    if (byTask == (arguments.string("pipelineRunName") != null)) {
                        throw new ReliabilityToolException("Exactly one of taskRunName and pipelineRunName is required");
                    }
                    Map<String, Object> data = new LinkedHashMap<>();
                    if (byTask) {
                        TaskRunEntity taskRun = taskRun(taskRuns, arguments);
                        data.put("resolution", resolutions.taskRun(taskRun.getId()));
                        data.put("history", resolutions.taskRunHistory(taskRun.getId()));
                        return new Result(data, List.of(ref(taskRun)));
                    }
                    PipelineRunEntity run = pipelineRun(pipelineRuns, arguments.string("pipelineRunName"), arguments.string("namespace"));
                    data.put("resolution", resolutions.pipelineRun(run.getId()));
                    data.put("history", resolutions.pipelineRunHistory(run.getId()));
                    return new Result(data, List.of(ref(run)));
                });
    }

    @Bean
    ReliabilityTool comparePipelineRuns(AgentPipelineRunLookup pipelineRuns, TaskRunRepository taskRuns, ReliabilityQueries queries) {
        return new FunctionTool("compare_pipeline_runs",
                "Compares 2 or 3 PipelineRuns of one namespace side by side: status, timing, failed tasks with their failure messages and AI categories, and which tasks failed in all or only some of them.",
                "Compared PipelineRuns",
                List.of(Parameter.names("pipelineRunNames", "Names of the PipelineRuns to compare", 2, 3), Parameter.namespace(true)),
                arguments -> {
                    String namespace = arguments.string("namespace");
                    List<Map<String, Object>> runs = new ArrayList<>();
                    List<RunReference> references = new ArrayList<>();
                    Map<String, Set<String>> failedTasksByRun = new LinkedHashMap<>();
                    List<String> missing = new ArrayList<>();
                    for (String name : arguments.strings("pipelineRunNames")) {
                        Optional<PipelineRunEntity> found = pipelineRuns.findFirstByNamespaceAndPipelineRunNameOrderByIdDesc(namespace, name);
                        if (found.isEmpty()) {
                            missing.add(name);
                            continue;
                        }
                        PipelineRunEntity run = found.get();
                        references.add(ref(run));
                        List<TaskRunEntity> tasks = taskRuns.findByPipelineRun(run.getPipelineRunUid(), run.getNamespace(), run.getPipelineRunName());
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
                        throw new ReliabilityToolException("None of the PipelineRuns was found in namespace " + namespace);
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
                    return new Result(data, references.stream().distinct().limit(20).toList());
                });
    }

    // ---------------------------------------------------------------- helpers

    private static Instant since(Clock clock, Arguments arguments) {
        return clock.instant().minus(Duration.ofDays(arguments.integer("sinceDays", 30)));
    }

    private static TaskRunEntity taskRun(AgentTaskRunLookup taskRuns, Arguments arguments) {
        String name = arguments.string("taskRunName");
        String namespace = arguments.string("namespace");
        return taskRuns.findFirstByNamespaceAndTaskRunNameOrderByIdDesc(namespace, name)
                .orElseThrow(() -> new ReliabilityToolException("TaskRun " + name + " is not stored in namespace " + namespace));
    }

    private static PipelineRunEntity pipelineRun(AgentPipelineRunLookup pipelineRuns, String name, String namespace) {
        return pipelineRuns.findFirstByNamespaceAndPipelineRunNameOrderByIdDesc(namespace, name)
                .orElseThrow(() -> new ReliabilityToolException("PipelineRun " + name + " is not stored in namespace " + namespace));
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
