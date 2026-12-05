package com.hackathon.agent.ai.reliability.api;

import com.hackathon.agent.dto.ErrorResponse;
import com.hackathon.agent.dto.PageResponse;
import com.hackathon.agent.exception.ConflictException;
import com.hackathon.agent.ai.reliability.api.ReliabilityAgentDtos.AgentStatus;
import com.hackathon.agent.ai.reliability.api.ReliabilityAgentDtos.ConversationDetail;
import com.hackathon.agent.ai.reliability.api.ReliabilityAgentDtos.ConversationStatus;
import com.hackathon.agent.ai.reliability.api.ReliabilityAgentDtos.ConversationSummary;
import com.hackathon.agent.ai.reliability.api.ReliabilityAgentDtos.MessageAccepted;
import com.hackathon.agent.ai.reliability.api.ReliabilityAgentDtos.MessageResponse;
import com.hackathon.agent.ai.reliability.api.ReliabilityAgentDtos.QuestionRequest;
import com.hackathon.agent.ai.reliability.api.ReliabilityAgentDtos.ToolCallResponse;
import com.hackathon.agent.ai.reliability.service.ReliabilityAgentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Interactive reliability agent. Always registered: {@code /status} tells clients whether the feature is enabled, and
 * every other endpoint answers 409 while it is disabled. There is no endpoint that changes anything but conversations.
 */
@RestController
@RequestMapping("/api/v1/reliability-agent")
@Tag(name = "Interactive reliability agent", description = "Read-only AI agent that answers questions about the monitored Tekton environment with backend tools")
public class ReliabilityAgentController {

    static final String DISABLED = "The interactive reliability agent is disabled; set INTERACTIVE_RELIABILITY_AGENT_ENABLED=true to use it";

    private final ObjectProvider<ReliabilityAgentService> service;

    public ReliabilityAgentController(ObjectProvider<ReliabilityAgentService> service) {
        this.service = service;
    }

    @GetMapping("/status")
    @Operation(summary = "Feature status", description = "Whether the agent is enabled and available, its tools and limits. Always 200.")
    public AgentStatus status() {
        ReliabilityAgentService available = service.getIfAvailable();
        return available == null ? new AgentStatus(false, false, DISABLED, List.of(), Map.of()) : available.status();
    }

    @PostMapping("/conversations")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Ask a question", description = "Starts a conversation and queues its first question; the agent answers in the background.")
    @ApiResponse(responseCode = "400", description = "Missing or too long question", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "409", description = "Feature or AI disabled, or provider without tool use", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "429", description = "The daily AI quota is exhausted", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public MessageAccepted start(@RequestBody QuestionRequest request) {
        return service().start(request == null ? null : request.question());
    }

    @PostMapping("/conversations/{conversationId}/messages")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Ask a follow-up question", description = "Queues a question in an existing conversation; earlier answers are context.")
    @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "409", description = "The previous question is still being answered", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public MessageAccepted followUp(@PathVariable long conversationId, @RequestBody QuestionRequest request) {
        return service().followUp(conversationId, request == null ? null : request.question());
    }

    @GetMapping("/conversations")
    @Operation(summary = "List conversations", description = "Paginated, most recently updated first.")
    public PageResponse<ConversationSummary> list(
            @ParameterObject @PageableDefault(size = 20, sort = "updatedAt", direction = Sort.Direction.DESC) Pageable pageable) {
        return service().list(pageable);
    }

    @GetMapping("/conversations/{conversationId}")
    @Operation(summary = "Get a conversation", description = "All questions with their answers and tool calls.")
    @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public ConversationDetail get(@PathVariable long conversationId) {
        return service().get(conversationId);
    }

    @GetMapping("/conversations/{conversationId}/status")
    @Operation(summary = "Conversation status", description = "Status of the latest question, for polling.")
    @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public ConversationStatus conversationStatus(@PathVariable long conversationId) {
        return service().conversationStatus(conversationId);
    }

    @GetMapping("/conversations/{conversationId}/messages")
    @Operation(summary = "Questions and answers", description = "In order, each with its tool calls.")
    @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public List<MessageResponse> messages(@PathVariable long conversationId) {
        return service().messages(conversationId);
    }

    @GetMapping("/conversations/{conversationId}/tool-calls")
    @Operation(summary = "Tool-call activity", description = "Every tool the agent asked for, with status and a redacted result summary.")
    @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public List<ToolCallResponse> toolCalls(@PathVariable long conversationId, @RequestParam(required = false) Long messageId) {
        return service().toolCalls(conversationId, messageId);
    }

    private ReliabilityAgentService service() {
        ReliabilityAgentService available = service.getIfAvailable();
        if (available == null) {
            throw new ConflictException(DISABLED);
        }
        return available;
    }
}
