package com.hackathon.agent.ai.reliability.tool;

import com.hackathon.agent.config.MonitoringProperties;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.kubernetes.tool.AgentToolException;
import com.hackathon.agent.ai.reliability.ReliabilityAgentProperties;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.RunReference;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.ToolCallStatus;
import com.hackathon.agent.ai.reliability.tool.ReliabilityTool.Arguments;
import com.hackathon.agent.ai.reliability.tool.ReliabilityTool.Parameter;
import com.hackathon.agent.ai.reliability.tool.ReliabilityTool.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * The fixed set of read-only tools of the interactive reliability agent and the only way to run them. Every request
 * is validated against the tool's parameters: unknown tools, unknown or missing arguments, wrong types, values outside
 * their pattern, range or allowed set, and namespaces that are not monitored are refused before anything runs. Results
 * are redacted and bounded.
 */
public class ReliabilityToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(ReliabilityToolRegistry.class);
    static final String TRUNCATED = "...[truncated]";
    private static final Pattern TOOL_NAME = Pattern.compile("[a-z][a-z_]{2,63}");

    private final Map<String, ReliabilityTool> tools = new LinkedHashMap<>();
    private final MonitoringProperties monitoring;
    private final LogSanitizer sanitizer;
    private final ReliabilityAgentProperties properties;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public ReliabilityToolRegistry(Collection<ReliabilityTool> tools, MonitoringProperties monitoring, LogSanitizer sanitizer,
                                   ReliabilityAgentProperties properties) {
        tools.stream().sorted(Comparator.comparing(ReliabilityTool::name)).forEach(tool -> {
            if (!TOOL_NAME.matcher(tool.name()).matches() || this.tools.put(tool.name(), tool) != null) {
                throw new IllegalStateException("Invalid or duplicate reliability tool " + tool.name());
            }
        });
        this.monitoring = monitoring;
        this.sanitizer = sanitizer;
        this.properties = properties;
    }

    public List<ReliabilityTool> tools() {
        return List.copyOf(tools.values());
    }

    public Optional<ReliabilityTool> find(String name) {
        return Optional.ofNullable(name == null ? null : tools.get(name));
    }

    /**
     * The tools as Spring AI tool callbacks for the model: strict object schemas without additional properties. A
     * callback validates and bounds its call like {@link #execute}; the agent itself runs tools through this registry
     * so that it can refuse and record every call.
     */
    public List<ToolCallback> toolCallbacks() {
        return tools.values().stream().map(this::toolCallback).toList();
    }

    private ToolCallback toolCallback(ReliabilityTool tool) {
        ToolDefinition definition = DefaultToolDefinition.builder().name(tool.name()).description(tool.description())
                .inputSchema(mapper.writeValueAsString(schema(tool))).build();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                Validation validation = validate(tool, arguments(toolInput));
                return validation.error() != null ? "Refused: " + validation.error() : execute(tool, validation.arguments()).content();
            }
        };
    }

    /** Arguments of a tool call as the model sent them, a JSON object; anything else counts as no arguments. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> arguments(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return mapper.readValue(json, Object.class) instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
        } catch (JacksonException e) {
            return Map.of();
        }
    }

    Map<String, Object> schema(ReliabilityTool tool) {
        return objectSchema(tool.parameters());
    }

    private Map<String, Object> objectSchema(List<Parameter> parameters) {
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        for (Parameter parameter : parameters) {
            properties.put(parameter.name(), propertySchema(parameter));
            if (parameter.required()) {
                required.add(parameter.name());
            }
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        schema.put("additionalProperties", false);
        return schema;
    }

    private Map<String, Object> propertySchema(Parameter parameter) {
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("description", parameter.description());
        switch (parameter.type()) {
            case INTEGER -> {
                property.put("type", "integer");
                property.put("minimum", parameter.min());
                property.put("maximum", parameter.max());
            }
            case STRING_ARRAY -> {
                property.put("type", "array");
                property.put("items", stringSchema(parameter));
                property.put("minItems", parameter.min());
                property.put("maxItems", parameter.max());
            }
            case STRING -> property.putAll(stringSchema(parameter));
            case BOOLEAN -> property.put("type", "boolean");
            case OBJECT -> property.putAll(objectSchema(parameter.fields()));
        }
        return property;
    }

    private Map<String, Object> stringSchema(Parameter parameter) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "string");
        if (parameter.namespace()) {
            schema.put("enum", monitoring.namespaces());
        } else if (!parameter.values().isEmpty()) {
            schema.put("enum", parameter.values());
        } else if (parameter.pattern() != null) {
            schema.put("pattern", "^" + parameter.pattern().pattern() + "$");
        }
        return schema;
    }

    /** Validated arguments, or why they were refused. */
    public record Validation(Arguments arguments, String error) {
    }

    public Validation validate(ReliabilityTool tool, Map<String, Object> raw) {
        Map<String, Object> values = new LinkedHashMap<>();
        String problem = fields(tool.parameters(), raw, "", values);
        if (problem != null) {
            return refused(problem);
        }
        Arguments arguments = new Arguments(values);
        String refusal = tool.validate(arguments);
        return refusal == null ? new Validation(arguments, null) : refused(refusal);
    }

    /** Validates the fields of an object into {@code values}; returns the first problem, or null. */
    private String fields(List<Parameter> parameters, Map<?, ?> raw, String prefix, Map<String, Object> values) {
        Map<String, Parameter> byName = new LinkedHashMap<>();
        parameters.forEach(p -> byName.put(p.name(), p));
        for (Object key : raw.keySet()) {
            if (!byName.containsKey(String.valueOf(key))) {
                return "unknown argument '" + prefix + shorten(String.valueOf(key), 40) + "'; allowed: "
                        + byName.keySet().stream().map(name -> prefix + name).collect(Collectors.joining(", "));
            }
        }
        for (Parameter parameter : byName.values()) {
            Object value = raw.get(parameter.name());
            String name = prefix + parameter.name();
            if (value == null) {
                if (parameter.required()) {
                    return name + " is required";
                }
                continue;
            }
            String problem = switch (parameter.type()) {
                case STRING -> stringProblem(parameter, value);
                case INTEGER -> value instanceof Number number && number.doubleValue() == Math.rint(number.doubleValue())
                        && number.longValue() >= parameter.min() && number.longValue() <= parameter.max()
                        ? null : parameter.name() + " must be an integer from " + parameter.min() + " to " + parameter.max();
                case STRING_ARRAY -> arrayProblem(parameter, value);
                case BOOLEAN -> value instanceof Boolean ? null : parameter.name() + " must be true or false";
                case OBJECT -> value instanceof Map<?, ?> ? null : parameter.name() + " must be an object";
            };
            if (problem != null) {
                return prefix.isEmpty() ? problem : prefix + problem;
            }
            if (parameter.type() == Type.OBJECT) {
                Map<String, Object> nested = new LinkedHashMap<>();
                String nestedProblem = fields(parameter.fields(), (Map<?, ?>) value, name + ".", nested);
                if (nestedProblem != null) {
                    return nestedProblem;
                }
                values.put(parameter.name(), nested);
                continue;
            }
            values.put(parameter.name(), switch (parameter.type()) {
                case INTEGER -> ((Number) value).intValue();
                case STRING -> ((String) value).trim();
                case BOOLEAN -> value;
                default -> List.copyOf((List<?>) value);
            });
        }
        return null;
    }

    private String stringProblem(Parameter parameter, Object value) {
        if (!(value instanceof String text) || text.isBlank()) {
            return parameter.name() + " must be a non-empty string";
        }
        String trimmed = text.trim();
        if (trimmed.length() > parameter.max()) {
            return parameter.name() + " must be at most " + parameter.max() + " characters";
        }
        if (parameter.namespace()) {
            return monitoring.namespaces().contains(trimmed) ? null
                    : "namespace " + shorten(trimmed, 63) + " is not monitored; allowed: " + String.join(", ", monitoring.namespaces());
        }
        if (!parameter.values().isEmpty()) {
            return parameter.values().contains(trimmed) ? null
                    : parameter.name() + " must be one of " + String.join(", ", parameter.values());
        }
        return parameter.pattern() != null && parameter.pattern().matcher(trimmed).matches() ? null
                : parameter.name() + " has an invalid format";
    }

    private String arrayProblem(Parameter parameter, Object value) {
        if (!(value instanceof List<?> list) || list.size() < parameter.min() || list.size() > parameter.max()) {
            return parameter.name() + " must be a list of " + parameter.min() + " to " + parameter.max() + " names";
        }
        for (Object item : list) {
            if (!(item instanceof String text) || !parameter.pattern().matcher(text).matches()) {
                return parameter.name() + " must contain Kubernetes object names only";
            }
        }
        return list.stream().distinct().count() == list.size() ? null : parameter.name() + " must not repeat a name";
    }

    private static Validation refused(String error) {
        return new Validation(null, "Invalid arguments: " + error);
    }

    /**
     * The outcome of one executed tool.
     *
     * @param content  sanitized result for the model, bounded by {@code maxToolResultChars}
     * @param stored   what is kept and shown: the result bounded by {@code maxStoredResultChars}, or a summary for
     *                 sensitive output
     */
    public record Outcome(ToolCallStatus status, String content, String stored, int resultChars, List<RunReference> references) {
    }

    public Outcome execute(ReliabilityTool tool, Arguments arguments) {
        try {
            ReliabilityTool.Result result = tool.execute(arguments);
            String json = mapper.writeValueAsString(sanitize(result.data()));
            String content = bound(json, properties.maxToolResultChars());
            String stored = tool.sensitiveOutput()
                    ? "Log text was passed to the AI and is not stored (" + json.length() + " characters, redacted)"
                    : bound(json, properties.maxStoredResultChars());
            return new Outcome(ToolCallStatus.SUCCEEDED, content, stored, json.length(), result.references());
        } catch (ReliabilityToolException | AgentToolException e) {
            String message = Optional.ofNullable(sanitizer.sanitizeMessage(e.getMessage(), 1000)).orElse("The tool failed");
            return new Outcome(ToolCallStatus.FAILED, "Tool failed: " + message, message, 0, List.of());
        } catch (RuntimeException e) {
            log.warn("Reliability tool {} failed unexpectedly: {}", tool.name(), e.getClass().getSimpleName());
            String message = "The tool failed unexpectedly (" + e.getClass().getSimpleName() + ")";
            return new Outcome(ToolCallStatus.FAILED, "Tool failed: " + message, message, 0, List.of());
        }
    }

    /** Redacts every text of a result; records and other objects are converted to maps first. */
    Object sanitize(Object value) {
        if (value instanceof String text) {
            return sanitizer.sanitizeMessage(text, properties.maxToolResultChars());
        }
        if (value == null || value instanceof Number || value instanceof Boolean) {
            return value;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, item) -> {
                if (item != null) {
                    result.put(String.valueOf(key), sanitize(item));
                }
            });
            return result;
        }
        if (value instanceof Collection<?> collection) {
            List<Object> result = new ArrayList<>();
            collection.forEach(item -> result.add(sanitize(item)));
            return result;
        }
        if (value instanceof Enum<?> || value instanceof java.time.temporal.TemporalAccessor || value instanceof CharSequence) {
            return sanitize(value.toString());
        }
        return sanitize(mapper.convertValue(value, Object.class));
    }

    private static String bound(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max - TRUNCATED.length()) + TRUNCATED;
    }

    private static String shorten(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }
}
