package com.hackathon.agent.ai.reliability.tool;

import com.hackathon.agent.ai.reliability.model.ReliabilityModel.RunReference;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A predefined, read-only tool of the interactive reliability agent. The model chooses tools and proposes arguments;
 * {@link ReliabilityToolRegistry} validates them against {@link #parameters()} before {@link #execute} runs. No tool
 * writes anything, runs commands or accepts queries.
 */
public interface ReliabilityTool {

    /** Name the model uses to select the tool. */
    String name();

    /** What the tool returns and when it helps; shown to the model. */
    String description();

    /** Past-tense activity shown to users, e.g. "Retrieved PipelineRun details". */
    String activity();

    /** The only arguments the tool accepts. */
    List<Parameter> parameters();

    /** Results that may contain log text are passed to the model but stored and shown only as a summary. */
    default boolean sensitiveOutput() {
        return false;
    }

    /**
     * Checks that need more than one argument (e.g. which filters apply to a resource type); runs after every argument
     * passed its own validation.
     *
     * @return why the arguments are refused, or null
     */
    default String validate(Arguments arguments) {
        return null;
    }

    /**
     * @return plain data (maps, lists, strings, numbers, records) and the runs it refers to
     * @throws ReliabilityToolException when the requested information cannot be read
     */
    Result execute(Arguments arguments);

    record Result(Object data, List<RunReference> references) {

        public Result {
            references = references == null ? List.of() : List.copyOf(references);
        }

        public static Result of(Object data) {
            return new Result(data, List.of());
        }
    }

    /** Validated arguments. */
    record Arguments(Map<String, Object> values) {

        public String string(String name) {
            return (String) values.get(name);
        }

        public Boolean bool(String name) {
            return (Boolean) values.get(name);
        }

        /** A validated object argument; empty when it was not given. */
        @SuppressWarnings("unchecked")
        public Arguments object(String name) {
            return new Arguments((Map<String, Object>) values.getOrDefault(name, Map.of()));
        }

        public Integer integer(String name) {
            return (Integer) values.get(name);
        }

        public int integer(String name, int defaultValue) {
            Integer value = integer(name);
            return value == null ? defaultValue : value;
        }

        @SuppressWarnings("unchecked")
        public List<String> strings(String name) {
            return (List<String>) values.getOrDefault(name, List.of());
        }
    }

    enum Type {
        STRING,
        INTEGER,
        STRING_ARRAY,
        BOOLEAN,
        /** An object whose own fields are parameters; no other fields are accepted. */
        OBJECT
    }

    /**
     * One argument. Strings always have a pattern or a fixed set of values; a namespace must be monitored.
     */
    record Parameter(String name, Type type, String description, boolean required, Pattern pattern, List<String> values,
                     int min, int max, boolean namespace, List<Parameter> fields) {

        public Parameter(String name, Type type, String description, boolean required, Pattern pattern, List<String> values,
                         int min, int max, boolean namespace) {
            this(name, type, description, required, pattern, values, min, max, namespace, List.of());
        }

        /** RFC 1123 subdomain, the format of most Kubernetes object names. */
        public static final Pattern KUBERNETES_NAME = Pattern.compile("[a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?");
        /** Words for a search: letters, digits, spaces and a few separators; no quotes or wildcards. */
        public static final Pattern SEARCH_TEXT = Pattern.compile("[\\p{L}\\p{N} ._:/-]{2,80}");

        public static Parameter name(String name, String description, boolean required) {
            return new Parameter(name, Type.STRING, description, required, KUBERNETES_NAME, List.of(), 1, 253, false);
        }

        public static Parameter namespace(boolean required) {
            return new Parameter("namespace", Type.STRING, "Monitored Kubernetes namespace", required, null, List.of(), 1, 63, true);
        }

        public static Parameter choice(String name, String description, List<String> values) {
            return new Parameter(name, Type.STRING, description, false, null, List.copyOf(values), 1, 64, false);
        }

        public static Parameter text(String name, String description) {
            return new Parameter(name, Type.STRING, description, false, SEARCH_TEXT, List.of(), 2, 80, false);
        }

        public static Parameter integer(String name, String description, int min, int max) {
            return new Parameter(name, Type.INTEGER, description, false, null, List.of(), min, max, false);
        }

        public static Parameter bool(String name, String description) {
            return new Parameter(name, Type.BOOLEAN, description, false, null, List.of(), 0, 0, false);
        }

        public static Parameter object(String name, String description, List<Parameter> fields) {
            return new Parameter(name, Type.OBJECT, description, false, null, List.of(), 0, 0, false, List.copyOf(fields));
        }

        /** A string of a fixed format, e.g. a label selector; the pattern is the whole check. */
        public static Parameter pattern(String name, String description, Pattern pattern, int maxLength) {
            return new Parameter(name, Type.STRING, description, false, pattern, List.of(), 1, maxLength, false);
        }

        public static Parameter names(String name, String description, int minItems, int maxItems) {
            return new Parameter(name, Type.STRING_ARRAY, description, true, KUBERNETES_NAME, List.of(), minItems, maxItems, false);
        }
    }
}
