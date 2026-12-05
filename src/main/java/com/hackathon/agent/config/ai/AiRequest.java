package com.hackathon.agent.config.ai;

import java.util.Map;

/**
 * A single question to the model, answered with structured output.
 *
 * @param systemPrompt   instructions
 * @param userPrompt     data to work on
 * @param responseSchema JSON schema of the expected answer; the mock model ignores it
 */
public record AiRequest(String systemPrompt, String userPrompt, Map<String, Object> responseSchema) {

    /** Prompts contain log excerpts and must never end up in application logs. */
    @Override
    public String toString() {
        return "AiRequest[systemPrompt=%d chars, userPrompt=%d chars]".formatted(systemPrompt.length(), userPrompt.length());
    }
}
