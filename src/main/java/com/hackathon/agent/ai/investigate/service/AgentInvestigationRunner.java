package com.hackathon.agent.ai.investigate.service;

import com.hackathon.agent.config.ai.AiClient;
import com.hackathon.agent.config.ai.AiProviderException;
import com.hackathon.agent.config.ai.AiResponse;
import com.hackathon.agent.config.ai.AiUsage;
import com.hackathon.agent.config.ai.AiQuotaService;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.ai.investigate.AgentInvestigationProperties;
import com.hackathon.agent.ai.investigate.agent.AgentPromptBuilder;
import com.hackathon.agent.ai.investigate.agent.AgentPromptBuilder.StepView;
import com.hackathon.agent.ai.investigate.agent.AgentReportParser;
import com.hackathon.agent.ai.investigate.agent.AgentReportParser.InvalidReportException;
import com.hackathon.agent.ai.investigate.agent.AgentReportValidator;
import com.hackathon.agent.ai.investigate.agent.ProposedReport;
import com.hackathon.agent.ai.investigate.entity.AgentInvestigationEntity;
import com.hackathon.agent.ai.investigate.entity.AgentInvestigationStepEntity;
import com.hackathon.agent.ai.investigate.model.AgentReport;
import com.hackathon.agent.ai.investigate.model.InvestigationModel.StepAction;
import com.hackathon.agent.ai.investigate.model.InvestigationModel.StepStatus;
import com.hackathon.agent.ai.investigate.service.AgentInvestigationStore.Claim;
import com.hackathon.agent.ai.investigate.service.AgentInvestigationStore.LostClaimException;
import com.hackathon.agent.tool.ToolCallRecord;
import com.hackathon.agent.tool.ToolGuard;
import com.hackathon.agent.tool.ToolMessages;
import com.hackathon.agent.tool.ToolRun;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * Runs one investigation as a bounded loop in two phases. In the tool phase the model gathers evidence through
 * Spring AI's native tool calling, one tool per turn: it is offered only the approved read-only tools, and every call
 * runs through Spring AI's tool calling manager behind the shared {@link ToolGuard}, which validates, bounds and
 * redacts it and has it recorded as a numbered step. When the model stops calling tools, or a budget is used up, the
 * report phase asks for the final report as a separate structured answer, which is validated against the recorded
 * results before it is stored.
 * <p>
 * The model only proposes; the backend decides. Unknown tools, invalid arguments, repeated calls and exhausted
 * budgets are refused and the refusal is shown to the model, which can adapt. Every question to the model reserves
 * quota first, like the failure analysis. No database transaction is open while the model or a tool runs.
 */
@Component
@ConditionalOnBooleanProperty(name = "agent.investigation.enabled")
public class AgentInvestigationRunner {

    private static final Logger log = LoggerFactory.getLogger(AgentInvestigationRunner.class);

    /** The tools the investigation may use; any other tool, even an existing one, is refused. */
    public static final List<String> TOOLS = List.of("get_pipelinerun_details", "get_taskrun_details", "get_taskrun_logs",
            "get_pod_events", "get_deployment_status", "get_serviceaccount_details", "get_previous_successful_pipelinerun");

    static final int MAX_SUMMARY = 4000;
    static final int MAX_REASONING = 2000;
    static final int MAX_STEP_ERROR = 2000;
    static final int SHORTENED_RESULT = 400;

    private final AgentInvestigationStore store;
    private final AgentContextLoader contextLoader;
    private final ToolGuard guard;
    private final AgentPromptBuilder prompts;
    private final AgentReportParser parser;
    private final AgentReportValidator reportValidator;
    private final ObjectProvider<AiClient> providers;
    private final AiQuotaService quota;
    private final LogSanitizer sanitizer;
    private final AgentInvestigationProperties properties;
    private final Clock clock;

    public AgentInvestigationRunner(AgentInvestigationStore store, AgentContextLoader contextLoader, ToolGuard guard,
                                    AgentPromptBuilder prompts, AgentReportParser parser, AgentReportValidator reportValidator,
                                    ObjectProvider<AiClient> providers, AiQuotaService quota, LogSanitizer sanitizer,
                                    AgentInvestigationProperties properties, Clock clock) {
        this.store = store;
        this.contextLoader = contextLoader;
        this.guard = guard;
        this.prompts = prompts;
        this.parser = parser;
        this.reportValidator = reportValidator;
        this.providers = providers;
        this.quota = quota;
        this.sanitizer = sanitizer;
        this.properties = properties;
        this.clock = clock;
    }

    /** State of one run, kept in memory. */
    private static final class Run {
        final Claim claim;
        final AiClient provider;
        /** What was known before the first step; names in it may appear in the report. */
        final String context;
        final List<StepView> steps = new ArrayList<>();
        /** Results of successful tool calls by step, the only material evidence may cite. */
        final Map<Integer, String> results = new HashMap<>();
        List<Message> messages = new ArrayList<>();
        ToolRun tools;
        /** The model turn whose tool calls are being recorded; its usage goes to the first of them. */
        AiResponse turn;
        boolean turnRecorded;
        /** Usage of a turn without tool calls, recorded with the next step. */
        AiResponse pending;

        Run(Claim claim, AiClient provider, String context) {
            this.claim = claim;
            this.provider = provider;
            this.context = context;
        }
    }

    public void run(Claim claim) {
        try {
            investigate(claim);
        } catch (LostClaimException e) {
            log.warn("{}", e.getMessage());
        } catch (RuntimeException e) {
            log.error("Investigation {} failed unexpectedly", claim.id(), e);
            failQuietly(claim, "Unexpected error: " + e.getClass().getSimpleName(), null, null);
        }
    }

    private void investigate(Claim claim) {
        AiClient provider = providers.getIfAvailable();
        if (provider == null) {
            store.fail(claim, "AI analysis is disabled (AI_ENABLED=false); the agent needs its LLM provider", null, null, null);
            return;
        }
        AgentInvestigationEntity investigation = store.get(claim);
        Instant deadline = investigation.getStartedAt().plus(Duration.ofSeconds(properties.timeoutSeconds()));
        String context = contextLoader.load(investigation);
        Run run = new Run(claim, provider, context);
        List<ToolCallback> callbacks = guard.approved(TOOLS);
        run.tools = new ToolRun(TOOLS, properties.maxToolCalls(), deadline, clock, properties.maxToolOutputChars(),
                "The investigation budget is used up; no more tools may be called", call -> record(run, call));
        run.messages.add(new UserMessage(prompts.investigationPrompt(context, properties.maxToolCalls())));
        log.info("Investigation {} started: {} {}/{}", claim.id(), investigation.getTargetType(), investigation.getNamespace(),
                investigation.getTargetName());

        boolean reporting = false;
        while (true) {
            if (Thread.interrupted()) {
                fail(run, "The application stopped during the investigation", null);
                return;
            }
            if (!clock.instant().isBefore(deadline)) {
                fail(run, "Timeout: the investigation took longer than " + properties.timeoutSeconds() + " seconds", null);
                return;
            }
            int used = run.tools.lastNumber();
            if (used >= properties.maxSteps()) {
                fail(run, "No final report within " + properties.maxSteps() + " steps", null);
                return;
            }
            // The last step is kept for the report.
            reporting = reporting || used >= properties.maxSteps() - 1 || run.tools.toolCalls() >= properties.maxToolCalls();
            if (!quota.tryReserve(provider, null)) {
                fail(run, "The daily AI quota is exhausted", null);
                return;
            }
            try {
                if (reporting) {
                    if (report(run)) {
                        return;
                    }
                } else {
                    AiResponse turn = provider.converse(AgentPromptBuilder.TOOL_SYSTEM_PROMPT, run.messages, callbacks, true, true);
                    if (turn.toolCalls().isEmpty()) {
                        // The model has what it needs; its note is not evidence and is not shown again.
                        run.pending = turn;
                        reporting = true;
                        continue;
                    }
                    run.turn = turn;
                    run.turnRecorded = false;
                    run.messages = new ArrayList<>(guard.execute(run.messages, turn.message(), callbacks, run.tools, Map.of()));
                    ToolMessages.compact(run.messages, properties.maxPromptChars(), SHORTENED_RESULT);
                }
            } catch (AiProviderException e) {
                fail(run, "The LLM request failed: " + e.category() + ": " + e.getMessage(), plus(usage(run.pending), e.usage()));
                return;
            }
        }
    }

    /** Asks for the final report as a structured answer; @return whether the investigation ended */
    private boolean report(Run run) {
        AiResponse response = run.provider.generate(prompts.report(run.context, run.steps, properties.maxPromptChars()));
        int number = run.tools.nextNumber();
        AiUsage usage = plus(usage(run.pending), response.usage());
        run.pending = null;
        ProposedReport proposed;
        try {
            proposed = parser.parse(response.text());
        } catch (InvalidReportException e) {
            AgentInvestigationStepEntity step = step(number, StepAction.INVALID, null, StepStatus.REJECTED);
            step.setErrorMessage(shorten("Invalid answer: " + e.getMessage(), MAX_STEP_ERROR));
            store.recordStep(run.claim, step, run.tools.toolCalls(), usage, response.provider(), response.model());
            run.steps.add(new StepView(number, null, null, null, StepStatus.REJECTED, null, step.getErrorMessage()));
            return false;
        }
        AgentReport report = reportValidator.validate(proposed, run.results, run.context);
        AgentInvestigationStepEntity step = step(number, StepAction.FINAL_REPORT, null, StepStatus.COMPLETED);
        step.setResultSummary(sanitizer.sanitizeMessage("Final report: " + report.rootCause(), MAX_SUMMARY));
        store.recordStep(run.claim, step, run.tools.toolCalls(), usage, response.provider(), response.model());
        store.complete(run.claim, report);
        log.info("Investigation {} completed after {} steps and {} tool calls: category={} confidence={}", run.claim.id(),
                number, run.tools.toolCalls(), report.failureCategory(), report.confidence());
        return true;
    }

    /** Stores one tool call the guard decided about as a step; returns what the model is told. */
    private String record(Run run, ToolCallRecord call) {
        StepStatus status = StepStatus.valueOf(call.status().name());
        AgentInvestigationStepEntity step = step(call.number(), StepAction.CALL_TOOL, call.known() ? call.toolName() : null, status);
        step.setDurationMs(call.status() == ToolCallRecord.Status.REJECTED ? null : call.durationMs());
        step.setArguments(arguments(call));
        if (call.status() == ToolCallRecord.Status.SUCCEEDED) {
            run.results.put(call.number(), call.result());
            step.setResultSummary(sanitizer.sanitizeMessage(shorten(call.result(), MAX_SUMMARY), MAX_SUMMARY));
        } else {
            step.setErrorMessage(shorten(call.error(), MAX_STEP_ERROR));
        }
        // The turn's text and usage belong to its first call.
        AiResponse turn = run.turnRecorded ? null : run.turn;
        run.turnRecorded = true;
        if (turn != null && !turn.text().isBlank()) {
            step.setReasoning(sanitizer.sanitizeMessage(turn.text(), MAX_REASONING));
        }
        AiUsage usage = turn == null ? null : plus(usage(run.pending), turn.usage());
        if (turn != null) {
            run.pending = null;
        }
        store.recordStep(run.claim, step, run.tools.toolCalls(), usage, turn == null ? null : turn.provider(),
                turn == null ? null : turn.model());
        run.steps.add(new StepView(call.number(), step.getToolName() == null ? shorten(call.toolName(), 64) : step.getToolName(),
                step.getArguments().get("resourceName"), step.getArguments().get("namespace"), status,
                call.result(), step.getErrorMessage()));
        return "[step " + call.number() + "] " + call.modelText();
    }

    private static AgentInvestigationStepEntity step(int number, StepAction action, String toolName, StepStatus status) {
        AgentInvestigationStepEntity step = new AgentInvestigationStepEntity();
        step.setStepNumber(number);
        step.setAction(action);
        step.setToolName(toolName);
        step.setStatus(status);
        return step;
    }

    /**
     * Arguments as requested, which may be anything the model wrote: redacted and bounded before they are stored. The
     * object a tool is about is stored as resourceName, as the investigation view expects.
     */
    private Map<String, String> arguments(ToolCallRecord call) {
        Map<String, String> arguments = new LinkedHashMap<>();
        Optional.ofNullable(sanitizer.sanitizeMessage(call.toolName(), 64)).ifPresent(v -> arguments.put("toolName", v));
        call.arguments().entrySet().stream()
                .filter(e -> !"namespace".equals(e.getKey()) && e.getValue() != null)
                .findFirst()
                .map(e -> sanitizer.sanitizeMessage(String.valueOf(e.getValue()), 253))
                .ifPresent(v -> arguments.put("resourceName", v));
        Optional.ofNullable(call.arguments().get("namespace"))
                .map(v -> sanitizer.sanitizeMessage(String.valueOf(v), 63))
                .ifPresent(v -> arguments.put("namespace", v));
        return arguments;
    }

    private static AiUsage usage(AiResponse response) {
        return response == null ? null : response.usage();
    }

    private static AiUsage plus(AiUsage a, AiUsage b) {
        if (a == null || b == null) {
            return a == null ? b : a;
        }
        return new AiUsage(a.inputTokens() + b.inputTokens(), a.outputTokens() + b.outputTokens());
    }

    private void fail(Run run, String error, AiUsage usage) {
        log.warn("Investigation {} failed: {}", run.claim.id(), error);
        store.fail(run.claim, error, usage, run.provider.name(), null);
    }

    private void failQuietly(Claim claim, String error, AiUsage usage, String provider) {
        // The thread may have been interrupted, but database access needs an uninterrupted one.
        Thread.interrupted();
        try {
            store.fail(claim, error, usage, provider, null);
        } catch (RuntimeException e) {
            log.warn("Investigation {} could not be marked as failed; its lease will expire", claim.id());
        }
    }

    private static String shorten(String text, int max) {
        return text == null || text.length() <= max ? text : text.substring(0, max - 3) + "...";
    }
}
