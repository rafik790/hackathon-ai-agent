package com.hackathon.agent.ai.investigate.agent;

import com.hackathon.agent.ai.analysis.model.FailureCategory;
import com.hackathon.agent.ai.investigate.agent.ProposedReport.ProposedEvidence;
import com.hackathon.agent.ai.investigate.agent.ProposedReport.ProposedStep;
import com.hackathon.agent.ai.investigate.agent.ProposedReport.ProposedTeamCheck;
import com.hackathon.agent.ai.investigate.model.AgentReport.OwnershipConfidence;
import com.hackathon.agent.ai.investigate.model.AgentReport.Team;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads the final report of the model and checks its structure; whether it is supported by the evidence is decided by
 * {@link AgentReportValidator}. Tools are not part of it: they are requested through native tool calls.
 */
public class AgentReportParser {

    static final int MAX_LIST = 10;

    private final JsonMapper mapper = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    /** JSON schema of a report, for providers with structured output. All fields are required. */
    public static Map<String, Object> schema() {
        Map<String, Object> text = Map.of("type", "string");
        Map<String, Object> optionalText = Map.of("type", List.of("string", "null"));
        Map<String, Object> texts = Map.of("type", "array", "items", text);
        Map<String, Object> team = Map.of("type", "string", "enum", Arrays.stream(Team.values()).map(Enum::name).toList());
        Map<String, Object> steps = Map.of("type", "array", "items", object(ordered(
                "action", text,
                "command", optionalText)));
        return object(ordered(
                "summary", text,
                "rootCause", text,
                "failureCategory", Map.of("type", "string", "enum", Arrays.stream(FailureCategory.values()).map(Enum::name).toList()),
                "confidence", Map.of("type", "number"),
                "evidence", Map.of("type", "array", "items", object(ordered(
                        "step", Map.of("type", "integer"),
                        "observation", text))),
                "recommendedActions", texts,
                "title", text,
                "ownership", object(ordered(
                        "team", team,
                        "confidence", Map.of("type", "string", "enum", Arrays.stream(OwnershipConfidence.values()).map(Enum::name).toList()),
                        "reason", text)),
                "resolutionSteps", steps,
                "otherTeamChecks", Map.of("type", "array", "items", object(ordered(
                        "team", team,
                        "request", text))),
                "verificationSteps", steps,
                "expectedOutcome", text,
                "missingInformation", texts,
                "nextDiagnosticAction", optionalText));
    }

    /**
     * @throws InvalidReportException if the answer is not a report
     */
    public ProposedReport parse(String answer) {
        JsonNode root;
        try {
            root = mapper.readTree(withoutCodeFence(answer == null ? "" : answer.strip()));
        } catch (JacksonException e) {
            throw new InvalidReportException("the answer is not valid JSON");
        }
        if (root == null || !root.isObject()) {
            throw new InvalidReportException("the answer is not a JSON object");
        }
        return report(root);
    }

    private static ProposedReport report(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new InvalidReportException("the answer is not a report");
        }
        String rootCause = text(node, "rootCause");
        if (rootCause == null) {
            throw new InvalidReportException("rootCause is required");
        }
        JsonNode confidence = node.get("confidence");
        if (confidence == null || !confidence.isNumber()) {
            throw new InvalidReportException("confidence must be a number");
        }
        List<ProposedEvidence> evidence = new ArrayList<>();
        JsonNode items = node.get("evidence");
        if (items != null && items.isArray()) {
            for (JsonNode item : items) {
                JsonNode step = item.get("step");
                String observation = text(item, "observation");
                if (step != null && step.canConvertToInt() && observation != null && evidence.size() < MAX_LIST) {
                    evidence.add(new ProposedEvidence(step.intValue(), observation));
                }
            }
        }
        JsonNode ownership = node.get("ownership");
        boolean hasOwnership = ownership != null && ownership.isObject();
        List<ProposedTeamCheck> checks = new ArrayList<>();
        for (JsonNode item : array(node, "otherTeamChecks")) {
            String request = text(item, "request");
            if (request != null && checks.size() < MAX_LIST) {
                checks.add(new ProposedTeamCheck(text(item, "team"), request));
            }
        }
        return new ProposedReport(text(node, "summary"), rootCause, text(node, "failureCategory"),
                confidence.decimalValue(), evidence, texts(node, "recommendedActions"),
                text(node, "title"),
                hasOwnership ? text(ownership, "team") : null,
                hasOwnership ? text(ownership, "confidence") : null,
                hasOwnership ? text(ownership, "reason") : null,
                steps(node, "resolutionSteps"), checks, steps(node, "verificationSteps"),
                text(node, "expectedOutcome"), texts(node, "missingInformation"), text(node, "nextDiagnosticAction"));
    }

    /** Missing or malformed lists are empty: the fields are optional for the parser, the validator fills gaps. */
    private static List<JsonNode> array(JsonNode node, String field) {
        JsonNode value = node.get(field);
        List<JsonNode> items = new ArrayList<>();
        if (value != null && value.isArray()) {
            value.forEach(item -> {
                if (item.isObject()) {
                    items.add(item);
                }
            });
        }
        return items;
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

    private static List<ProposedStep> steps(JsonNode node, String field) {
        List<ProposedStep> steps = new ArrayList<>();
        for (JsonNode item : array(node, field)) {
            String action = text(item, "action");
            if (action != null && steps.size() < MAX_LIST) {
                steps.add(new ProposedStep(action, command(item.get("command"))));
            }
        }
        return steps;
    }

    /** Commands keep their indentation (YAML) and only lose surrounding blank lines. */
    private static String command(JsonNode value) {
        if (value == null || !value.isString() || value.stringValue().isBlank()) {
            return null;
        }
        return value.stringValue().replaceAll("^\\s*\\n|\\s+$", "");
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

    /** The answer is not a usable report; the message is shown to the model so it can correct itself. */
    public static class InvalidReportException extends RuntimeException {

        public InvalidReportException(String message) {
            super(message);
        }
    }
}
