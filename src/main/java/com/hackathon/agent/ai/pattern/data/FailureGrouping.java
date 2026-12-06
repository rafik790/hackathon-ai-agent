package com.hackathon.agent.ai.pattern.data;

import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport.PatternResolution;
import com.hackathon.agent.resolution.model.ResolutionStatus;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Groups failures without AI: failures of the same task with the same AI analysis category and the same normalized
 * error signature belong together. Normalizing removes what differs between occurrences of one problem: run names,
 * ids, hashes and numbers. The model may later combine groups into one pattern, but never splits or invents them.
 */
public class FailureGrouping {

    static final int MAX_SIGNATURE = 200;
    static final String UNANALYSED = "UNANALYSED";

    private static final Pattern UUID = Pattern.compile("\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b");
    private static final Pattern HEX = Pattern.compile("\\b(?=[a-f]*\\d)[0-9a-f]{7,}\\b");
    /** Suffixes Kubernetes generates for pods and runs, e.g. -bb7hj or -x2k9p-pod. */
    private static final Pattern GENERATED_SUFFIX = Pattern.compile("-(?=[a-z]*\\d)[a-z0-9]{5}\\b");
    private static final Pattern NUMBER = Pattern.compile("\\d+(?:\\.\\d+)*");
    private static final Pattern SPACE = Pattern.compile("\\s+");

    private final LogSanitizer sanitizer;

    public FailureGrouping(LogSanitizer sanitizer) {
        this.sanitizer = sanitizer;
    }

    /**
     * Failures with one signature and, where AI analyses exist, a matching root cause; id is G1, G2, ... from the
     * largest group to the smallest.
     *
     * @param basis why these failures are one group, shown in the report and to the model
     */
    public record Group(String id, String taskName, String category, String signature, String basis, List<FailureRecord> members) {

        public Instant first() {
            return members.stream().map(FailureRecord::startTime).filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(null);
        }

        public Instant last() {
            return members.stream().map(FailureRecord::startTime).filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
        }

        public long pipelineRuns() {
            return members.stream().map(m -> m.pipelineRunUid() == null ? "tr:" + m.taskRunId() : m.pipelineRunUid()).distinct().count();
        }
    }

    /** Largest groups first; among equal ones the most recent first. */
    public List<Group> group(List<FailureRecord> records) {
        Map<String, List<FailureRecord>> byKey = new LinkedHashMap<>();
        Map<String, String[]> keys = new LinkedHashMap<>();
        for (FailureRecord record : records) {
            String task = record.taskName() == null ? "(no task name)" : record.taskName();
            String category = record.analysisCategory() == null ? UNANALYSED : record.analysisCategory();
            String signature = signature(record);
            String key = task + "\u0000" + category + "\u0000" + signature;
            byKey.computeIfAbsent(key, k -> new ArrayList<>()).add(record);
            keys.putIfAbsent(key, new String[] {task, category, signature});
        }
        // A shared message such as '"step-test" exited with code 1' says little; the root causes decide.
        List<Group> unnumbered = new ArrayList<>();
        for (Map.Entry<String, List<FailureRecord>> entry : byKey.entrySet()) {
            String[] key = keys.get(entry.getKey());
            for (Cluster cluster : byRootCause(entry.getValue())) {
                unnumbered.add(new Group(null, key[0], key[1], key[2], cluster.basis(), List.copyOf(cluster.members())));
            }
        }
        List<Group> sorted = unnumbered.stream()
                .sorted(Comparator.<Group>comparingInt(g -> -g.members().size())
                        .thenComparing(g -> lastStart(g.members()), Comparator.reverseOrder()))
                .toList();
        List<Group> groups = new ArrayList<>();
        for (Group group : sorted) {
            groups.add(new Group("G" + (groups.size() + 1), group.taskName(), group.category(), group.signature(), group.basis(),
                    group.members()));
        }
        return List.copyOf(groups);
    }

    private record Cluster(List<FailureRecord> members, String basis) {
    }

    /**
     * Splits failures with the same task, category and message by their AI root causes. Two root causes match when
     * they name a common code identifier (class, exception, ...) and no different test classes, or, without such
     * names, when most of their words are the same. Failures without a root cause stay together, by message only.
     */
    private List<Cluster> byRootCause(List<FailureRecord> records) {
        List<List<FailureRecord>> clusters = new ArrayList<>();
        List<FailureRecord> withoutCause = new ArrayList<>();
        for (FailureRecord record : records) {
            if (record.analysisRootCause() == null || record.analysisRootCause().isBlank()) {
                withoutCause.add(record);
                continue;
            }
            clusters.stream().filter(c -> similarRootCause(c.getFirst().analysisRootCause(), record.analysisRootCause()))
                    .findFirst().ifPresentOrElse(c -> c.add(record), () -> clusters.add(new ArrayList<>(List.of(record))));
        }
        List<Cluster> result = new ArrayList<>();
        for (List<FailureRecord> cluster : clusters) {
            result.add(new Cluster(cluster, basis(cluster)));
        }
        if (!withoutCause.isEmpty()) {
            result.add(new Cluster(withoutCause, withoutCause.size() > 1
                    ? BASIS_MESSAGE + "; no AI root cause available, so similar-looking failures may differ" : BASIS_MESSAGE));
        }
        return result;
    }

    static final String BASIS_MESSAGE = "Same task, failure category and normalized error message";

    private String basis(List<FailureRecord> cluster) {
        if (cluster.size() < 2) {
            return BASIS_MESSAGE;
        }
        Set<String> shared = null;
        for (FailureRecord member : cluster) {
            Set<String> names = identifiers(member.analysisRootCause());
            if (shared == null) {
                shared = new TreeSet<>(names);
            } else {
                shared.retainAll(names);
            }
        }
        return shared == null || shared.isEmpty()
                ? BASIS_MESSAGE + "; AI root causes are worded alike"
                : BASIS_MESSAGE + "; AI root causes all name " + String.join(", ", shared.stream().limit(3).toList());
    }

    public static boolean similarRootCause(String a, String b) {
        Set<String> namesA = identifiers(a);
        Set<String> namesB = identifiers(b);
        if (!namesA.isEmpty() && !namesB.isEmpty()) {
            Set<String> testsA = tests(namesA);
            Set<String> testsB = tests(namesB);
            if (!testsA.isEmpty() && !testsB.isEmpty() && disjoint(testsA, testsB)) {
                return false;
            }
            return !disjoint(namesA, namesB);
        }
        Set<String> wordsA = words(a);
        Set<String> wordsB = words(b);
        if (wordsA.isEmpty() || wordsB.isEmpty()) {
            return false;
        }
        Set<String> union = new HashSet<>(wordsA);
        union.addAll(wordsB);
        long common = wordsA.stream().filter(wordsB::contains).count();
        return common >= MIN_SIMILARITY * union.size();
    }

    static final double MIN_SIMILARITY = 0.6;

    /** Names that occur in unrelated failures and therefore prove nothing. */
    private static final Set<String> GENERIC = Set.of("TaskRun", "PipelineRun", "ServiceAccount", "ConfigMap", "RuntimeException",
            "NullPointerException", "IllegalStateException", "IllegalArgumentException", "AssertionError", "AssertionFailedError",
            "Exception", "Error", "JUnit", "GitHub", "OpenShift", "Kubernetes", "Tekton", "Maven", "Gradle", "Docker", "Dockerfile");
    private static final Pattern IDENTIFIER = Pattern.compile(
            "\\b(?:[A-Z][a-z0-9]+(?:[A-Z][A-Za-z0-9]*)+|[A-Za-z]\\w*(?:Exception|Error)|[a-z]\\w*(?:\\.[a-z]\\w*){2,})\\b");
    private static final Pattern WORD = Pattern.compile("[a-z][a-z]{2,}");
    private static final Set<String> STOP_WORDS = Set.of("the", "and", "but", "was", "with", "for", "from", "that", "this", "not",
            "are", "has", "had", "its", "into", "when", "because", "which", "after", "before", "failed", "fails", "failure");

    /** Code identifiers (classes, exceptions, packages) a text names, without generic ones. */
    public static Set<String> identifiers(String text) {
        Set<String> names = new TreeSet<>();
        if (text != null) {
            IDENTIFIER.matcher(text).results().map(m -> m.group()).filter(n -> !GENERIC.contains(n)).forEach(names::add);
        }
        return names;
    }

    private static Set<String> tests(Set<String> names) {
        Set<String> tests = new HashSet<>();
        names.stream().filter(n -> n.matches(".*(Test|Tests|IT|Spec)$")).forEach(tests::add);
        return tests;
    }

    private static Set<String> words(String text) {
        Set<String> words = new HashSet<>();
        WORD.matcher(text.toLowerCase(Locale.ROOT)).results().map(m -> m.group()).filter(w -> !STOP_WORDS.contains(w)).forEach(words::add);
        return words;
    }

    private static boolean disjoint(Set<String> a, Set<String> b) {
        return a.stream().noneMatch(b::contains);
    }

    /** The normalized error of a failure, from the most specific message available. */
    String signature(FailureRecord record) {
        String message = firstNonBlank(record.containerMessage(), record.failureMessage(), record.podMessage(),
                record.containerReason(), record.podReason(), record.failureReason());
        String text = message == null ? "no failure message" : Objects.requireNonNullElse(sanitizer.sanitizeMessage(message, 2000), "");
        for (String name : new String[] {record.taskRunName(), record.pipelineRunName()}) {
            if (name != null && !name.isBlank()) {
                text = Pattern.compile(Pattern.quote(name), Pattern.CASE_INSENSITIVE).matcher(text).replaceAll("<run>");
            }
        }
        text = text.toLowerCase(Locale.ROOT);
        text = UUID.matcher(text).replaceAll("<id>");
        text = HEX.matcher(text).replaceAll("<hex>");
        text = GENERATED_SUFFIX.matcher(text).replaceAll("-<x>");
        text = NUMBER.matcher(text).replaceAll("<n>");
        text = SPACE.matcher(text).replaceAll(" ").trim();
        StringBuilder signature = new StringBuilder();
        if (record.stepName() != null && !record.stepName().isBlank()) {
            signature.append("step ").append(record.stepName().toLowerCase(Locale.ROOT)).append(": ");
        }
        signature.append(text.isEmpty() ? "no failure message" : text);
        if (record.exitCode() != null) {
            signature.append(" [exit ").append(record.exitCode()).append(']');
        }
        return signature.length() <= MAX_SIGNATURE ? signature.toString() : signature.substring(0, MAX_SIGNATURE - 3) + "...";
    }

    /**
     * Resolution of a set of failures. A recurrence after resolution is a failure that started after another failure
     * of the set had been marked resolved.
     */
    public static PatternResolution resolution(List<FailureRecord> members) {
        Map<ResolutionStatus, Integer> byStatus = new EnumMap<>(ResolutionStatus.class);
        for (ResolutionStatus status : ResolutionStatus.values()) {
            byStatus.put(status, 0);
        }
        int reopens = 0;
        Instant firstResolved = null;
        for (FailureRecord member : members) {
            byStatus.merge(member.resolution(), 1, Integer::sum);
            reopens += member.reopenCount();
            if (member.resolvedAt() != null && (firstResolved == null || member.resolvedAt().isBefore(firstResolved))) {
                firstResolved = member.resolvedAt();
            }
        }
        Instant resolvedAt = firstResolved;
        int recurrences = resolvedAt == null ? 0 : (int) members.stream()
                .filter(m -> m.startTime() != null && m.startTime().isAfter(resolvedAt)).count();
        return new PatternResolution(byStatus, members.size() - byStatus.get(ResolutionStatus.RESOLVED), reopens, recurrences);
    }

    private static Instant lastStart(List<FailureRecord> members) {
        return members.stream().map(FailureRecord::startTime).filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(Instant.MIN);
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
