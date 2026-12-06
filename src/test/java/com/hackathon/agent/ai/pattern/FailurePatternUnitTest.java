package com.hackathon.agent.ai.pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.ai.investigate.model.AgentReport.Team;
import com.hackathon.agent.ai.pattern.agent.PatternAnswerParser;
import com.hackathon.agent.ai.pattern.agent.PatternAnswerParser.InvalidAnswerException;
import com.hackathon.agent.ai.pattern.agent.PatternAnswerParser.PatternAnswer;
import com.hackathon.agent.ai.pattern.agent.PatternAnswerParser.ProposedPattern;
import com.hackathon.agent.ai.pattern.agent.PatternPromptBuilder;
import com.hackathon.agent.ai.pattern.agent.PatternPromptBuilder.StepView;
import com.hackathon.agent.ai.pattern.agent.PatternReportBuilder;
import com.hackathon.agent.ai.pattern.data.FailureGrouping;
import com.hackathon.agent.ai.pattern.data.FailureGrouping.Group;
import com.hackathon.agent.ai.pattern.data.FailureHistoryRepository.FailureHistory;
import com.hackathon.agent.ai.pattern.data.FailureRecord;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport.Pattern;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport.PatternResolution;
import com.hackathon.agent.ai.pattern.model.FailurePatternReport.Statistics;
import com.hackathon.agent.ai.pattern.model.PatternModel.PatternConfidence;
import com.hackathon.agent.ai.pattern.model.PatternModel.StepStatus;
import com.hackathon.agent.ai.pattern.tool.PatternDataTools;
import com.hackathon.agent.ai.pattern.tool.PatternDataset;
import com.hackathon.agent.config.ai.AiRequest;
import com.hackathon.agent.resolution.model.ResolutionStatus;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;

/** Grouping, prompts, agent tools, answer parsing and report validation without Spring or a database. */
class FailurePatternUnitTest {

    static final Instant T = Instant.parse("2026-11-20T10:00:00Z");

    final LogSanitizer sanitizer = new LogSanitizer();
    final FailureGrouping grouping = new FailureGrouping(sanitizer);
    final PatternReportBuilder builder = new PatternReportBuilder(sanitizer);

    static FailureRecord failure(long id, String task, String pipelineRun, String message, String category, String rootCause,
                                 ResolutionStatus resolution, Instant resolvedAt, int hoursAfterT) {
        return new FailureRecord(id, pipelineRun + "-" + task, task, "ci", "build", "uid-" + pipelineRun, pipelineRun, id * 10,
                T.plusSeconds(hoursAfterT * 3_600L), "Failed", message, resolution, resolvedAt, 0, category, rootCause,
                null, null, null, null, null, null);
    }

    static FailureRecord failure(long id, String task, String pipelineRun, String message, int hoursAfterT) {
        return failure(id, task, pipelineRun, message, null, null, ResolutionStatus.OPEN, null, hoursAfterT);
    }

    // ---------------------------------------------------------------- grouping

    @Test
    void runNamesIdsHashesAndNumbersDoNotSeparateOneProblem() {
        List<Group> groups = grouping.group(List.of(
                failure(1, "push", "build-a1b2c", "push to registry.local/app@sha256:9f86d081884c7d65 failed after 30s in build-a1b2c", 1),
                failure(2, "push", "build-x9y8z", "push to registry.local/app@sha256:1b4f0e9851971998 failed after 45s in build-x9y8z", 2),
                failure(3, "push", "build-q1w2e", "pod build-q1w2e-push-pod-k8s7d: push to registry.local/app@sha256:aa11bb22cc33dd44"
                        + " failed after 12s in build-q1w2e", 3)));

        assertThat(groups.getFirst().members()).hasSize(2);
        assertThat(groups.getFirst().signature()).isEqualTo("push to registry.local/app@sha<n>:<hex> failed after <n>s in <run>");
        assertThat(groups).hasSize(2);
    }

    @Test
    void differentTasksOrCategoriesAreDifferentGroupsLargestAndNewestFirst() {
        List<Group> groups = grouping.group(List.of(
                failure(1, "test", "r1", "exit 1", "TEST_FAILURE", null, ResolutionStatus.OPEN, null, 1),
                failure(2, "lint", "r2", "exit 1", 5),
                failure(3, "test", "r3", "exit 1", "TEST_FAILURE", null, ResolutionStatus.OPEN, null, 2),
                failure(4, "test", "r4", "exit 1", "TIMEOUT", null, ResolutionStatus.OPEN, null, 3)));

        assertThat(groups).extracting(Group::id).containsExactly("G1", "G2", "G3");
        assertThat(groups).extracting(Group::taskName).containsExactly("test", "lint", "test");
        assertThat(groups.getFirst().members()).hasSize(2);
        assertThat(groups.get(2).category()).isEqualTo("TIMEOUT");
    }

    @Test
    void theSameStepMessageWithDifferentRootCausesIsNotOneGroup() {
        String message = "\"step-test\" exited with code 1";
        List<Group> groups = grouping.group(List.of(
                failure(1, "unit-test", "r1", message, "TEST_FAILURE", "ApiControllerTest.returnsRuns fails: expected 200 but was 500",
                        ResolutionStatus.OPEN, null, 1),
                failure(2, "unit-test", "r2", message, "TEST_FAILURE",
                        "KubernetesEvidenceClientTest cannot connect: java.net.ConnectException: Connection refused",
                        ResolutionStatus.OPEN, null, 2),
                failure(3, "unit-test", "r3", message, "TEST_FAILURE", "Assertion in ApiControllerTest: status 500 instead of 200",
                        ResolutionStatus.OPEN, null, 3),
                failure(4, "unit-test", "r4", message, 4),
                failure(5, "unit-test", "r5", message, 5)));

        assertThat(groups).hasSize(3);
        Group api = groups.stream().filter(g -> g.category().equals("TEST_FAILURE") && g.members().size() == 2).findFirst().orElseThrow();
        assertThat(api.members()).extracting(FailureRecord::taskRunId).containsExactlyInAnyOrder(1L, 3L);
        assertThat(api.basis()).contains("AI root causes all name ApiControllerTest");
        assertThat(groups).filteredOn(g -> g.members().size() == 2 && g.category().equals("UNANALYSED")).singleElement()
                .satisfies(g -> assertThat(g.basis()).contains("no AI root cause available"));
        assertThat(groups).filteredOn(g -> g.members().size() == 1).singleElement()
                .satisfies(g -> assertThat(g.members().getFirst().taskRunId()).isEqualTo(2L));
    }

    @Test
    void rootCausesMatchByNamedCodeOrByWording() {
        assertThat(FailureGrouping.similarRootCause("OrderServiceTest fails on rounding", "Rounding bug breaks OrderServiceTest")).isTrue();
        // A shared generic exception does not make different test classes one problem.
        assertThat(FailureGrouping.similarRootCause("NullPointerException in ApiControllerTest", "NullPointerException in OrderServiceTest")).isFalse();
        assertThat(FailureGrouping.similarRootCause("NullPointerException in ApiControllerTest", "NullPointerException somewhere")).isFalse();
        assertThat(FailureGrouping.similarRootCause("registry credentials missing for image push",
                "image push denied: registry credentials missing")).isTrue();
        assertThat(FailureGrouping.similarRootCause("registry credentials missing for image push", "disk quota exceeded on node")).isFalse();
    }

    @Test
    void secretsNeverReachTheSignature() {
        Group group = grouping.group(List.of(failure(1, "deploy", "r1", "login failed: password=hunter2secret", 1))).getFirst();

        assertThat(group.signature()).doesNotContain("hunter2secret").contains("[redacted");
    }

    @Test
    void failuresAfterAResolutionAreRecurrences() {
        Instant resolved = T.plusSeconds(2 * 3_600);
        PatternResolution resolution = FailureGrouping.resolution(List.of(
                failure(1, "t", "r1", "m", null, null, ResolutionStatus.RESOLVED, resolved, 1),
                failure(2, "t", "r2", "m", null, null, ResolutionStatus.INVESTIGATING, null, 3),
                failure(3, "t", "r3", "m", null, null, ResolutionStatus.OPEN, null, 4)));

        assertThat(resolution.byStatus()).containsEntry(ResolutionStatus.RESOLVED, 1).containsEntry(ResolutionStatus.OPEN, 1)
                .containsEntry(ResolutionStatus.INVESTIGATING, 1).containsEntry(ResolutionStatus.REOPENED, 0);
        assertThat(resolution.unresolved()).isEqualTo(2);
        assertThat(resolution.recurrencesAfterResolution()).isEqualTo(2);
    }

    // ---------------------------------------------------------------- parsing

    @Test
    void theAnswerMayBeWrappedInACodeFenceAndMissingFieldsAreEmpty() {
        PatternAnswer answer = new PatternAnswerParser().parse("```json\n{\"patterns\": [{\"groupIds\": [\"G1\"]}, 3]}\n```");

        assertThat(answer.summary()).isNull();
        assertThat(answer.patterns()).hasSize(1);
        assertThat(answer.patterns().getFirst().title()).isNull();
        assertThat(answer.evidenceGaps()).isEmpty();
    }

    @Test
    void anAnswerThatIsNoJsonObjectIsInvalid() {
        PatternAnswerParser parser = new PatternAnswerParser();
        assertThatThrownBy(() -> parser.parse("The tests are flaky.")).isInstanceOf(InvalidAnswerException.class);
        assertThatThrownBy(() -> parser.parse("[1, 2]")).isInstanceOf(InvalidAnswerException.class);
        assertThat(PatternAnswerParser.schema()).containsKeys("type", "properties", "required");
    }

    // ---------------------------------------------------------------- prompt

    @Test
    void theAgentPromptHoldsOnlyTheScopeAndTheReportPromptShrinksOldestResultsFirst() {
        List<FailureRecord> records = List.of(failure(1, "test", "r1", "assert failed", 1), failure(2, "test", "r2", "assert failed", 2));
        Statistics statistics = statistics(records, grouping.group(records));
        PatternPromptBuilder prompts = new PatternPromptBuilder(sanitizer);

        String first = prompts.agentPrompt(statistics, 7);
        assertThat(first).contains("Namespace: ci", "at most 7 tools").doesNotContain("assert failed", "G1");

        List<StepView> steps = new ArrayList<>();
        IntStream.rangeClosed(1, 8).forEach(i -> steps.add(new StepView(i, "get_failure_group_details", Map.of("groupId", "G" + i),
                StepStatus.SUCCEEDED, "{\"result\":\"" + i + "x".repeat(4000) + "\"}", null)));
        steps.add(new StepView(9, null, Map.of(), StepStatus.REJECTED, null, "Unknown tool 'x'"));
        AiRequest request = prompts.report(statistics, List.of("G1", "G2"), steps, 20_000);

        assertThat(request.systemPrompt().length() + request.userPrompt().length()).isLessThanOrEqualTo(20_000);
        assertThat(request.userPrompt()).contains("may cite: G1, G2", "[step 1] get_failure_group_details (groupId=G1)",
                "[step 9] unknown tool -> REJECTED: Unknown tool", "...[shortened]");
        // The newest result is kept whole.
        assertThat(request.userPrompt()).contains("8" + "x".repeat(4000));
        assertThat(request.responseSchema()).isEqualTo(PatternAnswerParser.schema());
    }

    // ---------------------------------------------------------------- tools

    @Test
    void theToolsReturnTheBackendsFiguresOfTheSnapshotAndRecordWhatTheAgentSaw() {
        List<FailureRecord> records = List.of(
                failure(1, "test", "r1", "assert failed", "TEST_FAILURE", "OrderTest.total fails", ResolutionStatus.RESOLVED, T.plusSeconds(5_400), 1),
                failure(2, "test", "r2", "assert failed", "TEST_FAILURE", "OrderTest.total fails", ResolutionStatus.OPEN, null, 2),
                failure(3, "push", "r3", "denied", "PERMISSION_DENIED", "OrderTest cannot push", ResolutionStatus.OPEN, null, 3));
        List<Group> groups = grouping.group(records);
        PatternDataset dataset = new PatternDataset(statistics(records, groups), groups, 0, List.of());
        ToolContext context = new ToolContext(Map.of(PatternDataset.KEY, dataset));
        PatternDataTools tools = new PatternDataTools(sanitizer);

        Map<String, Object> statistics = tools.getFailureStatistics(context);
        assertThat(statistics).containsEntry("failedTaskRuns", 3L).containsEntry("failureGroups", 2).containsEntry("recurringGroups", 1L);
        assertThat(dataset.seen()).isEmpty();

        Map<String, Object> recurring = tools.getFailureGroups(null, null, null, null, null, null, context);
        assertThat(recurring).containsEntry("matchingGroups", 1);
        assertThat(dataset.seen()).containsExactly("G1");

        Map<String, Object> details = tools.getFailureGroupDetails("G1", context);
        assertThat(details).containsEntry("occurrences", 2).containsEntry("recurrencesAfterResolution", 1);
        assertThat(details.get("aiRootCauses")).isEqualTo(List.of("OrderTest.total fails"));

        Map<String, Object> compared = tools.compareFailureGroups(List.of("G1", "G2"), context);
        assertThat(compared.get("together")).asString().contains("occurrences=3");
        assertThat(compared.get("pairs")).asString().contains("sameTask=false", "sharedCodeIdentifiers=[OrderTest]");
        assertThat(dataset.seen()).containsExactlyInAnyOrder("G1", "G2");

        assertThatThrownBy(() -> tools.getFailureGroupDetails("G9", context)).hasMessageContaining("groups are G1 to G2");
        assertThatThrownBy(() -> tools.getFailureStatistics(new ToolContext(Map.of()))).isInstanceOf(IllegalStateException.class);
    }

    // ---------------------------------------------------------------- report

    @Test
    void onlyPatternsOfKnownGroupsWithAtLeastTwoFailuresAreKept() {
        List<FailureRecord> records = List.of(
                failure(1, "test", "r1", "assert failed", "TEST_FAILURE", "OrderTest fails", ResolutionStatus.OPEN, null, 1),
                failure(2, "test", "r2", "assert failed", "TEST_FAILURE", "OrderTest fails", ResolutionStatus.OPEN, null, 2),
                failure(3, "test", "r3", "assert failed", "TEST_FAILURE", "OrderTest fails", ResolutionStatus.OPEN, null, 3),
                failure(4, "lint", "r4", "style", 4),
                failure(5, "push", "r5", "denied", 5));
        List<Group> groups = grouping.group(records);
        Statistics statistics = statistics(records, groups);
        String lint = id(groups, "lint");
        String push = id(groups, "push");

        FailurePatternReport report = builder.build(new PatternAnswer("Summary", List.of(
                proposed(List.of("G1"), "HIGH", "DEVELOPER", List.of("Fix OrderTest", "rm -rf /workspace")),
                proposed(List.of(lint), "HIGH", "DEVELOPER", List.of()),
                proposed(List.of("G1", "G42"), "HIGH", "DEVELOPER", List.of()),
                proposed(List.of(lint, push), "HIGH", "SOMEONE", List.of())), List.of()), statistics, groups,
                groups.stream().map(Group::id).collect(Collectors.toSet()), List.of());

        assertThat(report.patterns()).hasSize(2);
        Pattern tests = report.patterns().getFirst();
        assertThat(tests.occurrences()).isEqualTo(3);
        assertThat(tests.percentage()).isEqualByComparingTo("60.0");
        assertThat(tests.confidence()).isEqualTo(PatternConfidence.HIGH);
        assertThat(tests.preventiveActions()).containsExactly("Fix OrderTest");
        assertThat(tests.firstOccurrence()).isEqualTo(T.plusSeconds(3_600));
        assertThat(tests.lastOccurrence()).isEqualTo(T.plusSeconds(3 * 3_600));

        // Two unanalysed, unrelated one-offs combined: kept, but with low confidence and an unknown team.
        Pattern combined = report.patterns().get(1);
        assertThat(combined.occurrences()).isEqualTo(2);
        assertThat(combined.confidence()).isEqualTo(PatternConfidence.LOW);
        assertThat(combined.confidenceReason()).contains("no AI failure analysis");
        assertThat(combined.responsibleTeam()).isEqualTo(Team.UNKNOWN);
        assertThat(combined.failureCategory()).isEqualTo("UNKNOWN");

        assertThat(report.limitations()).anyMatch(l -> l.contains("single failure"))
                .anyMatch(l -> l.contains("destructive"));
    }

    @Test
    void groupsThatWereNotInThePromptCannotBeUsed() {
        List<FailureRecord> records = List.of(failure(1, "t", "r1", "m", 1), failure(2, "t", "r2", "m", 2));
        List<Group> groups = grouping.group(records);

        FailurePatternReport report = builder.build(new PatternAnswer(null, List.of(proposed(List.of("G1"), "LOW", "DEVELOPER", List.of())),
                List.of()), statistics(records, groups), groups, Set.of(), List.of());

        assertThat(report.patterns()).isEmpty();
        assertThat(report.summary()).isEqualTo("No recurring failure pattern was identified in this period.");
        assertThat(report.limitations()).anyMatch(l -> l.contains("No recurring pattern is supported"));
    }

    private Statistics statistics(List<FailureRecord> records, List<Group> groups) {
        return builder.statistics(T, T.plusSeconds(86_400), "ci", null, new FailureHistory(5, 5, 10, records.size(), records, List.of()),
                groups.size());
    }

    private static String id(List<Group> groups, String task) {
        return groups.stream().filter(g -> g.taskName().equals(task)).findFirst().orElseThrow().id();
    }

    private static ProposedPattern proposed(List<String> ids, String confidence, String team, List<String> actions) {
        return new ProposedPattern(ids, "Title", "Description", null, "Cause", List.of("evidence"), team, "Reason", actions, confidence,
                null, null);
    }
}
