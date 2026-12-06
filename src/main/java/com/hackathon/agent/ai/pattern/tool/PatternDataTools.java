package com.hackathon.agent.ai.pattern.tool;

import com.hackathon.agent.ai.pattern.data.FailureGrouping;
import com.hackathon.agent.ai.pattern.data.FailureGrouping.Group;
import com.hackathon.agent.ai.pattern.data.FailureRecord;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport.PatternResolution;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport.Statistics;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.tool.AgentToolException;
import com.hackathon.agent.tool.validation.KubernetesName;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.validation.annotation.Validated;

/**
 * The pattern analysis agent's own read-only tools. They read the {@link PatternDataset} of the running analysis from
 * the {@code ToolContext}: the failures of the requested period and scope, already counted and grouped by the backend.
 * They never query outside it, never write, and return only figures the backend computed; the model interprets them.
 */
@Validated
public class PatternDataTools {

    static final int MAX_LIST = 5;
    static final int MAX_OCCURRENCES = 10;
    static final int MAX_DAYS = 31;
    static final int MAX_MESSAGE = 300;
    static final int MAX_ROOT_CAUSE = 400;
    static final int TOP = 10;
    static final String GROUP_ID = "G[0-9]{1,4}";

    private final LogSanitizer sanitizer;

    public PatternDataTools(LogSanitizer sanitizer) {
        this.sanitizer = sanitizer;
    }

    @Tool(name = "get_failure_statistics", description = "Statistics of the analysed period and scope, computed by the backend: PipelineRuns and TaskRuns in total and failed, failures by AI category and by resolution status, reopened failures, the number of failure groups and recurring groups, and the tasks and pipelines with the most failures. Start here.")
    public Map<String, Object> getFailureStatistics(ToolContext context) {
        PatternDataset data = dataset(context);
        Statistics s = data.statistics();
        List<FailureRecord> records = data.groups().stream().flatMap(g -> g.members().stream()).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("period", ordered("from", s.from(), "to", s.to(),
                "namespace", s.namespace() == null ? "all monitored namespaces" : s.namespace(),
                "pipeline", s.pipelineName() == null ? "all pipelines" : s.pipelineName()));
        result.put("pipelineRuns", s.totalPipelineRuns());
        result.put("failedPipelineRuns", s.failedPipelineRuns());
        result.put("taskRuns", s.totalTaskRuns());
        result.put("failedTaskRuns", s.failedTaskRuns());
        result.put("failedTaskRunsGrouped", s.sampledTaskRuns());
        result.put("failedTaskRunsWithAiAnalysis", s.taskRunsWithAiAnalysis());
        result.put("failuresByCategory", s.failuresByCategory());
        result.put("failuresByResolution", s.failuresByResolution());
        result.put("reopenedTaskRuns", s.reopenedTaskRuns());
        result.put("failureGroups", s.signatureGroupCount());
        result.put("recurringGroups", data.groups().stream().filter(g -> g.members().size() >= 2).count());
        result.put("topTasks", top(records, FailureRecord::taskName));
        result.put("topPipelines", top(records, FailureRecord::pipelineName));
        List<String> notes = new ArrayList<>();
        if (s.sampled()) {
            notes.add("Only the %d most recent of %d failed TaskRuns were grouped.".formatted(s.sampledTaskRuns(), s.failedTaskRuns()));
        }
        if (data.hiddenGroups() > 0) {
            notes.add("%d smaller groups are not available to the tools.".formatted(data.hiddenGroups()));
        }
        data.missing().forEach(source -> notes.add("The " + source + " could not be read."));
        result.put("notes", notes);
        return result;
    }

    @Tool(name = "get_failure_groups", description = "Failure groups of the period, the largest first. The backend formed each group from failures of one task with the same AI category, the same normalized error message and matching AI root causes. Filter by task, pipeline, category and minimum size; page with offset. Returns per group: id, task, category, error signature, occurrences, PipelineRuns, first and last occurrence, unresolved failures and recurrences after resolution.")
    public Map<String, Object> getFailureGroups(
            @ToolParam(required = false, description = "Exact task name") @KubernetesName String taskName,
            @ToolParam(required = false, description = "Exact pipeline name") @KubernetesName String pipelineName,
            @ToolParam(required = false, description = "AI failure category, e.g. TEST_FAILURE, PERMISSION_DENIED, or UNANALYSED") @Pattern(regexp = "[A-Z_]{2,40}") String category,
            @ToolParam(required = false, description = "Only groups with at least this many failures; default 2") @Min(1) @Max(100000) Integer minOccurrences,
            @ToolParam(required = false, description = "Groups to skip; default 0") @Min(0) @Max(10000) Integer offset,
            @ToolParam(required = false, description = "Groups to return, 1 to 20; default 10") @Min(1) @Max(20) Integer limit,
            ToolContext context) {
        PatternDataset data = dataset(context);
        int min = minOccurrences == null ? 2 : minOccurrences;
        List<Group> matching = data.groups().stream()
                .filter(g -> g.members().size() >= min)
                .filter(g -> taskName == null || taskName.equals(g.taskName()))
                .filter(g -> category == null || category.equals(g.category()))
                .filter(g -> pipelineName == null || g.members().stream().anyMatch(m -> pipelineName.equals(m.pipelineName())))
                .toList();
        int from = Math.min(offset == null ? 0 : offset, matching.size());
        List<Group> page = matching.subList(from, Math.min(matching.size(), from + (limit == null ? 10 : limit)));
        data.saw(page);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("matchingGroups", matching.size());
        result.put("offset", from);
        result.put("groups", page.stream().map(this::summary).toList());
        if (from + page.size() < matching.size()) {
            result.put("nextOffset", from + page.size());
        }
        return result;
    }

    @Tool(name = "get_failure_group_details", description = "Everything the backend knows about one failure group: why its failures are grouped, resolution statuses, reopenings and recurrences after resolution, the AI root causes of its failures, steps, exit codes, failures per day and the most recent occurrences with their sanitized error messages.")
    public Map<String, Object> getFailureGroupDetails(
            @ToolParam(description = "Group id, e.g. G1") @NotNull @Pattern(regexp = GROUP_ID) String groupId,
            ToolContext context) {
        PatternDataset data = dataset(context);
        Group group = group(data, groupId);
        data.saw(List.of(group));
        Map<String, Object> result = summary(group);
        result.put("groupedBecause", group.basis());
        PatternResolution resolution = FailureGrouping.resolution(group.members());
        result.put("resolution", ordered("byStatus", resolution.byStatus(), "unresolved", resolution.unresolved(),
                "reopenCount", resolution.reopenCount(), "recurrencesAfterResolution", resolution.recurrencesAfterResolution()));
        result.put("aiRootCauses", rootCauses(group.members()));
        result.put("failedWithoutAiAnalysis", group.members().stream().filter(m -> m.analysisRootCause() == null).count());
        result.put("steps", distinct(group.members(), FailureRecord::stepName));
        result.put("exitCodes", distinct(group.members(), m -> m.exitCode() == null ? null : String.valueOf(m.exitCode())));
        result.put("failureReasons", distinct(group.members(), FailureRecord::failureReason));
        Map<String, Long> byDay = new TreeMap<>(Comparator.reverseOrder());
        group.members().stream().map(FailureRecord::startTime).filter(Objects::nonNull)
                .forEach(t -> byDay.merge(t.atZone(ZoneOffset.UTC).toLocalDate().toString(), 1L, Long::sum));
        result.put("failuresPerDayUtc", byDay.entrySet().stream().limit(MAX_DAYS)
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, (a, b) -> a, LinkedHashMap::new)));
        result.put("recentOccurrences", group.members().stream()
                .sorted(Comparator.comparing(FailureRecord::startTime, Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(MAX_OCCURRENCES)
                .map(m -> {
                    Map<String, Object> occurrence = ordered("taskRun", m.taskRunName(), "pipelineRun", m.pipelineRunName(),
                            "pipeline", m.pipelineName(), "namespace", m.namespace(), "started", m.startTime(),
                            "resolution", m.resolution(), "reason", m.failureReason());
                    occurrence.put("message", sanitizer.sanitizeMessage(firstNonBlank(m.containerMessage(), m.failureMessage(),
                            m.podMessage()), MAX_MESSAGE));
                    return occurrence;
                })
                .toList());
        return result;
    }

    @Tool(name = "compare_failure_groups", description = "Compares 2 to 5 failure groups to decide whether they are one problem: for each pair whether task, category and error signature are the same, whether their AI root causes match, the code identifiers and pipelines they share and whether their periods overlap; and the figures of all of them together (failures, PipelineRuns, first and last occurrence, resolution).")
    public Map<String, Object> compareFailureGroups(
            @ToolParam(description = "Ids of the groups to compare, e.g. [\"G1\", \"G4\"]") @NotNull @Size(min = 2, max = 5) List<@NotNull @Pattern(regexp = GROUP_ID) String> groupIds,
            ToolContext context) {
        PatternDataset data = dataset(context);
        List<Group> groups = new ArrayList<>();
        for (String id : new LinkedHashSet<>(groupIds)) {
            groups.add(group(data, id));
        }
        if (groups.size() < 2) {
            throw new AgentToolException("Give at least two different groups");
        }
        data.saw(groups);
        List<Map<String, Object>> pairs = new ArrayList<>();
        for (int i = 0; i < groups.size(); i++) {
            for (int j = i + 1; j < groups.size(); j++) {
                pairs.add(pair(groups.get(i), groups.get(j)));
            }
        }
        List<FailureRecord> all = groups.stream().flatMap(g -> g.members().stream()).toList();
        PatternResolution resolution = FailureGrouping.resolution(all);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("groups", groups.stream().map(g -> ordered("id", g.id(), "task", g.taskName(), "category", g.category(),
                "signature", g.signature(), "occurrences", g.members().size())).toList());
        result.put("pairs", pairs);
        result.put("together", ordered("occurrences", all.size(),
                "pipelineRuns", all.stream().map(m -> m.pipelineRunUid() == null ? "tr:" + m.taskRunId() : m.pipelineRunUid()).distinct().count(),
                "firstOccurrence", all.stream().map(FailureRecord::startTime).filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(null),
                "lastOccurrence", all.stream().map(FailureRecord::startTime).filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null),
                "unresolved", resolution.unresolved(), "recurrencesAfterResolution", resolution.recurrencesAfterResolution()));
        return result;
    }

    private Map<String, Object> pair(Group a, Group b) {
        List<String> causesA = a.members().stream().map(FailureRecord::analysisRootCause).filter(Objects::nonNull).distinct().toList();
        List<String> causesB = b.members().stream().map(FailureRecord::analysisRootCause).filter(Objects::nonNull).distinct().toList();
        Set<String> shared = new TreeSet<>(identifiers(causesA));
        shared.retainAll(identifiers(causesB));
        Set<String> pipelinesA = new HashSet<>(distinct(a.members(), FailureRecord::pipelineName, Integer.MAX_VALUE));
        Map<String, Object> pair = ordered("groups", List.of(a.id(), b.id()),
                "sameTask", Objects.equals(a.taskName(), b.taskName()),
                "sameCategory", Objects.equals(a.category(), b.category()),
                "sameSignature", Objects.equals(a.signature(), b.signature()),
                // null: one of them has no AI root cause to compare
                "rootCausesMatch", causesA.isEmpty() || causesB.isEmpty() ? null
                        : causesA.stream().anyMatch(x -> causesB.stream().anyMatch(y -> FailureGrouping.similarRootCause(x, y))),
                "sharedCodeIdentifiers", shared.stream().limit(TOP).toList(),
                "sharedPipelines", distinct(b.members(), FailureRecord::pipelineName, Integer.MAX_VALUE).stream()
                        .filter(pipelinesA::contains).limit(TOP).toList());
        pair.put("periodsOverlap", a.first() != null && b.first() != null && !a.last().isBefore(b.first()) && !b.last().isBefore(a.first()));
        return pair;
    }

    private Map<String, Object> summary(Group g) {
        PatternResolution resolution = FailureGrouping.resolution(g.members());
        return ordered("id", g.id(), "task", g.taskName(), "category", g.category(), "signature", g.signature(),
                "occurrences", g.members().size(), "pipelineRuns", g.pipelineRuns(),
                "pipelines", distinct(g.members(), FailureRecord::pipelineName),
                "namespaces", distinct(g.members(), FailureRecord::namespace),
                "firstOccurrence", g.first(), "lastOccurrence", g.last(),
                "unresolved", resolution.unresolved(), "recurrencesAfterResolution", resolution.recurrencesAfterResolution(),
                "withAiRootCause", g.members().stream().filter(m -> m.analysisRootCause() != null).count());
    }

    private List<String> rootCauses(List<FailureRecord> members) {
        return members.stream().map(FailureRecord::analysisRootCause).filter(Objects::nonNull).distinct().limit(MAX_LIST)
                .map(cause -> sanitizer.sanitizeMessage(cause, MAX_ROOT_CAUSE)).filter(Objects::nonNull).toList();
    }

    private static Set<String> identifiers(List<String> texts) {
        Set<String> names = new TreeSet<>();
        texts.forEach(text -> names.addAll(FailureGrouping.identifiers(text)));
        return names;
    }

    private static List<Map<String, Object>> top(List<FailureRecord> records, Function<FailureRecord, String> key) {
        Map<String, Long> counts = records.stream().map(key).filter(Objects::nonNull)
                .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .limit(TOP).map(e -> ordered("name", e.getKey(), "failures", e.getValue())).toList();
    }

    private static List<String> distinct(List<FailureRecord> members, Function<FailureRecord, String> value) {
        return distinct(members, value, MAX_LIST);
    }

    private static List<String> distinct(List<FailureRecord> members, Function<FailureRecord, String> value, int max) {
        return members.stream().map(value).filter(Objects::nonNull).distinct().limit(max).toList();
    }

    private static Group group(PatternDataset data, String id) {
        return data.group(id).orElseThrow(() -> new AgentToolException("Unknown failure group '" + id + "'; "
                + (data.groups().isEmpty() ? "there are no groups" : "the groups are G1 to G" + data.groups().size())));
    }

    private static PatternDataset dataset(ToolContext context) {
        if (context == null || !(context.getContext().get(PatternDataset.KEY) instanceof PatternDataset data)) {
            throw new IllegalStateException("Pattern tools run only inside a pattern analysis");
        }
        return data;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static Map<String, Object> ordered(Object... keysAndValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            Object value = keysAndValues[i + 1];
            map.put((String) keysAndValues[i], value instanceof Instant instant ? instant.toString() : value);
        }
        return map;
    }
}
