package com.hackathon.agent.tool;

import java.util.ArrayList;
import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse;

/** Keeps a tool-calling conversation within a size budget. */
public final class ToolMessages {

    private ToolMessages() {
    }

    /**
     * Shortens the oldest tool results, one at a time, until the conversation fits; the newest results matter most for
     * the next decision.
     *
     * @param keep characters kept of a shortened result
     */
    public static void compact(List<Message> messages, int maxChars, int keep) {
        while (size(messages) > maxChars) {
            if (!shortenOldestToolResult(messages, keep)) {
                return;
            }
        }
    }

    private static boolean shortenOldestToolResult(List<Message> messages, int keep) {
        for (int i = 0; i < messages.size(); i++) {
            if (!(messages.get(i) instanceof ToolResponseMessage message)) {
                continue;
            }
            List<ToolResponse> responses = new ArrayList<>(message.getResponses());
            for (int j = 0; j < responses.size(); j++) {
                ToolResponse response = responses.get(j);
                if (response.responseData().length() > keep + 60) {
                    responses.set(j, new ToolResponse(response.id(), response.name(), response.responseData().substring(0, keep)
                            + " ...[shortened to save space; the full result was shown earlier]"));
                    messages.set(i, ToolResponseMessage.builder().responses(responses).build());
                    return true;
                }
            }
        }
        return false;
    }

    public static int size(List<Message> messages) {
        int size = 0;
        for (Message message : messages) {
            switch (message) {
                case ToolResponseMessage results -> size += results.getResponses().stream().mapToInt(r -> r.responseData().length()).sum();
                case AssistantMessage answer -> {
                    size += answer.getText() == null ? 0 : answer.getText().length();
                    size += answer.getToolCalls().stream().mapToInt(call -> String.valueOf(call.arguments()).length() + 40).sum();
                }
                default -> size += message.getText() == null ? 0 : message.getText().length();
            }
        }
        return size;
    }
}
