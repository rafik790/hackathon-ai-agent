package com.hackathon.agent.ai.llm;

import java.util.List;
import java.util.Map;

/**
 * Types of a multi-turn conversation with native tool use ({@link LlmProvider#converse}). They are independent of any
 * provider SDK; the provider converts them. Single-question analyses keep using {@link LlmRequest}.
 */
public final class LlmConversation {

    private LlmConversation() {
    }

    /**
     * A tool the model may ask for. The backend decides whether and how it runs.
     *
     * @param inputSchema JSON schema of the arguments (an object schema)
     */
    public record ToolDefinition(String name, String description, Map<String, Object> inputSchema) {
    }

    /** A tool the model asked for; nothing in it is trusted. */
    public record ToolCall(String id, String name, Map<String, Object> arguments) {

        public ToolCall {
            arguments = arguments == null ? Map.of() : arguments;
        }
    }

    public enum Role {
        USER,
        ASSISTANT
    }

    public sealed interface Block permits Text, ToolUse, ToolResult {
    }

    public record Text(String text) implements Block {
    }

    /** A tool call of an earlier assistant turn, sent back so the model sees its own request. */
    public record ToolUse(ToolCall call) implements Block {
    }

    /** The result of a tool call, or the reason it was refused or failed ({@code error}). */
    public record ToolResult(String toolCallId, String content, boolean error) implements Block {
    }

    public record Message(Role role, List<Block> blocks) {

        public Message {
            blocks = List.copyOf(blocks);
        }

        public static Message user(String text) {
            return new Message(Role.USER, List.of(new Text(text)));
        }

        public static Message assistant(String text) {
            return new Message(Role.ASSISTANT, List.of(new Text(text)));
        }
    }

    /**
     * @param toolsAllowed false for a final turn: the tools stay defined (earlier turns refer to them) but the model
     *                     must answer without calling one
     */
    public record Request(String systemPrompt, List<Message> messages, List<ToolDefinition> tools, boolean toolsAllowed) {

        public Request {
            messages = List.copyOf(messages);
            tools = List.copyOf(tools);
        }

        /** Prompts may contain evidence and must never end up in application logs. */
        @Override
        public String toString() {
            return "LlmConversation.Request[messages=%d, tools=%d, toolsAllowed=%s]".formatted(messages.size(), tools.size(), toolsAllowed);
        }
    }

    /**
     * One answer of the model: text, tool calls, or both.
     *
     * @param model model that actually answered
     */
    public record Turn(String text, List<ToolCall> toolCalls, String provider, String model, LlmUsage usage) {

        public Turn {
            text = text == null ? "" : text;
            toolCalls = List.copyOf(toolCalls);
        }

        @Override
        public String toString() {
            return "LlmConversation.Turn[text=%d chars, toolCalls=%d, provider=%s, model=%s, usage=%s]"
                    .formatted(text.length(), toolCalls.size(), provider, model, usage);
        }
    }
}
