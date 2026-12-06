package com.hackathon.agent.ai.pattern.agent;

import com.hackathon.agent.ai.analysis.model.FailureCategory;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.ai.investigate.agent.AgentReportValidator;
import com.hackathon.agent.ai.investigate.model.AgentReport.Team;
import com.hackathon.agent.ai.pattern.agent.PatternAnswerParser.PatternAnswer;
import com.hackathon.agent.ai.pattern.agent.PatternAnswerParser.ProposedPattern;
import com.hackathon.agent.ai.pattern.data.FailureGrouping;
import com.hackathon.agent.ai.pattern.data.FailureGrouping.Group;
import com.hackathon.agent.ai.pattern.data.FailureHistoryRepository.FailureHistory;
import com.hackathon.agent.ai.pattern.data.FailureRecord;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport.Pattern;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport.RunRef;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport.SignatureGroup;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport.Statistics;
import com.hackathon.agent.ai.pattern.model.PatternModel.PatternConfidence;
import com.hackathon.agent.ai.pattern.model.PatternModel.PatternPriority;
import com.hackathon.agent.resolution.model.ResolutionStatus;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Turns the answer of the model into a report the data supports. The model may only refer to groups it was given;
 * every count, date, run and resolution figure is computed here from those groups. A pattern needs at least two
 * failures. Confidence is lowered when the data is thin, texts are sanitized and bounded, and destructive or
 * privilege-widening recommendations are removed.
 */
public class PatternReportBuilder {

    static final int MIN_OCCURRENCES = 2;
    static final int MAX_RUNS = 20;
    static final int MAX_SIGNATURE_GROUPS = 30;
    static final int MAX_TITLE = 160;
    static final int MAX_TEXT = 1000;
    static final int MAX_ITEM = 600;
    static final int MAX_ITEMS = 8;

    static final String NO_ROOT_CAUSE = "Not determined from the available data.";
    static final String NO_TEAM = "The failures do not show which team owns the cause.";

    private final LogSanitizer sanitizer;

    public PatternReportBuilder(LogSanitizer sanitizer) {
        this.sanitizer = sanitizer;
    }

    public Statistics statistics(Instant from, Instant to, String namespace, String pipelineName, FailureHistory history,
                                 int groupCount) {
        List<FailureRecord> records = history.records();
        Map<String, Long> byCategory = new TreeMap<>();
        Map<ResolutionStatus, Long> byResolution = new EnumMap<>(ResolutionStatus.class);
        for (ResolutionStatus status : ResolutionStatus.values()) {
            byResolution.put(status, 0L);
        }
        for (FailureRecord record : records) {
            byCategory.merge(record.analysisCategory() == null ? "UNANALYSED" : record.analysisCategory(), 1L, Long::sum);
            byResolution.merge(record.resolution(), 1L, Long::sum);
        }
        return new Statistics(from, to, namespace, pipelineName, history.totalPipelineRuns(), history.failedPipelineRuns(),
                history.totalTaskRuns(), history.failedTaskRuns(), records.size(), records.size() < history.failedTaskRuns(),
                (int) records.stream().filter(r -> r.analysisCategory() != null).count(), groupCount, byCategory, byResolution,
                (int) records.stream().filter(r -> r.reopenCount() > 0).count());
    }

    /** Groups that occurred more than once, the largest first; computed without AI. */
    public List<SignatureGroup> signatureGroups(List<Group> groups) {
        return groups.stream().filter(g -> g.members().size() >= MIN_OCCURRENCES).limit(MAX_SIGNATURE_GROUPS)
                .map(g -> new SignatureGroup(g.id(), g.signature(), g.category(), g.members().size(), (int) g.pipelineRuns(),
                        g.taskName() == null ? List.of() : List.of(g.taskName()), g.first(), g.last(),
                        FailureGrouping.resolution(g.members()), g.basis()))
                .toList();
    }

    /** A report without patterns, when the model was not asked or did not answer. */
    public FailurePatternReport withoutAi(Statistics statistics, List<Group> groups, String summary, List<String> limitations) {
        return new FailurePatternReport(statistics, summary, List.of(), signatureGroups(groups), List.of(), List.copyOf(limitations), false);
    }

    /**
     * @param offered     ids of the groups that were in the prompt
     * @param limitations known limitations, completed here
     */
    public FailurePatternReport build(PatternAnswer answer, Statistics statistics, List<Group> groups, Set<String> offered,
                                      List<String> limitations) {
        Map<String, Group> byId = new LinkedHashMap<>();
        groups.stream().filter(g -> offered.contains(g.id())).forEach(g -> byId.put(g.id(), g));
        Set<String> used = new HashSet<>();
        List<Pattern> patterns = new ArrayList<>();
        int unknownGroups = 0;
        int oneOff = 0;
        int[] removedActions = {0};
        for (ProposedPattern proposed : answer.patterns()) {
            List<Group> members = new ArrayList<>();
            for (String id : new LinkedHashSet<>(proposed.groupIds())) {
                String key = id.trim().toUpperCase(Locale.ROOT);
                Group group = byId.get(key);
                if (group != null && used.add(key)) {
                    members.add(group);
                }
            }
            if (members.isEmpty()) {
                unknownGroups++;
                continue;
            }
            List<FailureRecord> records = members.stream().flatMap(g -> g.members().stream())
                    .sorted(Comparator.comparing(FailureRecord::startTime, Comparator.nullsLast(Comparator.reverseOrder()))).toList();
            if (records.size() < MIN_OCCURRENCES) {
                members.forEach(g -> used.remove(g.id()));
                oneOff++;
                continue;
            }
            patterns.add(pattern(proposed, members, records, statistics.sampledTaskRuns(), removedActions));
        }
        patterns.sort(Comparator.comparingInt(Pattern::occurrences).reversed());

        List<String> notes = new ArrayList<>(limitations);
        if (unknownGroups > 0) {
            notes.add(unknownGroups + " proposed pattern(s) referred to no known failure group and were dropped.");
        }
        if (oneOff > 0) {
            notes.add(oneOff + " proposed pattern(s) had a single failure and were dropped; a pattern needs at least two.");
        }
        if (removedActions[0] > 0) {
            notes.add(removedActions[0] + " recommendation(s) proposing destructive or privilege-widening operations were removed.");
        }
        if (patterns.isEmpty()) {
            notes.add("No recurring pattern is supported by the data of this period.");
        }
        String summary = text(answer.summary(), MAX_TEXT).orElse(patterns.isEmpty()
                ? "No recurring failure pattern was identified in this period."
                : patterns.size() + " recurring failure pattern(s) were identified.");
        return new FailurePatternReport(statistics, summary, List.copyOf(patterns), signatureGroups(groups),
                texts(answer.evidenceGaps(), MAX_ITEMS), List.copyOf(notes), true);
    }

    private Pattern pattern(ProposedPattern proposed, List<Group> members, List<FailureRecord> records, int sampled,
                            int[] removedActions) {
        String category = category(proposed.failureCategory(), members);
        Team team = team(proposed.responsibleTeam());
        boolean analysed = records.stream().anyMatch(r -> r.analysisRootCause() != null);
        long signatures = members.stream().map(Group::signature).distinct().count();

        PatternConfidence confidence = confidence(proposed.confidence());
        List<String> reasons = new ArrayList<>();
        if (!analysed && FailureCategory.UNKNOWN.name().equals(category) && confidence != PatternConfidence.LOW) {
            confidence = PatternConfidence.LOW;
            reasons.add("no AI failure analysis supports the cause and its category is unknown");
        } else if (!analysed && confidence == PatternConfidence.HIGH) {
            confidence = PatternConfidence.MEDIUM;
            reasons.add("no AI failure analysis of these failures supports the cause");
        }
        if (records.size() < 3 && confidence == PatternConfidence.HIGH) {
            confidence = PatternConfidence.MEDIUM;
            reasons.add("only " + records.size() + " failures");
        }
        if (signatures > 1 && confidence == PatternConfidence.HIGH) {
            confidence = PatternConfidence.MEDIUM;
            reasons.add("it combines different error messages");
        }

        List<String> actions = new ArrayList<>();
        for (String action : texts(proposed.preventiveActions(), MAX_ITEMS)) {
            if (AgentReportValidator.isUnsafe(action)) {
                removedActions[0]++;
            } else {
                actions.add(action);
            }
        }

        Map<String, RunRef> pipelineRuns = new LinkedHashMap<>();
        for (FailureRecord record : records) {
            String key = record.pipelineRunUid() == null ? "tr:" + record.taskRunId() : record.pipelineRunUid();
            if (record.pipelineRunName() != null) {
                pipelineRuns.putIfAbsent(key, new RunRef(record.pipelineRunId(), record.pipelineRunName(), record.namespace()));
            }
        }
        String fallbackTitle = members.getFirst().taskName() + ": " + category.toLowerCase(Locale.ROOT).replace('_', ' ');
        return new Pattern(
                text(proposed.title(), MAX_TITLE).orElse(fallbackTitle),
                text(proposed.description(), MAX_TEXT).orElse(""),
                category,
                records.size(),
                sampled == 0 ? BigDecimal.ZERO : BigDecimal.valueOf(records.size() * 100.0 / sampled).setScale(1, RoundingMode.HALF_UP),
                records.stream().map(FailureRecord::startTime).filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(null),
                records.stream().map(FailureRecord::startTime).filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null),
                pipelineRuns.size(),
                records.size(),
                pipelineRuns.values().stream().limit(MAX_RUNS).toList(),
                records.stream().limit(MAX_RUNS).map(r -> new RunRef(r.taskRunId(), r.taskRunName(), r.namespace())).toList(),
                distinct(records.stream().map(FailureRecord::taskName).toList()),
                distinct(records.stream().map(FailureRecord::pipelineName).toList()),
                distinct(records.stream().map(FailureRecord::namespace).toList()),
                text(proposed.commonRootCause(), MAX_TEXT).orElse(NO_ROOT_CAUSE),
                texts(proposed.evidence(), MAX_ITEMS),
                team,
                text(proposed.teamReason(), MAX_ITEM).orElse(team == Team.UNKNOWN ? NO_TEAM : ""),
                FailureGrouping.resolution(records),
                List.copyOf(actions),
                confidence,
                confidenceReason(text(proposed.confidenceReason(), MAX_ITEM).orElse(null), reasons),
                members.stream().map(Group::id).toList(),
                members.stream().map(g -> "%s · %s, %d×: %s. Grouped because: %s".formatted(g.id(), g.taskName(),
                        g.members().size(), g.signature(), g.basis())).toList(),
                priority(proposed.priority()));
    }

    /** The proposed category if it is known, otherwise the one the groups share. */
    private static String category(String proposed, List<Group> members) {
        Optional<String> known = known(proposed);
        if (known.isPresent()) {
            return known.get();
        }
        List<String> categories = members.stream().map(Group::category).distinct().toList();
        return categories.size() == 1 ? known(categories.getFirst()).orElse(FailureCategory.UNKNOWN.name()) : FailureCategory.UNKNOWN.name();
    }

    private static Optional<String> known(String category) {
        if (category == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(FailureCategory.valueOf(category.trim().toUpperCase(Locale.ROOT)).name());
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static Team team(String value) {
        try {
            return value == null ? Team.UNKNOWN : Team.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return Team.UNKNOWN;
        }
    }

    /** The agent's explanation, followed by why the backend lowered the confidence; null when there is neither. */
    private static String confidenceReason(String explanation, List<String> reasons) {
        String lowered = reasons.isEmpty() ? null : "Lowered because " + String.join(" and ", reasons) + ".";
        if (explanation == null) {
            return lowered;
        }
        return lowered == null ? explanation : explanation + " " + lowered;
    }

    private static PatternPriority priority(String value) {
        try {
            return value == null ? null : PatternPriority.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static PatternConfidence confidence(String value) {
        try {
            return value == null ? PatternConfidence.LOW : PatternConfidence.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return PatternConfidence.LOW;
        }
    }

    private Optional<String> text(String value, int max) {
        return Optional.ofNullable(sanitizer.sanitizeMessage(value, max)).map(String::strip).filter(s -> !s.isEmpty());
    }

    private List<String> texts(List<String> values, int max) {
        return values.stream().map(v -> text(v, MAX_ITEM)).flatMap(Optional::stream).distinct().limit(max).toList();
    }

    private static List<String> distinct(List<String> values) {
        return values.stream().filter(Objects::nonNull).distinct().limit(MAX_RUNS).toList();
    }
}
