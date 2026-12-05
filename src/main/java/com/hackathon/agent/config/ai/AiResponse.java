package com.hackathon.agent.config.ai;

import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;

/**
 * One complete answer of the model: text, tool calls, or both.
 *
 * @param message the answer as a Spring AI message, to send back in a later turn of a conversation
 * @param text    the answer text without thinking
 * @param model   model that actually answered
 */
public record AiResponse(AssistantMessage message, String text, String provider, String model, AiUsage usage) {

    public AiResponse {
        text = text == null ? "" : text;
    }

    /** Tools the model asked for; nothing in them is trusted. */
    public List<ToolCall> toolCalls() {
        return message.getToolCalls();
    }

    /** Answers may contain evidence and must never end up in application logs. */
    @Override
    public String toString() {
        return "AiResponse[text=%d chars, toolCalls=%d, provider=%s, model=%s, usage=%s]"
                .formatted(text.length(), toolCalls().size(), provider, model, usage);
    }
}
