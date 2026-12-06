package com.hackathon.agent.ai.reliability.service;

import com.hackathon.agent.config.ai.AiClient;
import com.hackathon.agent.config.ai.AiProviderException;
import com.hackathon.agent.config.ai.AiResponse;
import com.hackathon.agent.config.ai.AiUsage;
import com.hackathon.agent.config.ai.AiQuotaService;
import com.hackathon.agent.config.ai.ProviderPause;
import com.hackathon.agent.config.MonitoringProperties;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.ai.reliability.ReliabilityAgentProperties;
import com.hackathon.agent.ai.reliability.agent.ReliabilityAnswerParser;
import com.hackathon.agent.ai.reliability.agent.ReliabilityPrompt;
import com.hackathon.agent.ai.reliability.entity.ReliabilityMessageEntity;
import com.hackathon.agent.ai.reliability.entity.ReliabilityToolCallEntity;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.Fact;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.ReliabilityAnswer;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.RunReference;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.ToolCallStatus;
import com.hackathon.agent.ai.reliability.service.ReliabilityAgentStore.Claim;
import com.hackathon.agent.ai.reliability.service.ReliabilityAgentStore.LostClaimException;
import com.hackathon.agent.ai.reliability.tool.ReliabilityDataTools;
import com.hackathon.agent.ai.reliability.tool.ReliabilityTools;
import com.hackathon.agent.tool.ToolCallRecord;
import com.hackathon.agent.tool.ToolGuard;
import com.hackathon.agent.tool.ToolMessages;
import com.hackathon.agent.tool.ToolRun;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * Answers one question with a bounded tool-calling loop on Spring AI's native tool calling: the model receives the
 * question, the conversation so far and the approved @Tool callbacks; it answers or asks for tools; requested tools
 * run through Spring AI's tool calling manager behind the shared {@link ToolGuard}, which validates, bounds and
 * redacts them, and their results (or the reason they were refused or failed) go back to the model, which may ask for
 * more. The loop ends with the model's final answer or at a limit (iterations, tool calls,
 * time, quota). Every question to the model reserves quota first. No database transaction is open while the model or a
 * tool runs.
 */
@Component
@ConditionalOnBooleanProperty(name = "agent.reliability.enabled")
public class ReliabilityAgentRunner {

    private static final Logger log = LoggerFactory.getLogger(ReliabilityAgentRunner.class);

    static final int MAX_ERROR = 2000;
    static final int SHORTENED_RESULT = 300;

    private final ReliabilityAgentStore store;
    private final ToolGuard guard;
    private final ReliabilityTools tools;
    private final ReliabilityAnswerParser parser;
    private final ObjectProvider<AiClient> providers;
    private final AiQuotaService quota;
    private final ProviderPause pause;
    private final LogSanitizer sanitizer;
    private final MonitoringProperties monitoring;
    private final ReliabilityAgentProperties properties;
    private final Clock clock;

    public ReliabilityAgentRunner(ReliabilityAgentStore store, ToolGuard guard, ReliabilityTools tools, ReliabilityAnswerParser parser,
                                  ObjectProvider<AiClient> providers, AiQuotaService quota, ProviderPause pause,
                                  LogSanitizer sanitizer, MonitoringProperties monitoring, ReliabilityAgentProperties properties,
                                  Clock clock) {
        this.store = store;
        this.guard = guard;
        this.tools = tools;
        this.parser = parser;
        this.providers = providers;
        this.quota = quota;
        this.pause = pause;
        this.sanitizer = sanitizer;
        this.monitoring = monitoring;
        this.properties = properties;
        this.clock = clock;
    }

    /** State of one answer, kept in memory. */
    private static final class Run {
        final Claim claim;
        final AiClient provider;
        final Instant deadline;
        List<Message> messages = new ArrayList<>();
        final Set<Integer> succeeded = new LinkedHashSet<>();
        final List<RunReference> references = new ArrayList<>();
        ToolRun tools;
        int iteration;

        Run(Claim claim, AiClient provider, Instant deadline) {
            this.claim = claim;
            this.provider = provider;
            this.deadline = deadline;
        }
    }

    public void run(Claim claim) {
        try {
            answer(claim);
        } catch (LostClaimException e) {
            log.warn("{}", e.getMessage());
        } catch (RuntimeException e) {
            log.error("Reliability agent message {} failed unexpectedly", claim.id(), e);
            failQuietly(claim, "Unexpected error: " + e.getClass().getSimpleName());
        }
    }

    private void answer(Claim claim) {
        AiClient provider = providers.getIfAvailable();
        if (provider == null) {
            store.fail(claim, "AI analysis is disabled (AI_ENABLED=false); the agent needs its LLM provider", null, null);
            return;
        }
        ReliabilityMessageEntity message = store.get(claim);
        Run run = new Run(claim, provider, message.getStartedAt().plus(Duration.ofSeconds(properties.timeoutSeconds())));
        run.messages.addAll(context(store.earlier(message)));
        run.messages.add(new UserMessage(message.getQuestion()));
        String system = ReliabilityPrompt.system(monitoring.namespaces(), clock.instant());
        List<ToolCallback> callbacks = tools.callbacks();
        run.tools = new ToolRun(tools.names(), properties.maxToolCalls(), run.deadline, clock, properties.maxToolResultChars(),
                "the tool call budget of " + properties.maxToolCalls() + " is used up; answer with what you have",
                call -> record(run, call));
        log.info("Reliability agent message {} started: {} tools available", claim.id(), callbacks.size());

        for (int iteration = 1; iteration <= properties.maxIterations(); iteration++) {
            if (Thread.interrupted()) {
                fail(run, "The application stopped while the agent was working", null);
                return;
            }
            if (!clock.instant().isBefore(run.deadline)) {
                fail(run, "Timeout: the agent needed more than " + properties.timeoutSeconds() + " seconds; "
                        + run.tools.toolCalls() + " tool calls were made (see the activity)", null);
                return;
            }
            boolean finalStep = iteration == properties.maxIterations() || run.tools.toolCalls() >= properties.maxToolCalls();
            if (pause.isActive()) {
                fail(run, "The AI provider is paused after an account or rate-limit error; try again later", null);
                return;
            }
            if (!quota.tryReserve(provider, null)) {
                fail(run, "The daily AI quota is exhausted", null);
                return;
            }
            AiResponse turn;
            try {
                turn = provider.converse(system, finalStep ? withFinalInstruction(run.messages) : run.messages, callbacks, !finalStep);
            } catch (AiProviderException e) {
                pause.startIfNeeded(e);
                fail(run, "The LLM request failed: " + e.category() + ": " + e.getMessage(), e.usage());
                return;
            }
            store.recordUsage(claim, iteration, turn.usage(), turn.provider(), turn.model());
            if (turn.toolCalls().isEmpty() || finalStep) {
                if (turn.text().isBlank()) {
                    fail(run, "No final answer within the limits (" + properties.maxIterations() + " steps, "
                            + properties.maxToolCalls() + " tool calls)", null);
                    return;
                }
                ReliabilityAnswer answer = parser.parse(turn.text(), run.succeeded, run.references);
                store.complete(claim, answer);
                log.info("Reliability agent message {} completed after {} steps and {} tool calls", claim.id(), iteration, run.tools.toolCalls());
                return;
            }
            run.iteration = iteration;
            Map<String, Object> context = Map.of(ReliabilityDataTools.REFERENCES, run.references);
            run.messages = new ArrayList<>(guard.execute(run.messages, turn.message(), callbacks, run.tools, context));
            ToolMessages.compact(run.messages, properties.maxContextChars(), SHORTENED_RESULT);
        }
        fail(run, "No final answer within " + properties.maxIterations() + " steps", null);
    }

    /** Stores one tool call the guard decided about; returns what the model is told. */
    private String record(Run run, ToolCallRecord call) {
        ReliabilityToolCallEntity entity = new ReliabilityToolCallEntity();
        entity.setSequence(call.number());
        entity.setToolName(shorten(Optional.ofNullable(sanitizer.sanitizeMessage(call.toolName(), 64)).orElse("(none)"), 64));
        entity.setActivity(tools.activity(call.toolName(), call.known()));
        entity.setArguments(arguments(call.arguments()));
        entity.setStatus(ToolCallStatus.valueOf(call.status().name()));
        entity.setDurationMs(call.durationMs());
        switch (call.status()) {
            case SUCCEEDED -> {
                run.succeeded.add(call.number());
                run.references.addAll(tools.references(call.toolName(), call.arguments()));
                entity.setResultChars(call.resultChars());
                entity.setResultSummary(tools.sensitiveOutput(call.toolName())
                        ? "Log text was passed to the AI and is not stored (" + call.resultChars() + " characters, redacted)"
                        : bound(call.result(), properties.maxStoredResultChars()));
            }
            case FAILED -> entity.setErrorMessage(shorten(call.error(), MAX_ERROR));
            case REJECTED -> entity.setErrorMessage(shorten(call.error(), MAX_ERROR));
        }
        store.recordToolCall(run.claim, entity, run.iteration);
        return "[tool call " + call.number() + "] " + call.modelText();
    }

    /** Arguments as requested, which may be anything the model wrote: redacted and bounded before they are stored. */
    private Map<String, Object> arguments(Map<String, Object> raw) {
        Map<String, Object> stored = new LinkedHashMap<>();
        raw.entrySet().stream().limit(10).forEach(e -> {
            String key = shorten(String.valueOf(e.getKey()), 40);
            Object value = e.getValue();
            if (value instanceof Number || value instanceof Boolean) {
                stored.put(key, value);
            } else if (value instanceof List<?> list) {
                stored.put(key, list.stream().limit(5).map(v -> sanitizer.sanitizeMessage(String.valueOf(v), 253)).toList());
            } else {
                stored.put(key, sanitizer.sanitizeMessage(String.valueOf(value), 253));
            }
        });
        return stored;
    }

    /** Earlier answers of the conversation, newest kept first within half of the context budget. */
    private List<Message> context(List<ReliabilityMessageEntity> earlier) {
        List<Message> messages = new ArrayList<>();
        int budget = properties.maxContextChars() / 2;
        for (int i = earlier.size() - 1; i >= 0; i--) {
            ReliabilityMessageEntity previous = earlier.get(i);
            String answer = summary(previous.getAnswer());
            int size = previous.getQuestion().length() + answer.length();
            if (size > budget) {
                break;
            }
            budget -= size;
            messages.addFirst(new AssistantMessage(answer));
            messages.addFirst(new UserMessage(previous.getQuestion()));
        }
        return messages;
    }

    private static String summary(ReliabilityAnswer answer) {
        StringBuilder text = new StringBuilder(answer.answer());
        for (Fact fact : answer.facts()) {
            text.append("\nFact: ").append(fact.statement());
        }
        answer.conclusions().forEach(c -> text.append("\nConclusion: ").append(c));
        answer.references().stream().limit(10).forEach(r -> text.append("\nReferenced ").append(r.type()).append(' ')
                .append(r.name()).append(" in ").append(r.namespace()));
        return text.toString();
    }

    /** The conversation with the instruction to answer now, sent as part of the last user turn. */
    private static List<Message> withFinalInstruction(List<Message> messages) {
        List<Message> copy = new ArrayList<>(messages);
        if (copy.getLast() instanceof UserMessage last) {
            copy.set(copy.size() - 1, new UserMessage(last.getText() + "\n\n" + ReliabilityPrompt.FINAL_STEP));
        } else {
            copy.add(new UserMessage(ReliabilityPrompt.FINAL_STEP));
        }
        return copy;
    }

    private void fail(Run run, String error, AiUsage usage) {
        log.warn("Reliability agent message {} failed: {}", run.claim.id(), error);
        store.fail(run.claim, error, usage, run.provider.name());
    }

    private void failQuietly(Claim claim, String error) {
        // The thread may have been interrupted, but database access needs an uninterrupted one.
        Thread.interrupted();
        try {
            store.fail(claim, error, null, null);
        } catch (RuntimeException e) {
            log.warn("Reliability agent message {} could not be marked as failed; its lease will expire", claim.id());
        }
    }

    private static String bound(String text, int max) {
        String truncated = "...[truncated]";
        return text == null || text.length() <= max ? text : text.substring(0, max - truncated.length()) + truncated;
    }

    private static String shorten(String text, int max) {
        return text == null || text.length() <= max ? text : text.substring(0, max - 3) + "...";
    }
}
