package com.hackathon.agent.ai.reliability.agent;

import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.ai.investigate.agent.AgentReportValidator;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.Fact;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.ReliabilityAnswer;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.RunReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns the model's final text into an answer the evidence supports. A fact counts only when it cites at least one
 * successful tool call of this answer; otherwise it becomes an unverified conclusion. Run references come from tool
 * results, never from the model's text. Texts are redacted and bounded; destructive recommendations are removed.
 */
public class ReliabilityAnswerParser {

    static final int MAX_ANSWER = 4000;
    static final int MAX_ITEM = 1000;
    static final int MAX_ITEMS = 15;
    static final int MAX_REFERENCES = 30;
    static final String NO_EVIDENCE = "No tool returned data for this question, so the answer is not backed by evidence.";
    static final String UNSTRUCTURED = "The answer was not in the expected structure; its statements are not linked to tool results.";

    private final JsonMapper mapper = JsonMapper.builder().build();
    private final LogSanitizer sanitizer;

    public ReliabilityAnswerParser(LogSanitizer sanitizer) {
        this.sanitizer = sanitizer;
    }

    /**
     * @param succeeded  numbers of the successful tool calls of this answer
     * @param references runs returned by those tool calls
     */
    public ReliabilityAnswer parse(String text, Set<Integer> succeeded, List<RunReference> references) {
        List<RunReference> refs = references.stream().distinct().limit(MAX_REFERENCES).toList();
        JsonNode root = json(text);
        if (root == null) {
            List<String> missing = new ArrayList<>(List.of(UNSTRUCTURED));
            if (succeeded.isEmpty()) {
                missing.add(NO_EVIDENCE);
            }
            return new ReliabilityAnswer(clean(text, MAX_ANSWER).orElse("The agent gave no answer."), List.of(), List.of(), List.of(),
                    missing, refs);
        }
        List<Fact> facts = new ArrayList<>();
        List<String> conclusions = new ArrayList<>();
        JsonNode items = root.get("facts");
        if (items != null && items.isArray()) {
            for (JsonNode item : items) {
                Optional<String> statement = clean(item.isString() ? item.stringValue() : text(item, "statement"), MAX_ITEM);
                if (statement.isEmpty()) {
                    continue;
                }
                List<Integer> cited = new ArrayList<>();
                JsonNode calls = item.get("toolCalls");
                if (calls != null && calls.isArray()) {
                    calls.forEach(call -> {
                        if (call.canConvertToInt() && succeeded.contains(call.intValue()) && !cited.contains(call.intValue())) {
                            cited.add(call.intValue());
                        }
                    });
                }
                if (cited.isEmpty()) {
                    conclusions.add("Unverified (not backed by a successful tool call): " + statement.get());
                } else if (facts.size() < MAX_ITEMS) {
                    facts.add(new Fact(statement.get(), List.copyOf(cited)));
                }
            }
        }
        conclusions.addAll(texts(root, "conclusions"));
        List<String> recommendations = texts(root, "recommendations").stream().filter(r -> !AgentReportValidator.isUnsafe(r)).toList();
        List<String> missing = new ArrayList<>(texts(root, "missingEvidence"));
        if (succeeded.isEmpty() && !missing.contains(NO_EVIDENCE)) {
            missing.add(NO_EVIDENCE);
        }
        String answer = clean(text(root, "answer"), MAX_ANSWER).orElse("The agent did not state a direct answer.");
        return new ReliabilityAnswer(answer, List.copyOf(facts), conclusions.stream().limit(MAX_ITEMS).toList(), recommendations,
                missing.stream().limit(MAX_ITEMS).toList(), refs);
    }

    /** The JSON object in the text, also when it is wrapped in a code fence or follows a sentence. */
    private JsonNode json(String text) {
        if (text == null) {
            return null;
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            JsonNode node = mapper.readTree(text.substring(start, end + 1));
            return node != null && node.isObject() ? node : null;
        } catch (JacksonException e) {
            return null;
        }
    }

    private List<String> texts(JsonNode node, String field) {
        List<String> texts = new ArrayList<>();
        JsonNode value = node.get(field);
        if (value != null && value.isArray()) {
            for (JsonNode item : value) {
                if (item.isString() && texts.size() < MAX_ITEMS) {
                    clean(item.stringValue(), MAX_ITEM).ifPresent(texts::add);
                }
            }
        }
        return texts;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isString() ? value.stringValue() : null;
    }

    private Optional<String> clean(String text, int max) {
        return Optional.ofNullable(sanitizer.sanitizeMessage(text, max)).map(String::strip).filter(s -> !s.isEmpty());
    }
}
