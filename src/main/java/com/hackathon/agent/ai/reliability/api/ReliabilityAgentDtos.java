package com.hackathon.agent.ai.reliability.api;

import com.hackathon.agent.ai.reliability.model.ReliabilityModel.MessageStatus;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.ReliabilityAnswer;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.ToolCallStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Request and response bodies of {@code /api/v1/reliability-agent}. */
public final class ReliabilityAgentDtos {

    private ReliabilityAgentDtos() {
    }

    @Schema(description = "A question in natural language")
    public record QuestionRequest(@Schema(example = "Which PipelineRuns failed because of image pull errors?") String question) {
    }

    /** The question was queued; poll the conversation for its answer. */
    public record MessageAccepted(Long conversationId, Long messageId, MessageStatus status) {
    }

    /**
     * @param enabled   whether the feature is switched on ({@code INTERACTIVE_RELIABILITY_AGENT_ENABLED})
     * @param available whether questions can be answered: enabled, AI enabled and a provider with tool use
     */
    public record AgentStatus(boolean enabled, boolean available, String reason, List<ToolInfo> tools, Map<String, Integer> limits) {
    }

    public record ToolInfo(String name, String activity, String description) {
    }

    /** @param status status of the latest question */
    public record ConversationSummary(Long id, String title, MessageStatus status, int messageCount, Instant createdAt, Instant updatedAt) {
    }

    /** @param activeMessageId the question being answered, if any */
    public record ConversationStatus(Long conversationId, MessageStatus status, Long latestMessageId, Long activeMessageId,
                                     int messageCount) {
    }

    public record ConversationDetail(Long id, String title, MessageStatus status, int messageCount, Instant createdAt,
                                     Instant updatedAt, List<MessageResponse> messages) {
    }

    /**
     * @param answer       validated answer once COMPLETED
     * @param errorMessage why a FAILED question has no answer
     */
    public record MessageResponse(Long id, Long conversationId, int sequence, String question, MessageStatus status,
                                  ReliabilityAnswer answer, String errorMessage, int iterations, int toolCallCount, Long durationMs,
                                  String provider, String model, int inputTokens, int outputTokens, Instant createdAt,
                                  Instant startedAt, Instant completedAt, List<ToolCallResponse> toolCalls) {
    }

    /**
     * @param resultSummary redacted and bounded result; for logs only a description
     */
    public record ToolCallResponse(Long id, Long messageId, int sequence, String toolName, String activity, Map<String, Object> arguments,
                                   ToolCallStatus status, String resultSummary, String errorMessage, Long durationMs, Instant createdAt) {
    }
}
