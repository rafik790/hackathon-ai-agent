package com.hackathon.agent.tool;

import com.hackathon.agent.config.MonitoringProperties;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.ElementKind;
import jakarta.validation.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.SerializationFeature;

/**
 * The only way the agents run tools. Tools are Spring AI {@code @Tool} methods, discovered through the
 * {@link ToolCallbackProvider} beans; an agent is offered only the tools it names in its allowlist, each wrapped in a
 * guard. Calls are executed by Spring AI's {@link ToolCallingManager}; the guard around each tool:
 * <ul>
 * <li>runs only inside an agent run, whose {@link ToolRun} arrives in the {@code ToolContext};</li>
 * <li>refuses calls after the run's tool budget or deadline, repeated calls, unknown or missing arguments and arguments
 * of the wrong JSON type;</li>
 * <li>lets the tool's own Bean Validation constraints (resource names, monitored namespaces, ranges) reject the rest:
 * the tool beans are {@code @Validated}, so the constraints hold for every invocation;</li>
 * <li>runs the tool within the run's per-tool timeout, if it has one;</li>
 * <li>classifies the outcome (succeeded, failed, refused), redacts and bounds the result and has the agent record it.</li>
 * </ul>
 * Why a guard instead of Spring AI's automatic execution: automatic execution would run tools with no budget, no
 * refusal record and no redaction, and would loop inside one model request, bypassing the quota reserved for each
 * request. The guard and a fallback resolver for unknown tool names are the only extensions.
 */
public class ToolGuard {

    private static final Logger log = LoggerFactory.getLogger(ToolGuard.class);

    /** Key of the {@link ToolRun} in the {@code ToolContext}. */
    public static final String RUN = "agent.toolRun";
    static final String TRUNCATED = "...[truncated]";
    static final int MAX_ERROR = 2000;

    private final Map<String, ToolCallback> tools = new LinkedHashMap<>();
    private final MonitoringProperties monitoring;
    private final LogSanitizer sanitizer;
    private final ToolCallingManager manager;
    /** Writes results in the tools' own order. */
    private final JsonMapper mapper = JsonMapper.builder().build();
    /** Writes the canonical arguments by which repeated calls are recognized. */
    private final JsonMapper canonical = JsonMapper.builder().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();

    public ToolGuard(Collection<ToolCallbackProvider> providers, MonitoringProperties monitoring, LogSanitizer sanitizer) {
        for (ToolCallbackProvider provider : providers) {
            for (ToolCallback tool : provider.getToolCallbacks()) {
                if (tools.put(tool.getToolDefinition().name(), tool) != null) {
                    throw new IllegalStateException("Duplicate tool " + tool.getToolDefinition().name());
                }
            }
        }
        this.monitoring = monitoring;
        this.sanitizer = sanitizer;
        // Limits are the run's budget, enforced and recorded by the guard; the manager's own limits are not used.
        this.manager = DefaultToolCallingManager.builder()
                .unlimitedCallsPerTool()
                .unlimitedTotalToolCalls()
                .resolutionFallbackEnabled(true)
                .toolCallbackResolver(this::unknownTool)
                .build();
    }

    /** Names of all tools defined by @Tool methods, approved for an agent or not. */
    public List<String> definedTools() {
        return List.copyOf(tools.keySet());
    }

    /**
     * The guarded tools of an allowlist, in its order. A name without a tool (its component is not active) is left out.
     */
    public List<ToolCallback> approved(Collection<String> names) {
        List<ToolCallback> approved = new ArrayList<>();
        for (String name : names) {
            ToolCallback tool = tools.get(name);
            if (tool == null) {
                log.warn("Tool {} is approved but not available; it is left out", name);
            } else {
                approved.add(new GuardedTool(tool, definition(tool.getToolDefinition())));
            }
        }
        return List.copyOf(approved);
    }

    /**
     * Runs the tool calls of one model turn through Spring AI's tool calling manager.
     *
     * @param history the conversation the model answered, without the system prompt
     * @param context additional {@code ToolContext} entries for tools that take one
     * @return the conversation followed by the model's turn and the tool results
     */
    public List<Message> execute(List<Message> history, AssistantMessage turn, List<ToolCallback> approved, ToolRun run,
                                 Map<String, Object> context) {
        Map<String, Object> toolContext = new LinkedHashMap<>(context);
        toolContext.put(RUN, run);
        Prompt prompt = new Prompt(history, ToolCallingChatOptions.builder().toolCallbacks(approved).toolContext(toolContext).build());
        return manager.executeToolCalls(prompt, new ChatResponse(List.of(new Generation(turn)))).conversationHistory();
    }

    /** Redacts every text of a value and writes it as JSON of at most {@code maxChars}, like a tool result. */
    public String format(Object value, int maxChars) {
        return bound(mapper.writeValueAsString(sanitize(value, maxChars)), maxChars);
    }

    /** The generated definition, with the monitored namespaces as allowed values of a namespace argument. */
    private ToolDefinition definition(ToolDefinition generated) {
        Map<String, Object> schema = object(mapper.readValue(generated.inputSchema(), Object.class));
        // Configuration cannot appear in an annotation. Without the list the model asks for other namespaces, which
        // are refused only after a wasted tool call (seen live).
        if (object(schema.get("properties")).get("namespace") instanceof Map<?, ?> namespace) {
            @SuppressWarnings("unchecked")
            Map<String, Object> property = (Map<String, Object>) namespace;
            property.put("enum", monitoring.namespaces());
        }
        return DefaultToolDefinition.builder().name(generated.name()).description(generated.description())
                .inputSchema(mapper.writeValueAsString(schema)).build();
    }

    /** A tool name the model invented: refused and recorded like any other call. */
    private ToolCallback unknownTool(String name) {
        ToolDefinition definition = DefaultToolDefinition.builder().name(name).description("unknown").inputSchema("{}").build();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                return call(toolInput, null);
            }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                ToolRun run = run(toolContext);
                return run.record(new ToolCallRecord(run.nextNumber(), name, false, arguments(toolInput), ToolCallRecord.Status.REJECTED,
                        null, 0, sanitizer.sanitizeMessage("Unknown tool '" + shorten(name, 64) + "'; available tools: "
                        + String.join(", ", run.approved()), MAX_ERROR), 0));
            }
        };
    }

    private static ToolRun run(ToolContext context) {
        if (context == null || !(context.getContext().get(RUN) instanceof ToolRun run)) {
            throw new IllegalStateException("Agent tools run only inside an agent run");
        }
        return run;
    }

    /** An approved tool: Spring AI's method callback behind the guard. */
    private final class GuardedTool implements ToolCallback {

        private final ToolCallback tool;
        private final ToolDefinition definition;
        private final Map<String, Object> schema;

        GuardedTool(ToolCallback tool, ToolDefinition definition) {
            this.tool = tool;
            this.definition = definition;
            this.schema = object(mapper.readValue(tool.getToolDefinition().inputSchema(), Object.class));
        }

        @Override
        public ToolDefinition getToolDefinition() {
            return definition;
        }

        @Override
        public String call(String toolInput) {
            return call(toolInput, null);
        }

        @Override
        public String call(String toolInput, ToolContext toolContext) {
            ToolRun run = run(toolContext);
            long started = System.nanoTime();
            int number = run.nextNumber();
            String name = definition.name();
            Map<String, Object> raw = arguments(toolInput);
            Map<String, Object> arguments = new LinkedHashMap<>();
            String refusal = run.limitReached();
            if (refusal == null) {
                refusal = toolInput != null && !toolInput.isBlank() && !toolInput.strip().startsWith("{")
                        ? "Invalid arguments: the arguments must be a JSON object"
                        : Optional.ofNullable(conform(schema, raw, "", arguments)).map(p -> "Invalid arguments: " + p).orElse(null);
            }
            String key = name + canonical.writeValueAsString(arguments);
            Integer earlier = refusal == null ? run.earlier(key) : null;
            if (earlier != null) {
                refusal = "this tool was already called with the same arguments (call " + earlier + "); use that result";
            }
            if (refusal != null) {
                return run.record(new ToolCallRecord(number, name, true, raw, ToolCallRecord.Status.REJECTED, null, 0,
                        sanitizer.sanitizeMessage(refusal, MAX_ERROR), elapsed(started)));
            }

            ToolCallRecord.Status status;
            String result = null;
            int resultChars = 0;
            String error = null;
            try {
                String output = invoke(tool, mapper.writeValueAsString(arguments), toolContext, run.toolTimeout());
                String json = mapper.writeValueAsString(sanitize(mapper.readValue(output, Object.class), run.maxResultChars()));
                resultChars = json.length();
                result = bound(json, run.maxResultChars());
                status = ToolCallRecord.Status.SUCCEEDED;
            } catch (ToolExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                error = invalidArguments(cause);
                status = error != null ? ToolCallRecord.Status.REJECTED : ToolCallRecord.Status.FAILED;
                if (error == null) {
                    error = failure(name, cause);
                }
            } catch (RuntimeException e) {
                error = invalidArguments(e);
                status = error != null ? ToolCallRecord.Status.REJECTED : ToolCallRecord.Status.FAILED;
                if (error == null) {
                    error = failure(name, e);
                }
            }
            if (status != ToolCallRecord.Status.REJECTED) {
                run.executed(key, number);
            }
            return run.record(new ToolCallRecord(number, name, true, raw, status, result, resultChars,
                    error == null ? null : shorten(sanitizer.sanitizeMessage(error, MAX_ERROR), MAX_ERROR), elapsed(started)));
        }
    }

    /**
     * Runs the tool, within {@code timeout} when one is given: on a virtual thread that is interrupted when the time is
     * up. The tool's exceptions are rethrown as they are.
     */
    private static String invoke(ToolCallback tool, String arguments, ToolContext context, Duration timeout) {
        if (timeout == null) {
            return tool.call(arguments, context);
        }
        FutureTask<String> task = new FutureTask<>(() -> tool.call(arguments, context));
        Thread.ofVirtual().name("agent-tool-" + tool.getToolDefinition().name()).start(task);
        try {
            return task.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            task.cancel(true);
            throw new AgentToolException("The tool did not finish within " + timeout.toSeconds() + " seconds");
        } catch (InterruptedException e) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            throw new AgentToolException("The tool was interrupted");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new AgentToolException("The tool failed: " + e.getCause().getClass().getSimpleName());
        }
    }

    /** Why the tool refused its arguments, or null when the exception is a failure of the tool. */
    private String invalidArguments(Throwable error) {
        if (error instanceof ConstraintViolationException violations) {
            return "Invalid arguments: " + violations.getConstraintViolations().stream().map(ToolGuard::violation).sorted()
                    .collect(Collectors.joining("; "));
        }
        if (error instanceof ToolArgumentException) {
            return "Invalid arguments: " + error.getMessage();
        }
        if (error instanceof JacksonException) {
            return "Invalid arguments: a value has the wrong type";
        }
        return null;
    }

    private static String violation(ConstraintViolation<?> violation) {
        List<String> names = new ArrayList<>();
        for (Path.Node node : violation.getPropertyPath()) {
            if (node.getKind() != ElementKind.METHOD && node.getName() != null) {
                names.add(node.getName());
            }
        }
        String field = String.join(".", names);
        String leaf = names.isEmpty() ? "" : names.getLast();
        return field.isEmpty() || violation.getMessage().startsWith(leaf + " ") ? violation.getMessage() : field + " " + violation.getMessage();
    }

    private static String failure(String tool, Throwable error) {
        if (error instanceof AgentToolException) {
            return Optional.ofNullable(error.getMessage()).orElse("The tool failed");
        }
        log.warn("Tool {} failed unexpectedly: {}", tool, error.getClass().getSimpleName());
        return "The tool failed unexpectedly: " + error.getClass().getSimpleName();
    }

    /**
     * Copies the arguments that match the schema into {@code values}, with strings trimmed; returns the first problem.
     * Only structure and JSON types are checked here; values are checked by the tool's constraints.
     */
    private String conform(Map<String, Object> schema, Map<?, ?> raw, String prefix, Map<String, Object> values) {
        Map<String, Object> properties = object(schema.get("properties"));
        for (Object key : raw.keySet()) {
            if (!properties.containsKey(String.valueOf(key))) {
                return "unknown argument '" + prefix + shorten(String.valueOf(key), 40) + "'; allowed: "
                        + properties.keySet().stream().map(name -> prefix + name).collect(Collectors.joining(", "));
            }
        }
        List<?> required = schema.get("required") instanceof List<?> list ? list : List.of();
        for (Map.Entry<String, Object> property : properties.entrySet()) {
            String name = prefix + property.getKey();
            Object value = raw.get(property.getKey());
            if (value == null) {
                if (required.contains(property.getKey())) {
                    return name + " is required";
                }
                continue;
            }
            Map<String, Object> type = object(property.getValue());
            String problem = switch (String.valueOf(type.get("type"))) {
                case "string" -> !(value instanceof String text) || text.isBlank() ? name + " must be a non-empty string"
                        : type.get("enum") instanceof List<?> allowed && !allowed.contains(text.strip())
                        ? name + " must be one of " + allowed.stream().map(String::valueOf).collect(Collectors.joining(", ")) : null;
                case "integer" -> value instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue()) ? null : name + " must be an integer";
                case "number" -> value instanceof Number ? null : name + " must be a number";
                case "boolean" -> value instanceof Boolean ? null : name + " must be true or false";
                case "array" -> value instanceof List<?> ? null : name + " must be a list";
                case "object" -> value instanceof Map<?, ?> ? null : name + " must be an object";
                default -> null;
            };
            if (problem != null) {
                return problem;
            }
            if (value instanceof Map<?, ?> nested) {
                Map<String, Object> nestedValues = new LinkedHashMap<>();
                String nestedProblem = conform(type, nested, name + ".", nestedValues);
                if (nestedProblem != null) {
                    return nestedProblem;
                }
                values.put(property.getKey(), nestedValues);
            } else {
                values.put(property.getKey(), value instanceof String text ? text.strip() : value);
            }
        }
        return null;
    }

    /** Arguments as the model sent them; anything but a JSON object counts as none. */
    private Map<String, Object> arguments(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return object(mapper.readValue(json, Object.class));
        } catch (JacksonException e) {
            return Map.of();
        }
    }

    /** Redacts every text of a result; empty values are left out. */
    private Object sanitize(Object value, int maxChars) {
        if (value instanceof String text) {
            return sanitizer.sanitizeMessage(text, maxChars);
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, item) -> {
                if (item != null) {
                    result.put(String.valueOf(key), sanitize(item, maxChars));
                }
            });
            return result;
        }
        if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>();
            list.forEach(item -> result.add(sanitize(item, maxChars)));
            return result;
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static String bound(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max - TRUNCATED.length()) + TRUNCATED;
    }

    private static String shorten(String text, int max) {
        return text == null || text.length() <= max ? text : text.substring(0, max) + "...";
    }

    private static long elapsed(long startedNanos) {
        return Duration.ofNanos(System.nanoTime() - startedNanos).toMillis();
    }
}
