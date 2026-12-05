package com.hackathon.agent.ai.reliability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.hackathon.agent.config.ai.AiClient;
import com.hackathon.agent.config.ai.AiProviderException;
import com.hackathon.agent.config.ai.AiResponse;
import com.hackathon.agent.config.ai.AiUsage;
import com.hackathon.agent.entity.PipelineRunEntity;
import com.hackathon.agent.entity.TaskRunEntity;
import com.hackathon.agent.enums.ExecutionStatus;
import com.hackathon.agent.kubernetes.tool.AgentKubernetesReader;
import com.hackathon.agent.kubernetes.TektonResourceClient;
import com.hackathon.agent.ai.reliability.service.ReliabilityAgentWorker;
import com.hackathon.agent.ai.reliability.tool.KubernetesResourceReader;
import com.hackathon.agent.kubernetes.KubernetesResourceType;
import com.hackathon.agent.ai.reliability.tool.ReliabilityToolRegistry;
import com.hackathon.agent.repository.PipelineRunRepository;
import com.hackathon.agent.repository.TaskRunRepository;
import com.hackathon.agent.support.AiFixtures;
import com.hackathon.agent.support.TestEntities;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse;
import org.springframework.ai.tool.ToolCallback;
import tools.jackson.databind.json.JsonMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
 * The interactive reliability agent through the full application context and the V8 schema. The LLM, Kubernetes and
 * the clock are mocked; no cluster, provider or network is needed. Runs on H2 unless AGENT_TEST_DB_URL points to
 * another database.
 */
@SpringBootTest(properties = {
        "ai.enabled=true", "ai.provider=mock", "ai.analysis.initial-delay-ms=86400000", "ai.analysis.daily-limit=20",
        "agent.reliability.enabled=true", "agent.reliability.max-iterations=5", "agent.reliability.max-tool-calls=4",
        "agent.reliability.timeout-seconds=60",
        // The worker is started but must not interfere; tests process questions themselves.
        "agent.reliability.poll-interval-ms=86400000",
        "spring.datasource.url=${AGENT_TEST_DB_URL:jdbc:h2:mem:reliability;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;"
                + "DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1}",
        "spring.datasource.username=${AGENT_TEST_DB_USER:sa}"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ReliabilityAgentIntegrationTest {

    static final Instant NOW = Instant.parse("2026-11-28T12:00:00Z");
    static final String NS = "ci";
    static final String BASE = "/api/v1/reliability-agent";

    @MockitoBean
    AiClient provider;
    @MockitoBean
    AgentKubernetesReader reader;
    @MockitoBean
    TektonResourceClient phase1Client;
    @MockitoBean
    Clock clock;
    @MockitoBean
    KubernetesResourceReader resourceReader;

    @Autowired
    MockMvc mvc;
    @Autowired
    ReliabilityAgentWorker worker;
    @Autowired
    ReliabilityToolRegistry registry;
    @Autowired
    PipelineRunRepository pipelineRuns;
    @Autowired
    TaskRunRepository taskRuns;
    @Autowired
    JdbcTemplate jdbc;

    Instant now = NOW;
    final Deque<Object> answers = new ArrayDeque<>();
    final List<Request> requests = new ArrayList<>();
    PipelineRunEntity failedRun;
    TaskRunEntity pullFailure;

    @BeforeEach
    void setUp() {
        cleanUp();
        when(clock.instant()).thenAnswer(call -> now);
        when(provider.name()).thenReturn("test-provider");
        when(provider.model()).thenReturn("test-model");
        when(provider.consumesQuota()).thenReturn(true);
        when(provider.converse(any(), any(), any(), anyBoolean())).thenAnswer(call -> {
            Request request = new Request(call.getArgument(0), List.copyOf(call.<List<Message>>getArgument(1)),
                    call.getArgument(2), call.getArgument(3));
            requests.add(request);
            Object next = answers.isEmpty() ? finalAnswer("Nothing more to check.", "") : answers.poll();
            if (next instanceof RuntimeException e) {
                throw e;
            }
            if (next instanceof Function<?, ?> function) {
                @SuppressWarnings("unchecked")
                Function<Request, AiResponse> f = (Function<Request, AiResponse>) function;
                return f.apply(request);
            }
            return next;
        });
        when(reader.deployment(anyString(), anyString())).thenReturn(Optional.empty());

        failedRun = pipelineRuns.save(TestEntities.pipelineRun("p1", NS, "demo-app-build", ExecutionStatus.FAILED,
                NOW.minus(Duration.ofHours(5)), 120_000L));
        pullFailure = taskRuns.save(failed(TestEntities.taskRun("t1", failedRun, "deploy", ExecutionStatus.FAILED,
                NOW.minus(Duration.ofHours(5)), 30_000L), "Back-off pulling image registry.local/app:1.2"));
        analysis(pullFailure, "IMAGE_PULL", "The image registry.local/app:1.2 does not exist in the registry.");
        long record = resolution(pullFailure, "REOPENED");
        history(record, "RESOLVED", "REOPENED");
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from reliability_conversation");
        jdbc.update("delete from resolution_history");
        jdbc.update("delete from resolution_record");
        jdbc.update("delete from ai_invocation");
        jdbc.update("delete from failure_analysis");
        jdbc.update("delete from container_evidence");
        jdbc.update("delete from failure_evidence");
        taskRuns.deleteAll();
        pipelineRuns.deleteAll();
    }

    // ---------------------------------------------------------------- asking

    @Test
    void aQuestionIsQueuedWithoutCallingTheModel() throws Exception {
        ask("Which PipelineRuns failed because of image pull errors?")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.conversationId").isNumber())
                .andExpect(jsonPath("$.messageId").isNumber())
                .andExpect(jsonPath("$.status").value("PENDING"));
        verify(provider, never()).converse(any(), any(), any(), anyBoolean());
    }

    @Test
    void invalidQuestionsAreRejected() throws Exception {
        ask("  ").andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("question is required"));
        ask("x".repeat(2001)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(containsString("at most 2000")));
        mvc.perform(post(BASE + "/conversations/{id}/messages", 999_999).contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\": \"Why?\"}")).andExpect(status().isNotFound());
    }

    @Test
    void statusListsTheReadOnlyToolsAndLimits() throws Exception {
        mvc.perform(get(BASE + "/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.tools", hasSize(13)))
                .andExpect(jsonPath("$.limits.maxToolCalls").value(4))
                .andExpect(jsonPath("$.limits.timeoutSeconds").value(60));
        // Exactly the fixed read-only set, including the reused Kubernetes tools.
        assertThat(registry.tools()).extracting(com.hackathon.agent.ai.reliability.tool.ReliabilityTool::name)
                .containsExactlyInAnyOrderElementsOf(ReliabilityReadOnlyTest.TOOLS);
    }

    // ---------------------------------------------------------------- the tool-calling loop

    @Test
    void theModelChoosesToolsOverSeveralStepsAndTheAnswerCitesThem() throws Exception {
        answers.add(turn("I will look for image pull failures.",
                call("c1", "search_failed_task_runs", Map.of("category", "IMAGE_PULL", "sinceDays", 7))));
        answers.add(turn("",
                call("c2", "get_failure_analysis", Map.of("taskRunName", pullFailure.getTaskRunName(), "namespace", NS)),
                call("c3", "get_resolution_history", Map.of("taskRunName", pullFailure.getTaskRunName(), "namespace", NS))));
        answers.add(finalAnswer("One PipelineRun failed because its image does not exist; the failure was reopened.",
                """
                "facts": [{"statement": "deploy failed with IMAGE_PULL", "toolCalls": [1, 2]},
                          {"statement": "The resolution was reopened", "toolCalls": [3]}],
                "conclusions": ["The tag 1.2 was never pushed"],
                "recommendations": ["Push registry.local/app:1.2 or fix the tag"],
                "missingEvidence": []"""));
        long conversation = conversationOf(ask("Which PipelineRuns failed because of image pull errors?"));

        worker.processPending();

        String m = "$.messages[0].";
        mvc.perform(get(BASE + "/conversations/{id}", conversation))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath(m + "iterations").value(3))
                .andExpect(jsonPath(m + "toolCallCount").value(3))
                .andExpect(jsonPath(m + "provider").value("test-provider"))
                .andExpect(jsonPath(m + "inputTokens").value(300))
                .andExpect(jsonPath(m + "durationMs").isNumber())
                .andExpect(jsonPath(m + "answer.answer").value(containsString("image does not exist")))
                .andExpect(jsonPath(m + "answer.facts", hasSize(2)))
                .andExpect(jsonPath(m + "answer.facts[0].toolCalls", hasSize(2)))
                .andExpect(jsonPath(m + "answer.recommendations", hasSize(1)))
                .andExpect(jsonPath(m + "answer.missingEvidence", hasSize(0)))
                // Links come from tool results, with real ids.
                .andExpect(jsonPath(m + "answer.references[0].type").value("TASK_RUN"))
                .andExpect(jsonPath(m + "answer.references[0].id").value(pullFailure.getId()))
                .andExpect(jsonPath(m + "toolCalls", hasSize(3)))
                .andExpect(jsonPath(m + "toolCalls[0].toolName").value("search_failed_task_runs"))
                .andExpect(jsonPath(m + "toolCalls[0].activity").value("Searched failed TaskRuns"))
                .andExpect(jsonPath(m + "toolCalls[0].status").value("SUCCEEDED"))
                .andExpect(jsonPath(m + "toolCalls[0].arguments.category").value("IMAGE_PULL"))
                .andExpect(jsonPath(m + "toolCalls[0].resultSummary").value(containsString(pullFailure.getTaskRunName())))
                .andExpect(jsonPath(m + "toolCalls[1].resultSummary").value(containsString("does not exist in the registry")))
                .andExpect(jsonPath(m + "toolCalls[2].resultSummary").value(containsString("REOPENED")));

        // Three questions to the model, each with the tool definitions; the second carries the first result.
        assertThat(requests).hasSize(3);
        assertThat(requests.getFirst().tools()).hasSize(13);
        assertThat(requests.getFirst().toolsAllowed()).isTrue();
        assertThat(requests.getFirst().systemPrompt()).contains("Monitored namespaces: ci, staging");
        ToolResponse first = lastToolResults(requests.get(1)).getFirst();
        assertThat(first.id()).isEqualTo("c1");
        assertThat(first.responseData()).startsWith("[tool call 1] ").contains(pullFailure.getTaskRunName());
        assertThat(isError(first)).isFalse();
        assertThat(lastToolResults(requests.get(2))).hasSize(2);
        assertThat(count("ai_invocation")).isEqualTo(3);
    }

    @Test
    void aGeneralKubernetesQuestionIsAnsweredFromTheResourceTool() throws Exception {
        List<io.fabric8.kubernetes.api.model.Pod> pods = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            pods.add(new io.fabric8.kubernetes.api.model.PodBuilder().withNewMetadata().withName("app-" + i).withNamespace(NS).endMetadata()
                    .withNewStatus().withPhase("Running").addNewCondition().withType("Ready").withStatus(i < 8 ? "True" : "False")
                    .endCondition().endStatus().build());
        }
        when(resourceReader.list(KubernetesResourceType.PODS, NS, null, "status.phase=Running", 250, null))
                .thenReturn(new KubernetesResourceReader.Page(pods, null));
        answers.add(turn("I will count the Running Pods.", call("k1", "inspect_kubernetes_resources",
                Map.of("resourceType", "pods", "namespace", NS, "filters", Map.of("phase", "Running"), "limit", 0))));
        answers.add((Function<Request, AiResponse>) request -> {
            ToolResponse result = lastToolResults(request).getFirst();
            assertThat(isError(result)).isFalse();
            assertThat(result.responseData()).contains("\"totalCount\":9", "\"ready=false\":1");
            return finalAnswer("9 Pods are in phase Running in namespace ci; 8 of them are Ready.",
                    "\"facts\": [{\"statement\": \"9 Pods have phase Running, 1 of them is not Ready\", \"toolCalls\": [1]}], "
                            + "\"conclusions\": [], \"recommendations\": [], \"missingEvidence\": []");
        });
        long conversation = conversationOf(ask("How many pods are in Running state in namespace ci?"));

        worker.processPending();

        mvc.perform(get(BASE + "/conversations/{id}", conversation))
                .andExpect(jsonPath("$.messages[0].status").value("COMPLETED"))
                .andExpect(jsonPath("$.messages[0].toolCalls[0].toolName").value("inspect_kubernetes_resources"))
                .andExpect(jsonPath("$.messages[0].toolCalls[0].activity").value("Inspected Kubernetes resources"))
                .andExpect(jsonPath("$.messages[0].toolCalls[0].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.messages[0].toolCalls[0].resultSummary").value(containsString("\"totalCount\":9")))
                .andExpect(jsonPath("$.messages[0].answer.answer").value("9 Pods are in phase Running in namespace ci; 8 of them are Ready."))
                .andExpect(jsonPath("$.messages[0].answer.facts[0].toolCalls[0]").value(1));
        assertThat(requests).hasSize(2);
    }

    @Test
    void aFailingKubernetesToolIsReportedAndNotTurnedIntoFacts() throws Exception {
        when(resourceReader.list(KubernetesResourceType.NODES, null, null, null, 250, null))
                .thenThrow(new com.hackathon.agent.ai.reliability.tool.ReliabilityToolException(
                        "list nodes is not permitted for the application's service account (HTTP 403)"));
        answers.add(turn("", call("k1", "inspect_kubernetes_resources", Map.of("resourceType", "nodes", "filters", Map.of("ready", true)))));
        answers.add(finalAnswer("I could not count the Nodes.",
                "\"facts\": [{\"statement\": \"3 Nodes are Ready\", \"toolCalls\": [1]}], \"conclusions\": [], \"recommendations\": [], "
                        + "\"missingEvidence\": [\"Listing Nodes is not permitted\"]"));
        long conversation = conversationOf(ask("How many Nodes are Ready?"));

        worker.processPending();

        ToolResponse result = lastToolResults(requests.get(1)).getFirst();
        assertThat(isError(result)).isTrue();
        assertThat(result.responseData()).contains("Tool failed: list nodes is not permitted");
        mvc.perform(get(BASE + "/conversations/{id}", conversation))
                .andExpect(jsonPath("$.messages[0].toolCalls[0].status").value("FAILED"))
                .andExpect(jsonPath("$.messages[0].answer.facts", hasSize(0)))
                .andExpect(jsonPath("$.messages[0].answer.conclusions[0]").value(containsString("Unverified")));
    }

    @Test
    void unknownToolsInvalidArgumentsAndOtherNamespacesAreRefusedAndNeverClaimedAsEvidence() throws Exception {
        answers.add(turn("",
                call("a", "delete_pod", Map.of("pod", "x", "namespace", NS)),
                call("b", "get_task_run_logs", Map.of("taskRunName", pullFailure.getTaskRunName(), "namespace", "kube-system")),
                call("c", "search_pipeline_runs", Map.of("status", "BROKEN", "sql", "drop table task_run")),
                call("d", "inspect_deployment_status", Map.of("deploymentName", "demo-app", "namespace", NS))));
        answers.add(finalAnswer("The deployment could not be checked.",
                "\"facts\": [{\"statement\": \"The pod was deleted\", \"toolCalls\": [1]}, {\"statement\": \"demo-app is healthy\", \"toolCalls\": [4]}], \"conclusions\": [], \"recommendations\": [], \"missingEvidence\": []"));
        long conversation = conversationOf(ask("Is the demo-app deployment healthy?"));

        worker.processPending();

        String m = "$[0].";
        mvc.perform(get(BASE + "/conversations/{id}/messages", conversation))
                .andExpect(jsonPath(m + "status").value("COMPLETED"))
                .andExpect(jsonPath(m + "toolCalls[0].status").value("REJECTED"))
                .andExpect(jsonPath(m + "toolCalls[0].activity").value("Requested an unknown tool"))
                .andExpect(jsonPath(m + "toolCalls[0].errorMessage").value(containsString("unknown tool 'delete_pod'")))
                .andExpect(jsonPath(m + "toolCalls[1].status").value("REJECTED"))
                .andExpect(jsonPath(m + "toolCalls[1].errorMessage").value(containsString("namespace kube-system is not monitored")))
                .andExpect(jsonPath(m + "toolCalls[2].status").value("REJECTED"))
                .andExpect(jsonPath(m + "toolCalls[2].errorMessage").value(containsString("unknown argument 'sql'")))
                .andExpect(jsonPath(m + "toolCalls[3].status").value("FAILED"))
                .andExpect(jsonPath(m + "toolCalls[3].errorMessage").value(containsString("Deployment demo-app not found")))
                // No tool succeeded: nothing is a fact, and the answer says so.
                .andExpect(jsonPath(m + "answer.facts", hasSize(0)))
                .andExpect(jsonPath(m + "answer.conclusions", hasItem(containsString("Unverified (not backed by a successful tool call): demo-app is healthy"))))
                .andExpect(jsonPath(m + "answer.missingEvidence", hasItem(containsString("No tool returned data"))))
                .andExpect(jsonPath(m + "answer.references", hasSize(0)));

        List<ToolResponse> results = lastToolResults(requests.get(1));
        assertThat(results).allMatch(ReliabilityAgentIntegrationTest::isError);
        assertThat(results.get(0).responseData()).startsWith("[tool call 1] Refused: unknown tool");
        assertThat(results.get(3).responseData()).startsWith("[tool call 4] Tool failed:");
        // Only the deployment check ran; the reader was never asked for logs of another namespace.
        verify(reader, never()).pod(anyString(), anyString());
    }

    @Test
    void repeatedCallsAreRefusedAndTheBudgetEndsWithAFinalStepWithoutTools() throws Exception {
        Map<String, Object> search = Map.of("namespace", NS);
        answers.add(turn("", call("1", "search_pipeline_runs", search)));
        answers.add(turn("", call("2", "search_pipeline_runs", search), call("3", "search_failed_task_runs", Map.of()),
                call("4", "get_failure_patterns", Map.of()), call("5", "compare_pipeline_runs",
                        Map.of("pipelineRunNames", List.of(failedRun.getPipelineRunName(), "demo-app-build-other"), "namespace", NS)),
                call("6", "search_failed_task_runs", Map.of("text", "pulling"))));
        answers.add(finalAnswer("Done.", "\"facts\": [], \"conclusions\": [], \"recommendations\": [], \"missingEvidence\": [\"budget\"]"));
        long conversation = conversationOf(ask("Compare the last failed PipelineRuns"));

        worker.processPending();

        mvc.perform(get(BASE + "/conversations/{id}/tool-calls", conversation))
                .andExpect(jsonPath("$", hasSize(6)))
                .andExpect(jsonPath("$[1].status").value("REJECTED"))
                .andExpect(jsonPath("$[1].errorMessage").value(containsString("already called with the same arguments (tool call 1)")))
                .andExpect(jsonPath("$[3].status").value("FAILED"))
                .andExpect(jsonPath("$[3].errorMessage").value(containsString("No completed failure pattern analysis")))
                .andExpect(jsonPath("$[4].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$[4].resultSummary").value(containsString("notFound")))
                .andExpect(jsonPath("$[5].status").value("REJECTED"))
                .andExpect(jsonPath("$[5].errorMessage").value(containsString("budget of 4 is used up")));
        // After four executed tools the model must answer: tools stay defined but may not be called.
        assertThat(requests).hasSize(3);
        assertThat(requests.get(2).toolsAllowed()).isFalse();
        assertThat(requests.get(2).messages().getLast().getText()).contains("Investigation budget used up");
        mvc.perform(get(BASE + "/conversations/{id}/status", conversation)).andExpect(jsonPath("$.status").value("COMPLETED"));
    }

    @Test
    void theTimeLimitStopsTheLoopAndKeepsTheActivity() throws Exception {
        answers.add((Function<Request, AiResponse>) request -> {
            now = now.plusSeconds(61);
            return turn("", call("1", "search_pipeline_runs", Map.of()));
        });
        long conversation = conversationOf(ask("Which failures occurred after the latest successful deployment?"));

        worker.processPending();

        mvc.perform(get(BASE + "/conversations/{id}/messages", conversation))
                .andExpect(jsonPath("$[0].status").value("FAILED"))
                .andExpect(jsonPath("$[0].errorMessage").value(containsString("Timeout: the agent needed more than 60 seconds")))
                .andExpect(jsonPath("$[0].answer").value(nullValue()))
                .andExpect(jsonPath("$[0].toolCalls[0].status").value("REJECTED"))
                .andExpect(jsonPath("$[0].toolCalls[0].errorMessage").value(containsString("time limit")));
        assertThat(requests).hasSize(1);
    }

    @Test
    void anExhaustedQuotaStopsBeforeTheModelIsAsked() throws Exception {
        long conversation = conversationOf(ask("Are there unresolved failures related to service account permissions?"));
        jdbc.update("insert into ai_quota (provider, created_at) select 'test-provider', ? where not exists "
                + "(select 1 from ai_quota where provider = 'test-provider')", Timestamp.from(NOW));
        for (int i = 0; i < 20; i++) {
            jdbc.update("insert into ai_invocation (provider, invoked_at) values ('test-provider', ?)", Timestamp.from(NOW.minusSeconds(10)));
        }

        worker.processPending();

        mvc.perform(get(BASE + "/conversations/{id}/status", conversation)).andExpect(jsonPath("$.status").value("FAILED"));
        mvc.perform(get(BASE + "/conversations/{id}", conversation))
                .andExpect(jsonPath("$.messages[0].errorMessage").value("The daily AI quota is exhausted"));
        verify(provider, never()).converse(any(), any(), any(), anyBoolean());
        // A new question is refused up front.
        ask("Another question").andExpect(status().isTooManyRequests());
    }

    @Test
    void providerErrorsFailTheAnswerWithTheirCategory() throws Exception {
        answers.add(new AiProviderException(AiProviderException.Category.UNAVAILABLE, "overloaded", null));
        long conversation = conversationOf(ask("What evidence suggests that this failure is caused by RBAC?"));

        worker.processPending();

        mvc.perform(get(BASE + "/conversations/{id}", conversation))
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.messages[0].errorMessage").value("The LLM request failed: UNAVAILABLE: overloaded"));
    }

    @Test
    void anUnstructuredAnswerIsKeptButMarkedAsNotLinkedToEvidence() throws Exception {
        answers.add(AiFixtures.response("It is probably RBAC.", "test-provider", "test-model", new AiUsage(10, 5)));
        long conversation = conversationOf(ask("Why did it fail?"));

        worker.processPending();

        mvc.perform(get(BASE + "/conversations/{id}", conversation))
                .andExpect(jsonPath("$.messages[0].status").value("COMPLETED"))
                .andExpect(jsonPath("$.messages[0].answer.answer").value("It is probably RBAC."))
                .andExpect(jsonPath("$.messages[0].answer.missingEvidence", hasItem(containsString("not in the expected structure"))));
    }

    // ---------------------------------------------------------------- conversations

    @Test
    void followUpsCarryEarlierAnswersAndWaitForTheRunningOne() throws Exception {
        answers.add(finalAnswer("The deploy task failed.", "\"facts\": [], \"conclusions\": [], \"recommendations\": [], \"missingEvidence\": []"));
        long conversation = conversationOf(ask("Why did the deployment failure happen again after resolution?"));
        // The first question is still pending.
        followUp(conversation, "And before?").andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString("still answering question 1")));

        worker.processPending();
        followUp(conversation, "Which team should fix it?").andExpect(status().isAccepted())
                .andExpect(jsonPath("$.conversationId").value(conversation));
        worker.processPending();

        assertThat(requests).hasSize(2);
        List<Message> context = requests.get(1).messages();
        assertThat(context).hasSize(3);
        assertThat(context.get(0).getText()).contains("happen again after resolution");
        assertThat(context.get(1)).isInstanceOf(AssistantMessage.class);
        assertThat(context.get(1).getText()).contains("The deploy task failed.");
        mvc.perform(get(BASE + "/conversations/{id}", conversation))
                .andExpect(jsonPath("$.messageCount").value(2))
                .andExpect(jsonPath("$.messages", hasSize(2)))
                .andExpect(jsonPath("$.messages[1].sequence").value(2));
    }

    @Test
    void conversationsAreListedNewestFirstAndUnknownOnesAreNotFound() throws Exception {
        long first = conversationOf(ask("First question"));
        now = NOW.plusSeconds(60);
        long second = conversationOf(ask("Second question"));

        mvc.perform(get(BASE + "/conversations"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(2)))
                .andExpect(jsonPath("$.content[0].id").value(second))
                .andExpect(jsonPath("$.content[0].title").value("Second question"))
                .andExpect(jsonPath("$.content[0].status").value("PENDING"))
                .andExpect(jsonPath("$.content[1].id").value(first));
        mvc.perform(get(BASE + "/conversations").param("sort", "title,asc")).andExpect(status().isBadRequest());
        mvc.perform(get(BASE + "/conversations/{id}", 999_999)).andExpect(status().isNotFound());
        mvc.perform(get(BASE + "/conversations/{id}/tool-calls", first).param("messageId", "999999")).andExpect(status().isNotFound());
    }

    @Test
    void secretsInArgumentsAndResultsAreRedactedBeforeTheyAreStored() throws Exception {
        pullFailure.setFailureMessage("login failed: password=hunter2secret");
        taskRuns.save(pullFailure);
        answers.add(turn("", call("1", "search_failed_task_runs", Map.of("text", "login failed"))));
        long conversation = conversationOf(ask("Why did the login fail?"));

        worker.processPending();

        String body = mvc.perform(get(BASE + "/conversations/{id}", conversation)).andReturn().getResponse().getContentAsString();
        assertThat(body).contains("login failed").doesNotContain("hunter2secret");
        ToolResponse result = lastToolResults(requests.get(1)).getFirst();
        assertThat(result.responseData()).doesNotContain("hunter2secret");
    }

    // ---------------------------------------------------------------- helpers

    private ResultActions ask(String question) throws Exception {
        return mvc.perform(post(BASE + "/conversations").contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\": \"%s\"}".formatted(question)));
    }

    private ResultActions followUp(long conversation, String question) throws Exception {
        return mvc.perform(post(BASE + "/conversations/{id}/messages", conversation).contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\": \"%s\"}".formatted(question)));
    }

    private static long conversationOf(ResultActions result) throws Exception {
        String body = result.andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        return Long.parseLong(body.replaceAll("(?s)^\\{\"conversationId\":(\\d+).*$", "$1"));
    }

    /** The arguments of one {@link AiClient#converse} call. */
    record Request(String systemPrompt, List<Message> messages, List<ToolCallback> tools, boolean toolsAllowed) {
    }

    static AiResponse turn(String text, ToolCall... calls) {
        return AiFixtures.response(text, List.of(calls), "test-provider", "test-model", new AiUsage(100, 20));
    }

    static ToolCall call(String id, String name, Map<String, Object> arguments) {
        return new ToolCall(id, "function", name, JsonMapper.builder().build().writeValueAsString(arguments));
    }

    static AiResponse finalAnswer(String answer, String rest) {
        String json = rest.isBlank() ? "{\"answer\": \"%s\"}".formatted(answer) : "{\"answer\": \"%s\", %s}".formatted(answer, rest);
        return AiFixtures.response(json, "test-provider", "test-model", new AiUsage(100, 20));
    }

    /** Tool results of the last turn, which follow the model's tool calls. */
    static List<ToolResponse> lastToolResults(Request request) {
        return request.messages().stream().filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
                .reduce((first, second) -> second).orElseThrow().getResponses();
    }

    /** Refused and failed calls are reported to the model as such. */
    static boolean isError(ToolResponse result) {
        return result.responseData().matches("(?s)^\\[tool call \\d+] (Refused|Tool failed): .*");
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
        Timestamp at = Timestamp.from(NOW.minus(Duration.ofHours(4)));
        jdbc.update("insert into failure_evidence (task_run_id, attempt, status, created_at, updated_at) values (?, 0, 'COLLECTED', ?, ?)",
                task.getId(), at, at);
        long evidence = jdbc.queryForObject("select id from failure_evidence where task_run_id = ?", Long.class, task.getId());
        jdbc.update("""
                insert into failure_analysis (failure_evidence_id, analysis_version, prompt_version, analysis_status, failure_category,
                    severity, confidence, summary, root_cause, provider, model, analysed_at, created_at, updated_at)
                values (?, 1, 'v1', 'COMPLETED', ?, 'HIGH', 0.9, 'The image cannot be pulled.', ?, 'test-provider', 'test-model', ?, ?, ?)
                """, evidence, category, rootCause, at, at, at);
    }

    private long resolution(TaskRunEntity task, String status) {
        Timestamp at = Timestamp.from(task.getStartTime().plusSeconds(60));
        jdbc.update("""
                insert into resolution_record (target_type, target_key, task_run_id, target_name, namespace, status, created_at, updated_at)
                values ('TASK_RUN', ?, ?, ?, ?, ?, ?, ?)
                """, "TASK_RUN:" + task.getId(), task.getId(), task.getTaskRunName(), task.getNamespace(), status, at, at);
        return jdbc.queryForObject("select id from resolution_record where task_run_id = ?", Long.class, task.getId());
    }

    private void history(long record, String previous, String next) {
        jdbc.update("insert into resolution_history (resolution_record_id, previous_status, new_status, changed_at) values (?, ?, ?, ?)",
                record, previous, next, Timestamp.from(NOW.minus(Duration.ofHours(1))));
    }
}
