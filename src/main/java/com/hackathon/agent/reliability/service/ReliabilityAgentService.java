package com.hackathon.agent.reliability.service;

import com.hackathon.agent.ai.llm.LlmProvider;
import com.hackathon.agent.ai.model.QuotaStatus;
import com.hackathon.agent.ai.service.AiQuotaService;
import com.hackathon.agent.dto.PageResponse;
import com.hackathon.agent.exception.ConflictException;
import com.hackathon.agent.exception.InvalidRequestException;
import com.hackathon.agent.exception.QuotaExceededException;
import com.hackathon.agent.exception.ResourceNotFoundException;
import com.hackathon.agent.reliability.ReliabilityAgentProperties;
import com.hackathon.agent.reliability.api.ReliabilityAgentDtos.AgentStatus;
import com.hackathon.agent.reliability.api.ReliabilityAgentDtos.ConversationDetail;
import com.hackathon.agent.reliability.api.ReliabilityAgentDtos.ConversationStatus;
import com.hackathon.agent.reliability.api.ReliabilityAgentDtos.ConversationSummary;
import com.hackathon.agent.reliability.api.ReliabilityAgentDtos.MessageAccepted;
import com.hackathon.agent.reliability.api.ReliabilityAgentDtos.MessageResponse;
import com.hackathon.agent.reliability.api.ReliabilityAgentDtos.ToolCallResponse;
import com.hackathon.agent.reliability.api.ReliabilityAgentDtos.ToolInfo;
import com.hackathon.agent.reliability.entity.ReliabilityConversationEntity;
import com.hackathon.agent.reliability.entity.ReliabilityMessageEntity;
import com.hackathon.agent.reliability.entity.ReliabilityToolCallEntity;
import com.hackathon.agent.reliability.model.ReliabilityModel.MessageStatus;
import com.hackathon.agent.reliability.repository.ReliabilityConversationRepository;
import com.hackathon.agent.reliability.repository.ReliabilityMessageRepository;
import com.hackathon.agent.reliability.repository.ReliabilityToolCallRepository;
import com.hackathon.agent.reliability.tool.ReliabilityToolRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Accepts questions and reads conversations. Accepting only queues a question; the worker answers it. One question per
 * conversation is answered at a time.
 */
@Service
@ConditionalOnBooleanProperty(name = "agent.reliability.enabled")
public class ReliabilityAgentService {

    static final Set<String> SORTABLE = Set.of("id", "createdAt", "updatedAt");
    static final int MAX_TITLE = 200;

    private final ReliabilityConversationRepository conversations;
    private final ReliabilityMessageRepository messages;
    private final ReliabilityToolCallRepository toolCalls;
    private final ReliabilityToolRegistry registry;
    private final ObjectProvider<LlmProvider> providers;
    private final AiQuotaService quota;
    private final ReliabilityAgentProperties properties;
    private final Clock clock;
    private final TransactionTemplate transaction;

    public ReliabilityAgentService(ReliabilityConversationRepository conversations, ReliabilityMessageRepository messages,
                                   ReliabilityToolCallRepository toolCalls, ReliabilityToolRegistry registry,
                                   ObjectProvider<LlmProvider> providers, AiQuotaService quota, ReliabilityAgentProperties properties,
                                   Clock clock, PlatformTransactionManager transactionManager) {
        this.conversations = conversations;
        this.messages = messages;
        this.toolCalls = toolCalls;
        this.registry = registry;
        this.providers = providers;
        this.quota = quota;
        this.properties = properties;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public AgentStatus status() {
        LlmProvider provider = providers.getIfAvailable();
        String reason = provider == null ? "AI analysis is disabled (AI_ENABLED=false)"
                : !provider.supportsTools() ? "AI provider '" + provider.name() + "' does not support tool use" : null;
        Map<String, Integer> limits = new LinkedHashMap<>();
        limits.put("maxIterations", properties.maxIterations());
        limits.put("maxToolCalls", properties.maxToolCalls());
        limits.put("timeoutSeconds", properties.timeoutSeconds());
        limits.put("maxQuestionChars", properties.maxQuestionChars());
        return new AgentStatus(true, reason == null, reason,
                registry.tools().stream().map(t -> new ToolInfo(t.name(), t.activity(), t.description())).toList(), limits);
    }

    /** Starts a conversation with its first question. */
    public MessageAccepted start(String question) {
        String text = validQuestion(question);
        requireProvider();
        return save(() -> {
            Instant now = clock.instant();
            ReliabilityConversationEntity conversation = new ReliabilityConversationEntity();
            conversation.setTitle(text.length() <= MAX_TITLE ? text : text.substring(0, MAX_TITLE - 3) + "...");
            conversation.setCreatedAt(now);
            conversation.setUpdatedAt(now);
            conversation = conversations.save(conversation);
            return queue(conversation, 1, text, now);
        });
    }

    /** Asks a follow-up question in a conversation whose previous question is answered. */
    public MessageAccepted followUp(long conversationId, String question) {
        String text = validQuestion(question);
        ReliabilityConversationEntity conversation = find(conversationId);
        ReliabilityMessageEntity latest = messages.findFirstByConversationIdOrderBySequenceDesc(conversationId).orElse(null);
        if (latest != null && latest.getStatus().isActive()) {
            throw new ConflictException("The agent is still answering question %d of this conversation; ask again when it is done"
                    .formatted(latest.getSequence()));
        }
        requireProvider();
        int sequence = latest == null ? 1 : latest.getSequence() + 1;
        return save(() -> {
            ReliabilityConversationEntity current = conversations.findById(conversation.getId()).orElseThrow();
            current.setUpdatedAt(clock.instant());
            return queue(current, sequence, text, clock.instant());
        });
    }

    private MessageAccepted queue(ReliabilityConversationEntity conversation, int sequence, String question, Instant now) {
        ReliabilityMessageEntity message = new ReliabilityMessageEntity();
        message.setConversationId(conversation.getId());
        message.setSequence(sequence);
        message.setQuestion(question);
        message.setStatus(MessageStatus.PENDING);
        message.setCreatedAt(now);
        message.setUpdatedAt(now);
        message = messages.saveAndFlush(message);
        conversation.setMessageCount(sequence);
        return new MessageAccepted(conversation.getId(), message.getId(), message.getStatus());
    }

    private MessageAccepted save(Supplier<MessageAccepted> work) {
        try {
            return transaction.execute(status -> work.get());
        } catch (DataIntegrityViolationException e) {
            // Another follow-up of the same conversation was accepted at the same moment.
            throw new ConflictException("Another question of this conversation was just accepted; wait for its answer");
        }
    }

    @Transactional(readOnly = true)
    public PageResponse<ConversationSummary> list(Pageable pageable) {
        for (Sort.Order order : pageable.getSort()) {
            if (!SORTABLE.contains(order.getProperty())) {
                throw new InvalidRequestException("Cannot sort by '" + order.getProperty() + "'. Sortable: "
                        + String.join(", ", SORTABLE.stream().sorted().toList()));
            }
        }
        Page<ReliabilityConversationEntity> page = conversations.findAll(pageable);
        Map<Long, MessageStatus> latest = messages.findByConversationIdInOrderBySequenceAsc(page.getContent().stream()
                        .map(ReliabilityConversationEntity::getId).toList()).stream()
                .collect(Collectors.toMap(ReliabilityMessageEntity::getConversationId, ReliabilityMessageEntity::getStatus, (a, b) -> b));
        return PageResponse.from(page, c -> new ConversationSummary(c.getId(), c.getTitle(), latest.get(c.getId()), c.getMessageCount(),
                c.getCreatedAt(), c.getUpdatedAt()));
    }

    @Transactional(readOnly = true)
    public ConversationDetail get(long conversationId) {
        ReliabilityConversationEntity conversation = find(conversationId);
        List<MessageResponse> items = messages(conversationId);
        return new ConversationDetail(conversation.getId(), conversation.getTitle(),
                items.isEmpty() ? null : items.getLast().status(), conversation.getMessageCount(), conversation.getCreatedAt(),
                conversation.getUpdatedAt(), items);
    }

    @Transactional(readOnly = true)
    public ConversationStatus conversationStatus(long conversationId) {
        ReliabilityConversationEntity conversation = find(conversationId);
        ReliabilityMessageEntity latest = messages.findFirstByConversationIdOrderBySequenceDesc(conversationId).orElse(null);
        return new ConversationStatus(conversation.getId(), latest == null ? null : latest.getStatus(),
                latest == null ? null : latest.getId(), latest != null && latest.getStatus().isActive() ? latest.getId() : null,
                conversation.getMessageCount());
    }

    @Transactional(readOnly = true)
    public List<MessageResponse> messages(long conversationId) {
        find(conversationId);
        List<ReliabilityMessageEntity> items = messages.findByConversationIdOrderBySequenceAsc(conversationId);
        Map<Long, List<ToolCallResponse>> calls = toolCalls.findByMessageIdInOrderByMessageIdAscSequenceAsc(
                        items.stream().map(ReliabilityMessageEntity::getId).toList()).stream()
                .map(ReliabilityAgentService::toResponse)
                .collect(Collectors.groupingBy(ToolCallResponse::messageId, LinkedHashMap::new, Collectors.toList()));
        return items.stream().map(m -> toResponse(m, calls.getOrDefault(m.getId(), List.of()))).toList();
    }

    /** Tool calls of a conversation, or of one of its questions, in order. */
    @Transactional(readOnly = true)
    public List<ToolCallResponse> toolCalls(long conversationId, Long messageId) {
        List<Long> ids = messages.findByConversationIdOrderBySequenceAsc(find(conversationId).getId()).stream()
                .map(ReliabilityMessageEntity::getId).filter(id -> messageId == null || id.equals(messageId)).toList();
        if (messageId != null && ids.isEmpty()) {
            throw new ResourceNotFoundException("ReliabilityAgentMessage", messageId);
        }
        return toolCalls.findByMessageIdInOrderByMessageIdAscSequenceAsc(ids).stream().map(ReliabilityAgentService::toResponse).toList();
    }

    private String validQuestion(String question) {
        if (question == null || question.isBlank()) {
            throw new InvalidRequestException("question is required");
        }
        String text = question.strip();
        if (text.length() > properties.maxQuestionChars()) {
            throw new InvalidRequestException("question must be at most " + properties.maxQuestionChars() + " characters");
        }
        return text;
    }

    private void requireProvider() {
        LlmProvider provider = providers.getIfAvailable();
        if (provider == null) {
            throw new ConflictException("The reliability agent needs AI analysis; it is disabled (AI_ENABLED=false)");
        }
        if (!provider.supportsTools()) {
            throw new ConflictException("AI provider '" + provider.name() + "' does not support tool use");
        }
        QuotaStatus status = quota.status(provider);
        if (status.isExhausted()) {
            throw new QuotaExceededException("The daily AI quota of %d invocations is exhausted; it becomes available again at %s"
                    .formatted(status.limit(), status.availableAt()), status.availableAt());
        }
    }

    private ReliabilityConversationEntity find(long id) {
        return conversations.findById(id).orElseThrow(() -> new ResourceNotFoundException("ReliabilityAgentConversation", id));
    }

    static MessageResponse toResponse(ReliabilityMessageEntity m, List<ToolCallResponse> calls) {
        return new MessageResponse(m.getId(), m.getConversationId(), m.getSequence(), m.getQuestion(), m.getStatus(), m.getAnswer(),
                m.getErrorMessage(), m.getIterations(), m.getToolCallCount(), m.getDurationMs(), m.getProvider(), m.getModel(),
                m.getInputTokens(), m.getOutputTokens(), m.getCreatedAt(), m.getStartedAt(), m.getCompletedAt(), calls);
    }

    static ToolCallResponse toResponse(ReliabilityToolCallEntity c) {
        return new ToolCallResponse(c.getId(), c.getMessageId(), c.getSequence(), c.getToolName(), c.getActivity(), c.getArguments(),
                c.getStatus(), c.getResultSummary(), c.getErrorMessage(), c.getDurationMs(), c.getCreatedAt());
    }
}
