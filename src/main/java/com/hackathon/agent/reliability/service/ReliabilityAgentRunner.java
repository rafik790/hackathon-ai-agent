package com.hackathon.agent.reliability.service;

import com.hackathon.agent.ai.llm.LlmConversation;
import com.hackathon.agent.ai.llm.LlmConversation.Block;
import com.hackathon.agent.ai.llm.LlmConversation.Message;
import com.hackathon.agent.ai.llm.LlmConversation.Role;
import com.hackathon.agent.ai.llm.LlmConversation.ToolCall;
import com.hackathon.agent.ai.llm.LlmConversation.ToolResult;
import com.hackathon.agent.ai.llm.LlmConversation.ToolUse;
import com.hackathon.agent.ai.llm.LlmProvider;
import com.hackathon.agent.ai.llm.LlmProviderException;
import com.hackathon.agent.ai.llm.LlmUsage;
import com.hackathon.agent.ai.service.AiQuotaService;
import com.hackathon.agent.ai.service.ProviderPause;
import com.hackathon.agent.config.MonitoringProperties;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.reliability.ReliabilityAgentProperties;
import com.hackathon.agent.reliability.agent.ReliabilityAnswerParser;
import com.hackathon.agent.reliability.agent.ReliabilityPrompt;
import com.hackathon.agent.reliability.entity.ReliabilityMessageEntity;
import com.hackathon.agent.reliability.entity.ReliabilityToolCallEntity;
import com.hackathon.agent.reliability.model.ReliabilityModel.Fact;
import com.hackathon.agent.reliability.model.ReliabilityModel.ReliabilityAnswer;
import com.hackathon.agent.reliability.model.ReliabilityModel.RunReference;
import com.hackathon.agent.reliability.model.ReliabilityModel.ToolCallStatus;
import com.hackathon.agent.reliability.service.ReliabilityAgentStore.Claim;
import com.hackathon.agent.reliability.service.ReliabilityAgentStore.LostClaimException;
import com.hackathon.agent.reliability.tool.ReliabilityTool;
import com.hackathon.agent.reliability.tool.ReliabilityToolRegistry;
import com.hackathon.agent.reliability.tool.ReliabilityToolRegistry.Outcome;
import com.hackathon.agent.reliability.tool.ReliabilityToolRegistry.Validation;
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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * Answers one question with a bounded tool-calling loop on the provider's native tool use: the model receives the
 * question, the conversation so far and the tool definitions; it answers or asks for tools; every requested tool is
 * validated and run through the registry, and its result (or the reason it was refused or failed) goes back to the
 * model, which may ask for more. The loop ends with the model's final answer or at a limit (iterations, tool calls,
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
    private final ObjectProvider<LlmProvider> providers;
    private final AiQuotaService quota;
    private final ProviderPause pause;
    private final LogSanitizer sanitizer;
    private final MonitoringProperties monitoring;
    private final ReliabilityAgentProperties properties;
    private final Clock clock;

    public ReliabilityAgentRunner(ReliabilityAgentStore store, ReliabilityToolRegistry registry, ReliabilityAnswerParser parser,
                                  ObjectProvider<LlmProvider> providers, AiQuotaService quota, ProviderPause pause,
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
        final LlmProvider provider;
        final Instant deadline;
        final List<Message> messages = new ArrayList<>();
        /** Tool name and arguments of executed calls, by tool call number, to refuse repetitions. */
        final Map<String, Integer> executed = new HashMap<>();
        final Set<Integer> succeeded = new LinkedHashSet<>();
        final List<RunReference> references = new ArrayList<>();
        int sequence;
        int toolCalls;

        Run(Claim claim, LlmProvider provider, Instant deadline) {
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
        LlmProvider provider = providers.getIfAvailable();
        if (provider == null || !provider.supportsTools()) {
            store.fail(claim, provider == null ? "AI analysis is disabled (AI_ENABLED=false); the agent needs its LLM provider"
                    : "AI provider '" + provider.name() + "' does not support tool use", null, null);
            return;
        }
        ReliabilityMessageEntity message = store.get(claim);
        Run run = new Run(claim, provider, message.getStartedAt().plus(Duration.ofSeconds(properties.timeoutSeconds())));
        run.messages.addAll(context(store.earlier(message)));
        run.messages.add(Message.user(message.getQuestion()));
        String system = ReliabilityPrompt.system(monitoring.namespaces(), clock.instant());
        List<LlmConversation.ToolDefinition> tools = registry.definitions();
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
            LlmConversation.Turn turn;
            try {
                turn = provider.converse(new LlmConversation.Request(system, finalStep ? withFinalInstruction(run.messages) : run.messages,
                        tools, !finalStep));
            } catch (LlmProviderException e) {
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
            List<Block> request = new ArrayList<>();
            if (!turn.text().isBlank()) {
                request.add(new LlmConversation.Text(turn.text()));
            }
            List<Block> results = new ArrayList<>();
            for (ToolCall call : turn.toolCalls()) {
                request.add(new ToolUse(call));
                int number = ++run.sequence;
                String content = execute(run, call, number, iteration);
                results.add(new ToolResult(call.id(), "[tool call " + number + "] " + content, !run.succeeded.contains(number)));
            }
            run.messages.add(new Message(Role.ASSISTANT, request));
            run.messages.add(new Message(Role.USER, results));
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
            validation = registry.validate(tool.get(), call.arguments());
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
        entity.setArguments(arguments(call.arguments()));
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
            messages.addFirst(Message.assistant(answer));
            messages.addFirst(Message.user(previous.getQuestion()));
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

    /** The conversation with the instruction to answer now, added to the last user turn. */
    private static List<Message> withFinalInstruction(List<Message> messages) {
        List<Message> copy = new ArrayList<>(messages);
        Message last = copy.removeLast();
        List<Block> blocks = new ArrayList<>(last.blocks());
        blocks.add(new LlmConversation.Text(ReliabilityPrompt.FINAL_STEP));
        copy.add(new Message(last.role(), blocks));
        return copy;
    }

    /** Shortens the oldest tool results until the conversation fits the context budget. */
    void compact(List<Message> messages) {
        while (size(messages) > properties.maxContextChars()) {
            boolean shortened = false;
            for (int i = 0; i < messages.size() && !shortened; i++) {
                Message message = messages.get(i);
                List<Block> blocks = new ArrayList<>(message.blocks());
                for (int j = 0; j < blocks.size(); j++) {
                    if (blocks.get(j) instanceof ToolResult result && result.content().length() > SHORTENED_RESULT + 60) {
                        blocks.set(j, new ToolResult(result.toolCallId(), result.content().substring(0, SHORTENED_RESULT)
                                + " ...[shortened to save space; the full result was shown earlier]", result.error()));
                        messages.set(i, new Message(message.role(), blocks));
                        shortened = true;
                        break;
                    }
                }
            }
            if (!shortened) {
                return;
            }
        }
    }

    private static int size(List<Message> messages) {
        int size = 0;
        for (Message message : messages) {
            for (Block block : message.blocks()) {
                size += switch (block) {
                    case LlmConversation.Text text -> text.text().length();
                    case ToolUse use -> use.call().arguments().toString().length() + 40;
                    case ToolResult result -> result.content().length();
                };
            }
        }
        return size;
    }

    private void fail(Run run, String error, LlmUsage usage) {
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
