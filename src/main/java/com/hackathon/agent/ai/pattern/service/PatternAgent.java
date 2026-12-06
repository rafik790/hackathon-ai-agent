package com.hackathon.agent.ai.pattern.service;

import com.hackathon.agent.ai.pattern.FailurePatternProperties;
import com.hackathon.agent.ai.pattern.agent.PatternAnswerParser;
import com.hackathon.agent.ai.pattern.agent.PatternAnswerParser.InvalidAnswerException;
import com.hackathon.agent.ai.pattern.agent.PatternAnswerParser.PatternAnswer;
import com.hackathon.agent.ai.pattern.agent.PatternPromptBuilder;
import com.hackathon.agent.ai.pattern.agent.PatternPromptBuilder.StepView;
import com.hackathon.agent.ai.pattern.entity.FailurePatternStepEntity;
import com.hackathon.agent.ai.pattern.model.PatternModel.StepAction;
import com.hackathon.agent.ai.pattern.model.PatternModel.StepStatus;
import com.hackathon.agent.ai.pattern.service.FailurePatternStore.Claim;
import com.hackathon.agent.ai.pattern.tool.PatternDataset;
import com.hackathon.agent.config.ai.AiClient;
import com.hackathon.agent.config.ai.AiProviderException;
import com.hackathon.agent.config.ai.AiQuotaService;
import com.hackathon.agent.config.ai.AiResponse;
import com.hackathon.agent.config.ai.AiUsage;
import com.hackathon.agent.config.ai.ProviderPause;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.tool.ToolCallRecord;
import com.hackathon.agent.tool.ToolGuard;
import com.hackathon.agent.tool.ToolMessages;
import com.hackathon.agent.tool.ToolRun;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * The pattern analysis agent: a bounded loop in two phases, like the agent investigation. In the tool phase the model
 * explores the failure history of the analysis through Spring AI's native tool calling, one tool per turn; it is
 * offered only the approved read-only tools of {@link #TOOLS}, and every call runs through Spring AI's tool calling
 * manager behind the shared {@link ToolGuard}, which validates, bounds, times out and redacts it, and has it stored as
 * a numbered step. When the model stops calling tools, or a budget is used up, the report phase asks for the final
 * report as a separate structured answer.
 * <p>
 * The model decides which evidence to read; the backend decides every figure: the tools only return what the backend
 * computed for the analysis's period and scope, and the report's counts are recomputed from the groups it cites. Every
 * question to the model reserves quota first. No database transaction is open while the model or a tool runs.
 */
@Component
@ConditionalOnBooleanProperty(name = "agent.patterns.enabled")
public class PatternAgent {

    private static final Logger log = LoggerFactory.getLogger(PatternAgent.class);

    /**
     * The tools the agent may use: its own tools over the analysis's failure history and three shared read-only
     * database tools. Any other tool, even an existing one, is refused; in particular no Kubernetes tool.
     */
    public static final List<String> TOOLS = List.of("get_failure_statistics", "get_failure_groups", "get_failure_group_details",
            "compare_failure_groups", "get_failure_analysis", "get_resolution_history", "get_failure_patterns");

    /** An answer that is no JSON object is asked for once more. */
    static final int REPORT_ATTEMPTS = 2;
    static final int MAX_SUMMARY = 4000;
    static final int MAX_REASONING = 2000;
    static final int MAX_STEP_ERROR = 2000;
    static final int MAX_ARGUMENT = 200;
    static final int MAX_ARGUMENTS = 8;
    static final int SHORTENED_RESULT = 400;

    /** How the agent's work ended. */
    public sealed interface Outcome {
    }

    /** The model's report, not yet checked against the data, and the provider and model that wrote it. */
    public record Answer(PatternAnswer answer, List<String> examined, String provider, String model) implements Outcome {
    }

    /** @param usage of a model call that failed, not yet recorded */
    public record Failure(String error, AiUsage usage) implements Outcome {
    }

    private final FailurePatternStore store;
    private final ToolGuard guard;
    private final PatternPromptBuilder prompts;
    private final PatternAnswerParser parser;
    private final AiQuotaService quota;
    private final ProviderPause pause;
    private final LogSanitizer sanitizer;
    private final FailurePatternProperties properties;
    private final Clock clock;

    public PatternAgent(FailurePatternStore store, ToolGuard guard, PatternPromptBuilder prompts, PatternAnswerParser parser,
                        AiQuotaService quota, ProviderPause pause, LogSanitizer sanitizer, FailurePatternProperties properties,
                        Clock clock) {
        this.store = store;
        this.guard = guard;
        this.prompts = prompts;
        this.parser = parser;
        this.quota = quota;
        this.pause = pause;
        this.sanitizer = sanitizer;
        this.properties = properties;
        this.clock = clock;
    }

    /** State of one run, kept in memory. */
    private static final class Run {
        final Claim claim;
        final AiClient provider;
        final PatternDataset data;
        final List<StepView> steps = new ArrayList<>();
        List<Message> messages = new ArrayList<>();
        ToolRun tools;
        /** The model turn whose tool calls are being recorded; its text and usage go to the first of them. */
        AiResponse turn;
        boolean turnRecorded;
        /** Usage of a turn without tool calls, recorded with the next step. */
        AiResponse pending;
        int reportAttempts;

        Run(Claim claim, AiClient provider, PatternDataset data) {
            this.claim = claim;
            this.provider = provider;
            this.data = data;
        }
    }

    public Outcome run(Claim claim, AiClient provider, PatternDataset data, Instant deadline) {
        Run run = new Run(claim, provider, data);
        List<ToolCallback> callbacks = guard.approved(TOOLS);
        run.tools = new ToolRun(TOOLS, properties.maxToolCalls(), deadline, clock, properties.maxToolOutputChars(),
                "The tool budget of this analysis is used up; no more tools may be called", call -> record(run, call),
                Duration.ofSeconds(properties.toolTimeoutSeconds()));
        run.messages.add(new UserMessage(prompts.agentPrompt(data.statistics(), properties.maxToolCalls())));
        Map<String, Object> context = Map.of(PatternDataset.KEY, data);

        boolean reporting = false;
        while (true) {
            if (Thread.interrupted()) {
                return new Failure("The application stopped during the analysis", usage(run.pending));
            }
            if (!clock.instant().isBefore(deadline)) {
                return new Failure("Timeout: the analysis took longer than " + properties.timeoutSeconds() + " seconds",
                        usage(run.pending));
            }
            int used = run.tools.lastNumber();
            if (used >= properties.maxSteps()) {
                return new Failure("No final report within " + properties.maxSteps() + " steps", usage(run.pending));
            }
            // The last step is kept for the report.
            reporting = reporting || used >= properties.maxSteps() - 1 || run.tools.toolCalls() >= properties.maxToolCalls();
            if (!quota.tryReserve(provider, null)) {
                return new Failure("The daily AI quota is exhausted", usage(run.pending));
            }
            try {
                if (reporting) {
                    Outcome outcome = report(run);
                    if (outcome != null) {
                        return outcome;
                    }
                } else {
                    AiResponse turn = provider.converse(PatternPromptBuilder.TOOL_SYSTEM_PROMPT, run.messages, callbacks, true, true);
                    if (turn.toolCalls().isEmpty()) {
                        // The model has what it needs; its note is not evidence.
                        run.pending = turn;
                        reporting = true;
                        continue;
                    }
                    run.turn = turn;
                    run.turnRecorded = false;
                    run.messages = new ArrayList<>(guard.execute(run.messages, turn.message(), callbacks, run.tools, context));
                    ToolMessages.compact(run.messages, properties.maxPromptChars(), SHORTENED_RESULT);
                }
            } catch (AiProviderException e) {
                pause.startIfNeeded(e);
                return new Failure("The LLM request failed: " + e.category() + ": " + e.getMessage(), plus(usage(run.pending), e.usage()));
            }
        }
    }

    /** Asks for the final report; @return the outcome, or null to ask again */
    private Outcome report(Run run) {
        List<String> examined = run.data.groups().stream().map(g -> g.id()).filter(run.data.seen()::contains).toList();
        AiResponse response = run.provider.generate(prompts.report(run.data.statistics(), examined, run.steps,
                properties.maxPromptChars()));
        int number = run.tools.nextNumber();
        AiUsage usage = plus(usage(run.pending), response.usage());
        run.pending = null;
        run.reportAttempts++;
        PatternAnswer answer;
        try {
            answer = parser.parse(response.text());
        } catch (InvalidAnswerException e) {
            FailurePatternStepEntity step = step(number, StepAction.INVALID, null, StepStatus.REJECTED);
            step.setErrorMessage("Invalid answer: " + e.getMessage());
            store.recordStep(run.claim, step, run.tools.toolCalls(), usage, response.provider(), response.model());
            return run.reportAttempts < REPORT_ATTEMPTS ? null : new Failure("The AI answer could not be used: " + e.getMessage(), null);
        }
        FailurePatternStepEntity step = step(number, StepAction.FINAL_REPORT, null, StepStatus.COMPLETED);
        step.setResultSummary(sanitizer.sanitizeMessage("Final report: %d proposed pattern(s). %s".formatted(answer.patterns().size(),
                Optional.ofNullable(answer.summary()).orElse("")).strip(), MAX_SUMMARY));
        store.recordStep(run.claim, step, run.tools.toolCalls(), usage, response.provider(), response.model());
        log.info("Pattern analysis {}: report after {} steps and {} tool calls; {} of {} groups examined", run.claim.id(), number,
                run.tools.toolCalls(), examined.size(), run.data.groups().size());
        return new Answer(answer, examined, response.provider(), response.model());
    }

    /** Stores one tool call the guard decided about as a step; returns what the model is told. */
    private String record(Run run, ToolCallRecord call) {
        StepStatus status = StepStatus.valueOf(call.status().name());
        FailurePatternStepEntity step = step(call.number(), StepAction.CALL_TOOL, call.known() ? call.toolName() : null, status);
        step.setDurationMs(call.status() == ToolCallRecord.Status.REJECTED ? null : call.durationMs());
        step.setArguments(arguments(call));
        if (call.status() == ToolCallRecord.Status.SUCCEEDED) {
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
                step.getArguments(), status, call.result(), step.getErrorMessage()));
        return "[step " + call.number() + "] " + call.modelText();
    }

    /** Arguments as requested, which may be anything the model wrote: redacted and bounded before they are stored. */
    private Map<String, String> arguments(ToolCallRecord call) {
        Map<String, String> arguments = new LinkedHashMap<>();
        Optional.ofNullable(sanitizer.sanitizeMessage(call.toolName(), 64)).ifPresent(v -> arguments.put("toolName", v));
        call.arguments().entrySet().stream()
                .filter(e -> e.getValue() != null)
                .limit(MAX_ARGUMENTS)
                .forEach(e -> Optional.ofNullable(sanitizer.sanitizeMessage(String.valueOf(e.getValue()), MAX_ARGUMENT))
                        .ifPresent(v -> arguments.put(shorten(e.getKey(), 40), v)));
        return arguments;
    }

    private static FailurePatternStepEntity step(int number, StepAction action, String toolName, StepStatus status) {
        FailurePatternStepEntity step = new FailurePatternStepEntity();
        step.setStepNumber(number);
        step.setAction(action);
        step.setToolName(toolName);
        step.setStatus(status);
        return step;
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

    private static String shorten(String text, int max) {
        return text == null || text.length() <= max ? text : text.substring(0, max - 3) + "...";
    }
}
