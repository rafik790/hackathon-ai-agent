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
import com.hackathon.agent.ai.reliability.tool.ReliabilityTool;
import com.hackathon.agent.ai.reliability.tool.ReliabilityToolRegistry;
import com.hackathon.agent.ai.reliability.tool.ReliabilityToolRegistry.Outcome;
import com.hackathon.agent.ai.reliability.tool.ReliabilityToolRegistry.Validation;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * Answers one question with a bounded tool-calling loop on Spring AI's native tool calling: the model receives the
 * question, the conversation so far and the tools; it answers or asks for tools; every requested tool is validated
 * and run through the registry (never by Spring AI itself), and its result (or the reason it was refused or failed)
 * goes back to the model, which may ask for more. The loop ends with the model's final answer or at a limit (iterations, tool calls,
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
    private final ReliabilityToolRegistry registry;
    private final ReliabilityAnswerParser parser;
    private final ObjectProvider<AiClient> providers;
    private final AiQuotaService quota;
    private final ProviderPause pause;
    private final LogSanitizer sanitizer;
    private final MonitoringProperties monitoring;
    private final ReliabilityAgentProperties properties;
    private final Clock clock;

    public ReliabilityAgentRunner(ReliabilityAgentStore store, ReliabilityToolRegistry registry, ReliabilityAnswerParser parser,
                                  ObjectProvider<AiClient> providers, AiQuotaService quota, ProviderPause pause,
                                  LogSanitizer sanitizer, MonitoringProperties monitoring, ReliabilityAgentProperties properties,
                                  Clock clock) {
        this.store = store;
        this.registry = registry;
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
        final List<Message> messages = new ArrayList<>();
        /** Tool name and arguments of executed calls, by tool call number, to refuse repetitions. */
        final Map<String, Integer> executed = new HashMap<>();
        final Set<Integer> succeeded = new LinkedHashSet<>();
        final List<RunReference> references = new ArrayList<>();
        int sequence;
        int toolCalls;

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
        List<ToolCallback> tools = registry.toolCallbacks();
        log.info("Reliability agent message {} started: {} tools available", claim.id(), tools.size());

        for (int iteration = 1; iteration <= properties.maxIterations(); iteration++) {
            if (Thread.interrupted()) {
                fail(run, "The application stopped while the agent was working", null);
                return;
            }
            if (!clock.instant().isBefore(run.deadline)) {
                fail(run, "Timeout: the agent needed more than " + properties.timeoutSeconds() + " seconds; "
                        + run.toolCalls + " tool calls were made (see the activity)", null);
                return;
            }
            boolean finalStep = iteration == properties.maxIterations() || run.toolCalls >= properties.maxToolCalls();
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
                turn = provider.converse(system, finalStep ? withFinalInstruction(run.messages) : run.messages, tools, !finalStep);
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
                log.info("Reliability agent message {} completed after {} steps and {} tool calls", claim.id(), iteration, run.toolCalls);
                return;
            }
            List<ToolResponse> results = new ArrayList<>();
            for (ToolCall call : turn.toolCalls()) {
                int number = ++run.sequence;
                String content = execute(run, call, number, iteration);
                results.add(new ToolResponse(call.id(), call.name(), "[tool call " + number + "] " + content));
            }
            run.messages.add(turn.message());
            run.messages.add(ToolResponseMessage.builder().responses(results).build());
            compact(run.messages);
        }
        fail(run, "No final answer within " + properties.maxIterations() + " steps", null);
    }

    /** Validates, runs and records one requested tool; returns what the model is told. */
    private String execute(Run run, ToolCall call, int number, int iteration) {
        long started = System.nanoTime();
        Optional<ReliabilityTool> tool = registry.find(call.name());
        String refusal = null;
        Validation validation = null;
        String key = null;
        if (tool.isEmpty()) {
            refusal = "unknown tool '" + shorten(String.valueOf(call.name()), 64) + "'; available tools: "
                    + registry.tools().stream().map(ReliabilityTool::name).collect(Collectors.joining(", "));
        } else if (run.toolCalls >= properties.maxToolCalls()) {
            refusal = "the tool call budget of " + properties.maxToolCalls() + " is used up; answer with what you have";
        } else if (!clock.instant().isBefore(run.deadline)) {
            refusal = "the time limit is reached; answer with what you have";
        } else {
            validation = registry.validate(tool.get(), registry.arguments(call.arguments()));
            if (validation.error() != null) {
                refusal = validation.error();
            } else {
                key = tool.get().name() + new TreeMap<>(validation.arguments().values());
                Integer earlier = run.executed.get(key);
                if (earlier != null) {
                    refusal = "this tool was already called with the same arguments (tool call " + earlier + "); use that result";
                }
            }
        }

        ReliabilityToolCallEntity entity = new ReliabilityToolCallEntity();
        entity.setSequence(number);
        entity.setToolName(shorten(Optional.ofNullable(sanitizer.sanitizeMessage(call.name(), 64)).orElse("(none)"), 64));
        entity.setActivity(tool.map(ReliabilityTool::activity).orElse("Requested an unknown tool"));
        entity.setArguments(arguments(registry.arguments(call.arguments())));
        String content;
        if (refusal != null) {
            entity.setStatus(ToolCallStatus.REJECTED);
            entity.setErrorMessage(shorten(sanitizer.sanitizeMessage(refusal, MAX_ERROR), MAX_ERROR));
            content = "Refused: " + refusal;
        } else {
            run.toolCalls++;
            run.executed.put(key, number);
            Outcome outcome = registry.execute(tool.get(), validation.arguments());
            entity.setStatus(outcome.status());
            entity.setResultChars(outcome.resultChars());
            if (outcome.status() == ToolCallStatus.SUCCEEDED) {
                run.succeeded.add(number);
                run.references.addAll(outcome.references());
                entity.setResultSummary(outcome.stored());
            } else {
                entity.setErrorMessage(shorten(outcome.stored(), MAX_ERROR));
            }
            content = outcome.content();
        }
        entity.setDurationMs(Duration.ofNanos(System.nanoTime() - started).toMillis());
        store.recordToolCall(run.claim, entity, iteration);
        return content;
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

    /** Shortens the oldest tool results until the conversation fits the context budget. */
    void compact(List<Message> messages) {
        while (size(messages) > properties.maxContextChars()) {
            if (!shortenOldestToolResult(messages)) {
                return;
            }
        }
    }

    private static boolean shortenOldestToolResult(List<Message> messages) {
        for (int i = 0; i < messages.size(); i++) {
            if (!(messages.get(i) instanceof ToolResponseMessage message)) {
                continue;
            }
            List<ToolResponse> responses = new ArrayList<>(message.getResponses());
            for (int j = 0; j < responses.size(); j++) {
                ToolResponse response = responses.get(j);
                if (response.responseData().length() > SHORTENED_RESULT + 60) {
                    responses.set(j, new ToolResponse(response.id(), response.name(), response.responseData().substring(0, SHORTENED_RESULT)
                            + " ...[shortened to save space; the full result was shown earlier]"));
                    messages.set(i, ToolResponseMessage.builder().responses(responses).build());
                    return true;
                }
            }
        }
        return false;
    }

    private static int size(List<Message> messages) {
        int size = 0;
        for (Message message : messages) {
            switch (message) {
                case ToolResponseMessage results -> size += results.getResponses().stream().mapToInt(r -> r.responseData().length()).sum();
                case AssistantMessage answer -> {
                    size += answer.getText() == null ? 0 : answer.getText().length();
                    size += answer.getToolCalls().stream().mapToInt(call -> String.valueOf(call.arguments()).length() + 40).sum();
                }
                default -> size += message.getText() == null ? 0 : message.getText().length();
            }
        }
        return size;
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

    private static String shorten(String text, int max) {
        return text == null || text.length() <= max ? text : text.substring(0, max - 3) + "...";
    }
}
