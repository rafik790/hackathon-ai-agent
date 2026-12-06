package com.hackathon.agent.ai.pattern.agent;

import com.hackathon.agent.ai.analysis.model.FailureCategory;
import com.hackathon.agent.ai.investigate.model.AgentReport.Team;
import com.hackathon.agent.ai.pattern.model.PatternModel.PatternConfidence;
import com.hackathon.agent.ai.pattern.model.PatternModel.PatternPriority;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads the answer of the model. Lenient about missing fields: what is missing is filled or dropped by
 * {@link PatternReportBuilder}, which also decides what is supported by the data.
 */
public class PatternAnswerParser {

    static final int MAX_PATTERNS = 20;
    static final int MAX_LIST = 10;

    private final JsonMapper mapper = JsonMapper.builder().build();

    /** A pattern as the model proposed it; nothing in it is trusted yet. */
    public record ProposedPattern(List<String> groupIds, String title, String description, String failureCategory,
                                  String commonRootCause, List<String> evidence, String responsibleTeam, String teamReason,
                                  List<String> preventiveActions, String confidence, String confidenceReason, String priority) {
    }

    public record PatternAnswer(String summary, List<ProposedPattern> patterns, List<String> evidenceGaps) {
    }

    /** The answer is not a JSON object. */
    public static class InvalidAnswerException extends RuntimeException {

        public InvalidAnswerException(String message) {
            super(message);
        }
    }

    /** JSON schema of the answer, for providers with structured output. */
    public static Map<String, Object> schema() {
        Map<String, Object> text = Map.of("type", "string");
        Map<String, Object> texts = Map.of("type", "array", "items", text);
        Map<String, Object> pattern = object(ordered(
                "groupIds", texts,
                "title", text,
                "description", text,
                "failureCategory", Map.of("type", "string", "enum", Arrays.stream(FailureCategory.values()).map(Enum::name).toList()),
                "commonRootCause", text,
                "evidence", texts,
                "responsibleTeam", Map.of("type", "string", "enum", Arrays.stream(Team.values()).map(Enum::name).toList()),
                "teamReason", text,
                "preventiveActions", texts,
                "confidence", Map.of("type", "string", "enum", Arrays.stream(PatternConfidence.values()).map(Enum::name).toList()),
                "confidenceReason", text,
                "priority", Map.of("type", "string", "enum", Arrays.stream(PatternPriority.values()).map(Enum::name).toList())));
        return object(ordered(
                "summary", text,
                "patterns", Map.of("type", "array", "items", pattern),
                "evidenceGaps", texts));
    }

    /** @throws InvalidAnswerException if the answer is not a JSON object */
    public PatternAnswer parse(String answer) {
        JsonNode root;
        try {
            root = mapper.readTree(withoutCodeFence(answer == null ? "" : answer.strip()));
        } catch (JacksonException e) {
            throw new InvalidAnswerException("the answer is not valid JSON");
        }
        if (root == null || !root.isObject()) {
            throw new InvalidAnswerException("the answer is not a JSON object");
        }
        List<ProposedPattern> patterns = new ArrayList<>();
        JsonNode items = root.get("patterns");
        if (items != null && items.isArray()) {
            for (JsonNode item : items) {
                if (item.isObject() && patterns.size() < MAX_PATTERNS) {
                    patterns.add(new ProposedPattern(texts(item, "groupIds"), text(item, "title"), text(item, "description"),
                            text(item, "failureCategory"), text(item, "commonRootCause"), texts(item, "evidence"),
                            text(item, "responsibleTeam"), text(item, "teamReason"), texts(item, "preventiveActions"),
                            text(item, "confidence"), text(item, "confidenceReason"), text(item, "priority")));
                }
            }
        }
        return new PatternAnswer(text(root, "summary"), patterns, texts(root, "evidenceGaps"));
    }

    private static List<String> texts(JsonNode node, String field) {
        List<String> texts = new ArrayList<>();
        JsonNode value = node.get(field);
        if (value != null && value.isArray()) {
            for (JsonNode item : value) {
                if (item.isString() && !item.stringValue().isBlank() && texts.size() < MAX_LIST) {
                    texts.add(item.stringValue().strip());
                }
            }
        }
        return texts;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isString() && !value.stringValue().isBlank() ? value.stringValue().strip() : null;
    }

    /** Some models wrap JSON in a Markdown code block although they were told not to. */
    private static String withoutCodeFence(String answer) {
        if (!answer.startsWith("```") || !answer.endsWith("```") || answer.length() < 6) {
            return answer;
        }
        int lineEnd = answer.indexOf('\n');
        return lineEnd < 0 || lineEnd > answer.length() - 3 ? answer : answer.substring(lineEnd + 1, answer.length() - 3).strip();
    }

    private static Map<String, Object> object(Map<String, Object> properties) {
        Map<String, Object> object = new LinkedHashMap<>();
        object.put("type", "object");
        object.put("properties", properties);
        object.put("required", List.copyOf(properties.keySet()));
        object.put("additionalProperties", false);
        return object;
    }

    private static Map<String, Object> ordered(Object... keysAndValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            map.put((String) keysAndValues[i], keysAndValues[i + 1]);
        }
        return map;
    }
}
