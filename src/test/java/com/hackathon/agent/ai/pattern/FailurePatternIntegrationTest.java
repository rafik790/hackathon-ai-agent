package com.hackathon.agent.ai.pattern;

import com.hackathon.agent.support.AiFixtures;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.hackathon.agent.config.ai.AiClient;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import com.hackathon.agent.config.ai.AiProviderException;
import com.hackathon.agent.config.ai.AiRequest;
import com.hackathon.agent.config.ai.AiResponse;
import com.hackathon.agent.config.ai.AiUsage;
import com.hackathon.agent.entity.PipelineRunEntity;
import com.hackathon.agent.entity.TaskRunEntity;
import com.hackathon.agent.enums.ExecutionStatus;
import com.hackathon.agent.kubernetes.TektonResourceClient;
import com.hackathon.agent.ai.pattern.repository.FailurePatternAnalysisRepository;
import com.hackathon.agent.ai.pattern.service.FailurePatternWorker;
import com.hackathon.agent.repository.PipelineRunRepository;
import com.hackathon.agent.repository.TaskRunRepository;
import com.hackathon.agent.support.TestEntities;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Pattern analyses through the full application context and the V7 and V10 schema. The LLM is mocked; no cluster, provider
 * or network is needed. Runs on H2 unless AGENT_TEST_DB_URL points to another database.
 */
@SpringBootTest(properties = {
        "ai.enabled=true", "ai.provider=mock", "ai.analysis.initial-delay-ms=86400000", "ai.analysis.daily-limit=" + FailurePatternIntegrationTest.DAILY_LIMIT,
        "agent.patterns.enabled=true", "agent.patterns.max-tool-calls=6",
        // The worker is started but must not interfere; tests process analyses themselves.
        "agent.patterns.poll-interval-ms=86400000",
        "spring.datasource.url=${AGENT_TEST_DB_URL:jdbc:h2:mem:patterns;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;"
                + "DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1}",
        "spring.datasource.username=${AGENT_TEST_DB_USER:sa}"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FailurePatternIntegrationTest {

    static final int DAILY_LIMIT = 30;
    static final Instant NOW = Instant.parse("2026-11-28T12:00:00Z");
    static final String ANSWER = """
            {"summary": "Two recurring patterns: a failing unit test and a missing deploy permission.",
             "patterns": [
              {"groupIds": ["G1"], "title": "OrderServiceTest fails repeatedly", "description": "The unit-test task fails in most builds.",
               "failureCategory": "TEST_FAILURE", "commonRootCause": "OrderServiceTest.calculatesTotal expects 42 but gets 41.",
               "evidence": ["3 failures with the same assertion"], "responsibleTeam": "DEVELOPER", "teamReason": "Application test code",
               "preventiveActions": ["Fix the rounding in OrderService.calculateTotal", "kubectl delete pod --all -n ci"], "confidence": "HIGH"},
              {"groupIds": ["G2", "G4", "G2"], "title": "Pipeline service account may not create deployments",
               "description": "deploy and rollout are forbidden.", "failureCategory": "PERMISSION_DENIED",
               "commonRootCause": "The pipeline service account lacks create on deployments.", "evidence": ["forbidden"],
               "responsibleTeam": "DEVOPS_PLATFORM", "teamReason": "RBAC", "preventiveActions": ["Grant create on deployments in ci"],
               "confidence": "HIGH"},
              {"groupIds": ["G3"], "title": "Lint failed once", "confidence": "LOW"},
              {"groupIds": ["G99"], "title": "Invented pattern", "confidence": "HIGH"}
             ],
             "evidenceGaps": ["No logs of the deploy task were collected"]}
            """;

    @MockitoBean
    AiClient provider;
    @MockitoBean
    TektonResourceClient phase1Client;
    @MockitoBean
    Clock clock;

    @Autowired
    MockMvc mvc;
    @Autowired
    FailurePatternWorker worker;
    @Autowired
    FailurePatternAnalysisRepository analyses;
    @Autowired
    PipelineRunRepository pipelineRuns;
    @Autowired
    TaskRunRepository taskRuns;
    @Autowired
    JdbcTemplate jdbc;

    Instant now = NOW;
    /** Script of the model: {@link Turn}s with tool calls, report JSON strings, exceptions to throw. */
    final Deque<Object> answers = new ArrayDeque<>();
    /** The report requests. */
    final List<AiRequest> requests = new ArrayList<>();
    /** The conversation of each tool turn, as text. */
    final List<String> conversations = new ArrayList<>();

    /** A model turn that calls one tool. */
    record Turn(String text, ToolCall call) {
    }
    final List<TaskRunEntity> unitTests = new ArrayList<>();
    final List<PipelineRunEntity> runs = new ArrayList<>();

    @BeforeEach
    void setUp() {
        cleanUp();
        when(clock.instant()).thenAnswer(call -> now);
        when(provider.name()).thenReturn("test-provider");
        when(provider.model()).thenReturn("test-model");
        when(provider.consumesQuota()).thenReturn(true);
        when(provider.converse(any(), any(), any(), anyBoolean(), anyBoolean())).thenAnswer(call -> {
            List<Message> messages = call.getArgument(1);
            conversations.add(messages.stream().map(m -> m instanceof ToolResponseMessage r
                    ? r.getResponses().stream().map(ToolResponseMessage.ToolResponse::responseData).collect(Collectors.joining("\n"))
                    : String.valueOf(m.getText())).collect(Collectors.joining("\n")));
            assertThat((Boolean) call.getArgument(4)).as("one tool per turn").isTrue();
            Object next = answers.peek();
            if (next instanceof RuntimeException e) {
                answers.poll();
                throw e;
            }
            if (next instanceof Turn turn) {
                answers.poll();
                return AiFixtures.response(turn.text(), List.of(turn.call()), "test-provider", "test-model", new AiUsage(100, 20));
            }
            // A report (or nothing) is next: the model stops calling tools.
            return AiFixtures.response("I have enough evidence.", "test-provider", "test-model", new AiUsage(100, 20));
        });
        when(provider.generate(any())).thenAnswer(call -> {
            requests.add(call.getArgument(0));
            while (answers.peek() instanceof Turn) {
                answers.poll();
            }
            Object next = answers.isEmpty() ? ANSWER : answers.poll();
            if (next instanceof RuntimeException e) {
                throw e;
            }
            return AiFixtures.response((String) next, "test-provider", "test-model", new AiUsage(1000, 200));
        });
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from failure_pattern_analysis_step");
        jdbc.update("delete from failure_pattern_analysis");
        jdbc.update("delete from resolution_history");
        jdbc.update("delete from resolution_record");
        jdbc.update("delete from ai_invocation");
        jdbc.update("delete from failure_analysis");
        jdbc.update("delete from container_evidence");
        jdbc.update("delete from failure_evidence");
        taskRuns.deleteAll();
        pipelineRuns.deleteAll();
    }

    /** Five failed PipelineRuns in ci within the last 7 days, one succeeded, one too old, one in staging. */
    void history() {
        String unitMessage = "\"step-test\" exited with code 1: 3 tests failed in %s";
        String forbidden = "deployments.apps is forbidden: User \"system:serviceaccount:ci:pipeline\" cannot create resource "
                + "\"deployments\" in namespace \"ci\"";
        for (int i = 1; i <= 5; i++) {
            runs.add(pipelineRuns.save(TestEntities.pipelineRun("p" + i, "ci", "build", ExecutionStatus.FAILED,
                    NOW.minus(Duration.ofDays(new int[] {0, 6, 4, 1, 3, 2}[i])), 60_000L)));
        }
        for (int i = 0; i < 3; i++) {
            PipelineRunEntity run = List.of(runs.get(0), runs.get(1), runs.get(3)).get(i);
            TaskRunEntity task = failed(TestEntities.taskRun("t-unit-" + i, run, "unit-test", ExecutionStatus.FAILED,
                    run.getStartTime().plusSeconds(10), 5_000L), unitMessage.formatted(run.getPipelineRunName()));
            unitTests.add(taskRuns.save(task));
            analysis(task, "TEST_FAILURE", "OrderServiceTest.calculatesTotal expected 42 but was 41");
        }
        TaskRunEntity deploy = taskRuns.save(failed(TestEntities.taskRun("t-deploy", runs.get(2), "deploy", ExecutionStatus.FAILED,
                runs.get(2).getStartTime().plusSeconds(10), 5_000L), forbidden));
        analysis(deploy, "PERMISSION_DENIED", "The service account pipeline may not create deployments");
        taskRuns.save(failed(TestEntities.taskRun("t-rollout", runs.get(4), "rollout", ExecutionStatus.FAILED,
                runs.get(4).getStartTime().plusSeconds(10), 5_000L), forbidden));
        taskRuns.save(failed(TestEntities.taskRun("t-lint", runs.get(4), "lint", ExecutionStatus.FAILED,
                runs.get(4).getStartTime().plusSeconds(70), 5_000L), "lint failed: password=hunter2secret in config"));
        PipelineRunEntity ok = pipelineRuns.save(TestEntities.pipelineRun("p-ok", "ci", "build", ExecutionStatus.SUCCEEDED,
                NOW.minus(Duration.ofDays(1)), 60_000L));
        taskRuns.save(TestEntities.taskRun("t-ok", ok, "unit-test", ExecutionStatus.SUCCEEDED, ok.getStartTime(), 5_000L));

        PipelineRunEntity old = pipelineRuns.save(TestEntities.pipelineRun("p-old", "ci", "build", ExecutionStatus.FAILED,
                NOW.minus(Duration.ofDays(40)), 60_000L));
        taskRuns.save(failed(TestEntities.taskRun("t-old", old, "unit-test", ExecutionStatus.FAILED, old.getStartTime(), 5_000L),
                unitMessage.formatted(old.getPipelineRunName())));
        PipelineRunEntity staging = pipelineRuns.save(TestEntities.pipelineRun("p-stg", "staging", "build", ExecutionStatus.FAILED,
                NOW.minus(Duration.ofDays(2)), 60_000L));
        taskRuns.save(failed(TestEntities.taskRun("t-stg", staging, "unit-test", ExecutionStatus.FAILED, staging.getStartTime(), 5_000L),
                unitMessage.formatted(staging.getPipelineRunName())));

        // The oldest unit-test failure was marked resolved; the next one was resolved and reopened; the last is untracked.
        long first = resolution(unitTests.get(0), "RESOLVED", unitTests.get(0).getStartTime().plusSeconds(3_600));
        history(first, null, "OPEN");
        history(first, "OPEN", "RESOLVED");
        long second = resolution(unitTests.get(1), "REOPENED", null);
        history(second, "RESOLVED", "REOPENED");
    }

    // ---------------------------------------------------------------- starting

    @Test
    void startQueuesAnAnalysisWithoutCallingTheModel() throws Exception {
        start("{\"period\": \"LAST_7_DAYS\"}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.id").isNumber())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.period").value("LAST_7_DAYS"))
                .andExpect(jsonPath("$.from").value("2026-11-21T12:00:00Z"))
                .andExpect(jsonPath("$.to").value("2026-11-28T12:00:00Z"));
        assertThat(analyses.count()).isEqualTo(1);
        verify(provider, never()).generate(any());
    }

    @Test
    void aRepeatedRequestJoinsTheActiveAnalysisAndAnotherPeriodIsRefused() throws Exception {
        long id = idOf(start("{\"period\": \"LAST_30_DAYS\", \"namespace\": \"ci\"}").andExpect(status().isAccepted()));

        start("{\"period\": \"last_30_days\", \"namespace\": \"ci\"}").andExpect(status().isAccepted()).andExpect(jsonPath("$.id").value(id));
        start("{\"period\": \"LAST_90_DAYS\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString("analysis " + id + " is pending")));
        assertThat(analyses.count()).isEqualTo(1);

        worker.processPending();
        start("{\"period\": \"LAST_90_DAYS\"}").andExpect(status().isAccepted()).andExpect(jsonPath("$.id").value(not(id)));
    }

    @Test
    void aCustomPeriodEndingInTheFutureEndsNow() throws Exception {
        start("{\"period\": \"CUSTOM\", \"from\": \"2026-11-01T00:00:00Z\", \"to\": \"2026-11-28T23:59:59Z\"}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.from").value("2026-11-01T00:00:00Z"))
                .andExpect(jsonPath("$.to").value("2026-11-28T12:00:00Z"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{}                                                                                   | period is required",
            "{\"period\": \"LAST_YEAR\"}                                                          | period must be one of",
            "{\"period\": \"CUSTOM\", \"from\": \"2026-11-01T00:00:00Z\"}                         | from and to are required",
            "{\"period\": \"CUSTOM\", \"from\": \"2026-11-10T00:00:00Z\", \"to\": \"2026-11-01T00:00:00Z\"} | from must be before to",
            "{\"period\": \"CUSTOM\", \"from\": \"2026-12-01T00:00:00Z\", \"to\": \"2026-12-02T00:00:00Z\"} | from must be in the past",
            "{\"period\": \"CUSTOM\", \"from\": \"2026-01-01T00:00:00Z\", \"to\": \"2026-11-01T00:00:00Z\"} | at most 93 days",
            "{\"period\": \"LAST_7_DAYS\", \"from\": \"2026-11-01T00:00:00Z\"}                    | only allowed for a CUSTOM period",
            "{\"period\": \"LAST_7_DAYS\", \"namespace\": \"kube-system\"}                        | namespace kube-system is not monitored",
            "{\"period\": \"LAST_7_DAYS\", \"pipelineName\": \"Bad_Name\"}                        | pipelineName must be a Kubernetes object name",
            "{\"period\": \"CUSTOM\", \"from\": \"yesterday\", \"to\": \"2026-11-02T00:00:00Z\"}  | "})
    void invalidRequestsAreRejected(String body, String message) throws Exception {
        ResultActions result = start(body).andExpect(status().isBadRequest());
        if (message != null) {
            result.andExpect(jsonPath("$.message").value(containsString(message.trim())));
        }
        assertThat(analyses.count()).isZero();
    }

    @Test
    void anExhaustedQuotaIsReportedBeforeAnythingIsQueued() throws Exception {
        jdbc.update("delete from ai_quota where provider = 'test-provider'");
        jdbc.update("insert into ai_quota (provider, created_at) values ('test-provider', ?)", Timestamp.from(NOW));
        for (int i = 0; i < DAILY_LIMIT; i++) {
            jdbc.update("insert into ai_invocation (provider, invoked_at) values ('test-provider', ?)", Timestamp.from(NOW.minusSeconds(60)));
        }
        start("{\"period\": \"LAST_7_DAYS\"}").andExpect(status().isTooManyRequests());
        assertThat(analyses.count()).isZero();
        jdbc.update("delete from ai_invocation");
        jdbc.update("delete from ai_quota");
    }

    // ---------------------------------------------------------------- running

    @Test
    void theReportCombinesTheModelsJudgementWithFiguresComputedFromTheDatabase() throws Exception {
        history();
        long resolutionRows = count("resolution_record") + count("resolution_history");
        // The agent explores: statistics, every group, the details of the largest, then whether two groups are one problem.
        answers.add(tool("get_failure_statistics", Map.of()));
        answers.add(tool("get_failure_groups", Map.of("minOccurrences", 1)));
        answers.add(tool("get_failure_group_details", Map.of("groupId", "G1")));
        answers.add(tool("compare_failure_groups", Map.of("groupIds", List.of("G2", "G4"))));
        long id = idOf(start("{\"period\": \"LAST_7_DAYS\", \"namespace\": \"ci\"}"));

        worker.processPending();

        String p = "$.report.patterns[%d].";
        read(id).andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.failedTaskRuns").value(6))
                .andExpect(jsonPath("$.patternCount").value(2))
                .andExpect(jsonPath("$.provider").value("test-provider"))
                // Five tool turns (four calls, then stop) and the report.
                .andExpect(jsonPath("$.inputTokens").value(5 * 100 + 1000))
                .andExpect(jsonPath("$.stepCount").value(5))
                .andExpect(jsonPath("$.toolCallCount").value(4))
                .andExpect(jsonPath("$.summary").value(containsString("Two recurring patterns")))
                .andExpect(jsonPath("$.report.aiAnalysed").value(true))
                .andExpect(jsonPath("$.report.statistics.totalPipelineRuns").value(6))
                .andExpect(jsonPath("$.report.statistics.failedPipelineRuns").value(5))
                .andExpect(jsonPath("$.report.statistics.totalTaskRuns").value(7))
                .andExpect(jsonPath("$.report.statistics.failedTaskRuns").value(6))
                .andExpect(jsonPath("$.report.statistics.taskRunsWithAiAnalysis").value(4))
                .andExpect(jsonPath("$.report.statistics.failuresByCategory.TEST_FAILURE").value(3))
                .andExpect(jsonPath("$.report.statistics.failuresByCategory.UNANALYSED").value(2))
                .andExpect(jsonPath("$.report.statistics.failuresByResolution.OPEN").value(4))
                .andExpect(jsonPath("$.report.statistics.reopenedTaskRuns").value(1))
                // The unit tests: three failures, one signature although every message names its own run.
                .andExpect(jsonPath(p.formatted(0) + "title").value("OrderServiceTest fails repeatedly"))
                .andExpect(jsonPath(p.formatted(0) + "failureCategory").value("TEST_FAILURE"))
                .andExpect(jsonPath(p.formatted(0) + "occurrences").value(3))
                .andExpect(jsonPath(p.formatted(0) + "percentage").value(50.0))
                .andExpect(jsonPath(p.formatted(0) + "firstOccurrence").value(unitTests.get(0).getStartTime().toString()))
                .andExpect(jsonPath(p.formatted(0) + "lastOccurrence").value(unitTests.get(2).getStartTime().toString()))
                .andExpect(jsonPath(p.formatted(0) + "affectedPipelineRunCount").value(3))
                .andExpect(jsonPath(p.formatted(0) + "affectedPipelineRuns[0].id").value(runs.get(3).getId()))
                .andExpect(jsonPath(p.formatted(0) + "affectedTaskRuns[0].id").value(unitTests.get(2).getId()))
                .andExpect(jsonPath(p.formatted(0) + "responsibleTeam").value("DEVELOPER"))
                .andExpect(jsonPath(p.formatted(0) + "confidence").value("HIGH"))
                .andExpect(jsonPath(p.formatted(0) + "resolution.byStatus.RESOLVED").value(1))
                .andExpect(jsonPath(p.formatted(0) + "resolution.byStatus.REOPENED").value(1))
                .andExpect(jsonPath(p.formatted(0) + "resolution.byStatus.OPEN").value(1))
                .andExpect(jsonPath(p.formatted(0) + "resolution.unresolved").value(2))
                .andExpect(jsonPath(p.formatted(0) + "resolution.reopenCount").value(1))
                .andExpect(jsonPath(p.formatted(0) + "resolution.recurrencesAfterResolution").value(2))
                // The destructive recommendation was removed.
                .andExpect(jsonPath(p.formatted(0) + "preventiveActions", hasSize(1)))
                // The permission problem: two tasks combined by the model; confidence lowered for two failures.
                .andExpect(jsonPath(p.formatted(1) + "occurrences").value(2))
                .andExpect(jsonPath(p.formatted(1) + "percentage").value(33.3))
                .andExpect(jsonPath(p.formatted(1) + "taskNames", hasSize(2)))
                .andExpect(jsonPath(p.formatted(1) + "signatureGroupIds", hasSize(2)))
                .andExpect(jsonPath(p.formatted(1) + "responsibleTeam").value("DEVOPS_PLATFORM"))
                .andExpect(jsonPath(p.formatted(1) + "confidence").value("MEDIUM"))
                .andExpect(jsonPath(p.formatted(1) + "confidenceReason").value(containsString("only 2 failures")))
                .andExpect(jsonPath("$.report.signatureGroups", hasSize(1)))
                .andExpect(jsonPath("$.report.signatureGroups[0].occurrences").value(3))
                .andExpect(jsonPath("$.report.signatureGroups[0].groupingBasis").value(containsString("AI root causes all name OrderServiceTest")))
                .andExpect(jsonPath(p.formatted(0) + "groupingEvidence[0]").value(containsString("Grouped because")))
                .andExpect(jsonPath(p.formatted(1) + "groupingEvidence", hasSize(2)))
                .andExpect(jsonPath("$.report.evidenceGaps[0]").value(containsString("deploy task")))
                .andExpect(jsonPath("$.report.limitations", hasItem(containsString("referred to no known failure group"))))
                .andExpect(jsonPath("$.report.limitations", hasItem(containsString("had a single failure"))))
                .andExpect(jsonPath("$.report.limitations", hasItem(containsString("destructive"))))
                .andExpect(jsonPath("$.report.limitations", hasItem(containsString("2 of 6 failed TaskRuns have no AI failure analysis"))));

        // Every step is persisted: the tools the agent chose, with their sanitized results, then the report.
        mvc.perform(get("/api/v1/failure-pattern-analyses/{id}/steps", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(5)))
                .andExpect(jsonPath("$[0].toolName").value("get_failure_statistics"))
                .andExpect(jsonPath("$[0].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$[0].reasoning").value("Next I call get_failure_statistics"))
                .andExpect(jsonPath("$[0].resultSummary").value(containsString("\"failedTaskRuns\":6")))
                .andExpect(jsonPath("$[2].arguments.groupId").value("G1"))
                .andExpect(jsonPath("$[3].resultSummary").value(containsString("\"sameCategory\":false")))
                .andExpect(jsonPath("$[4].action").value("FINAL_REPORT"))
                .andExpect(jsonPath("$[4].status").value("COMPLETED"));
        // The first question holds only the scope; the data came from the tools.
        assertThat(conversations.getFirst()).contains("Namespace: ci").doesNotContain("OrderServiceTest", "G1");
        // One report request, built from the tool results, without secrets or data outside the period or namespace.
        assertThat(requests).hasSize(1);
        String prompt = requests.getFirst().userPrompt();
        assertThat(prompt).contains("may cite: G1, G2, G3, G4", "[step 1] get_failure_statistics", "OrderServiceTest", "\"groupedBecause\":")
                .doesNotContain("hunter2secret", "p-old", "p-stg", "staging");
        assertThat(String.join("\n", conversations)).doesNotContain("hunter2secret", "p-old", "p-stg");
        assertThat(count("ai_invocation")).isEqualTo(6);
        // Read-only: no resolution was created or changed.
        assertThat(count("resolution_record") + count("resolution_history")).isEqualTo(resolutionRows);
        assertThat(jdbc.queryForObject("select status from resolution_record where task_run_id = ?", String.class,
                unitTests.get(1).getId())).isEqualTo("REOPENED");
    }

    @Test
    void anEmptyPeriodCompletesWithoutAskingTheModel() throws Exception {
        long id = idOf(start("{\"period\": \"LAST_7_DAYS\"}"));

        worker.processPending();

        read(id).andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.patternCount").value(0))
                .andExpect(jsonPath("$.report.aiAnalysed").value(false))
                .andExpect(jsonPath("$.report.statistics.failedTaskRuns").value(0))
                .andExpect(jsonPath("$.summary").value("No PipelineRun or TaskRun failed in this period."));
        verify(provider, never()).generate(any());
        verify(provider, never()).converse(any(), any(), any(), anyBoolean(), anyBoolean());
    }

    @Test
    void aFailedModelRequestKeepsTheStatisticsAndTheGroups() throws Exception {
        history();
        answers.add(new AiProviderException(AiProviderException.Category.UNAVAILABLE, "overloaded", null));
        long id = idOf(start("{\"period\": \"LAST_7_DAYS\", \"namespace\": \"ci\"}"));

        worker.processPending();

        read(id).andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.errorMessage").value("The LLM request failed: UNAVAILABLE: overloaded"))
                .andExpect(jsonPath("$.report.aiAnalysed").value(false))
                .andExpect(jsonPath("$.report.patterns", hasSize(0)))
                .andExpect(jsonPath("$.report.statistics.failedTaskRuns").value(6))
                .andExpect(jsonPath("$.report.signatureGroups[0].occurrences").value(3));
        // The slot is free again.
        start("{\"period\": \"LAST_7_DAYS\"}").andExpect(status().isAccepted()).andExpect(jsonPath("$.id").value(not(id)));
    }

    @Test
    void anUnreadableAnswerFailsTheAnalysisGracefully() throws Exception {
        history();
        // Asked twice; neither answer is a JSON object.
        answers.add("I think the tests are flaky.");
        answers.add("Still no JSON.");
        long id = idOf(start("{\"period\": \"LAST_7_DAYS\"}"));

        worker.processPending();

        read(id).andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.errorMessage").value(containsString("could not be used")))
                .andExpect(jsonPath("$.report.statistics.failedTaskRuns").value(7))
                .andExpect(jsonPath("$.stepCount").value(2));
        mvc.perform(get("/api/v1/failure-pattern-analyses/{id}/steps", id))
                .andExpect(jsonPath("$[*].action", org.hamcrest.Matchers.contains("INVALID", "INVALID")));
    }

    @Test
    void theAgentCanStopEarlyAndOnlyExaminedGroupsReachTheReport() throws Exception {
        history();
        // Only the details of the unit tests; the answer also cites G2 and G4, which the agent never saw.
        answers.add(tool("get_failure_group_details", Map.of("groupId", "G1")));
        long id = idOf(start("{\"period\": \"LAST_7_DAYS\", \"namespace\": \"ci\"}"));

        worker.processPending();

        read(id).andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.toolCallCount").value(1))
                .andExpect(jsonPath("$.patternCount").value(1))
                .andExpect(jsonPath("$.report.patterns[0].title").value("OrderServiceTest fails repeatedly"))
                // G1 is the only recurring group, and it was examined.
                .andExpect(jsonPath("$.report.limitations", not(hasItem(containsString("recurring failure groups")))))
                .andExpect(jsonPath("$.report.limitations", hasItem(containsString("referred to no known failure group"))));
    }

    @Test
    void refusedToolCallsAreRecordedAndTheBudgetForcesTheReport() throws Exception {
        history();
        // Not approved for this agent, invalid arguments, a repetition, then more calls than the budget of 6 allows.
        answers.add(tool("get_taskrun_logs", Map.of("taskRunName", "t-deploy", "namespace", "ci")));
        answers.add(tool("get_failure_groups", Map.of("namespace", "staging")));
        answers.add(tool("get_failure_group_details", Map.of("groupId", "G1")));
        answers.add(tool("get_failure_group_details", Map.of("groupId", "G1")));
        for (int i = 2; i <= 4; i++) {
            answers.add(tool("get_failure_group_details", Map.of("groupId", "G" + i)));
        }
        for (int i = 0; i < 6; i++) {
            answers.add(tool("get_failure_groups", Map.of("offset", i)));
        }
        long id = idOf(start("{\"period\": \"LAST_7_DAYS\", \"namespace\": \"ci\"}"));

        worker.processPending();

        read(id).andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.toolCallCount").value(6));
        mvc.perform(get("/api/v1/failure-pattern-analyses/{id}/steps", id))
                .andExpect(jsonPath("$[0].toolName").value(nullValue()))
                .andExpect(jsonPath("$[0].status").value("REJECTED"))
                .andExpect(jsonPath("$[0].errorMessage").value(containsString("Unknown tool 'get_taskrun_logs'")))
                .andExpect(jsonPath("$[1].errorMessage").value(containsString("unknown argument 'namespace'")))
                .andExpect(jsonPath("$[2].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$[3].errorMessage").value(containsString("already called")))
                .andExpect(jsonPath("$[-1].action").value("FINAL_REPORT"));
        // The report was forced once the budget was used: no tool turn after the sixth executed call.
        assertThat(conversations).hasSize(9);
        assertThat(requests).hasSize(1);
    }

    @Test
    void anAbandonedAnalysisFailsAndFreesTheSlot() throws Exception {
        long id = idOf(start("{\"period\": \"LAST_7_DAYS\"}"));
        jdbc.update("update failure_pattern_analysis set status = 'RUNNING', claim_token = 'x', lease_until = ? where id = ?",
                Timestamp.from(NOW.minusSeconds(1)), id);

        worker.processPending();

        read(id).andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.errorMessage").value(containsString("worker stopped")));
        start("{\"period\": \"LAST_7_DAYS\"}").andExpect(status().isAccepted()).andExpect(jsonPath("$.id").value(not(id)));
    }

    // ---------------------------------------------------------------- reading

    @Test
    void historyIsListedNewestFirstWithoutReports() throws Exception {
        long first = idOf(start("{\"period\": \"LAST_7_DAYS\"}"));
        worker.processPending();
        now = NOW.plusSeconds(60);
        long second = idOf(start("{\"period\": \"LAST_30_DAYS\"}"));

        mvc.perform(get("/api/v1/failure-pattern-analyses"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(2)))
                .andExpect(jsonPath("$.content[0].id").value(second))
                .andExpect(jsonPath("$.content[0].status").value("PENDING"))
                .andExpect(jsonPath("$.content[1].id").value(first))
                .andExpect(jsonPath("$.content[1].report").value(nullValue()));
        mvc.perform(get("/api/v1/failure-pattern-analyses").param("status", "COMPLETED"))
                .andExpect(jsonPath("$.content", hasSize(1)));
        mvc.perform(get("/api/v1/failure-pattern-analyses").param("sort", "report,desc")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/failure-pattern-analyses/{id}", 999_999)).andExpect(status().isNotFound());
    }

    // ---------------------------------------------------------------- helpers

    static Turn tool(String name, Map<String, Object> arguments) {
        return new Turn("Next I call " + name, new ToolCall("call-" + name, "function", name,
                tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(arguments)));
    }

    private ResultActions start(String body) throws Exception {
        return mvc.perform(post("/api/v1/failure-pattern-analyses").contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions read(long id) throws Exception {
        return mvc.perform(get("/api/v1/failure-pattern-analyses/{id}", id)).andExpect(status().isOk());
    }

    private static long idOf(ResultActions result) throws Exception {
        String body = result.andReturn().getResponse().getContentAsString();
        return Long.parseLong(body.replaceAll("(?s)^\\{\"id\":(\\d+).*$", "$1"));
    }

    private long count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Long.class);
    }

    private static TaskRunEntity failed(TaskRunEntity task, String message) {
        task.setFailureReason("Failed");
        task.setFailureMessage(message);
        return task;
    }

    private void analysis(TaskRunEntity task, String category, String rootCause) {
        Timestamp at = Timestamp.from(NOW.minus(Duration.ofDays(7)));
        jdbc.update("insert into failure_evidence (task_run_id, attempt, status, created_at, updated_at) values (?, 0, 'COLLECTED', ?, ?)",
                task.getId(), at, at);
        long evidence = jdbc.queryForObject("select id from failure_evidence where task_run_id = ?", Long.class, task.getId());
        jdbc.update("""
                insert into failure_analysis (failure_evidence_id, analysis_version, prompt_version, analysis_status, failure_category,
                    severity, confidence, summary, root_cause, provider, model, analysed_at, created_at, updated_at)
                values (?, 1, 'v1', 'COMPLETED', ?, 'HIGH', 0.9, 'summary', ?, 'test-provider', 'test-model', ?, ?, ?)
                """, evidence, category, rootCause, at, at, at);
    }

    private long resolution(TaskRunEntity task, String status, Instant resolvedAt) {
        Timestamp at = Timestamp.from(task.getStartTime().plusSeconds(60));
        jdbc.update("""
                insert into resolution_record (target_type, target_key, task_run_id, target_name, namespace, status, created_at,
                    updated_at, resolved_at)
                values ('TASK_RUN', ?, ?, ?, ?, ?, ?, ?, ?)
                """, "TASK_RUN:" + task.getId(), task.getId(), task.getTaskRunName(), task.getNamespace(), status, at, at,
                resolvedAt == null ? null : Timestamp.from(resolvedAt));
        return jdbc.queryForObject("select id from resolution_record where task_run_id = ?", Long.class, task.getId());
    }

    private void history(long record, String previous, String next) {
        jdbc.update("insert into resolution_history (resolution_record_id, previous_status, new_status, changed_at) values (?, ?, ?, ?)",
                record, previous, next, Timestamp.from(NOW.minus(Duration.ofDays(1))));
    }
}
