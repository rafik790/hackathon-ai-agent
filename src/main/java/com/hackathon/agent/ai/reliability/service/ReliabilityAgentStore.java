package com.hackathon.agent.ai.reliability.service;

import com.hackathon.agent.config.ai.AiUsage;
import com.hackathon.agent.ai.reliability.ReliabilityAgentProperties;
import com.hackathon.agent.ai.reliability.entity.ReliabilityMessageEntity;
import com.hackathon.agent.ai.reliability.entity.ReliabilityToolCallEntity;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.MessageStatus;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.ReliabilityAnswer;
import com.hackathon.agent.ai.reliability.repository.ReliabilityConversationRepository;
import com.hackathon.agent.ai.reliability.repository.ReliabilityMessageRepository;
import com.hackathon.agent.ai.reliability.repository.ReliabilityToolCallRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Short transactions for answering questions. A worker owns a message through its claim token; writes with another
 * token are refused, so two workers never record the same answer. No transaction is open while the model or a tool
 * runs.
 */
@Component
@ConditionalOnBooleanProperty(name = "agent.reliability.enabled")
public class ReliabilityAgentStore {

    static final String ABANDONED = "The worker stopped before the answer was finished";
    static final int MAX_ERROR = 4000;

    public record Claim(Long id, String token) {
    }

    /** The claim expired or was taken over; the worker must stop. */
    public static class LostClaimException extends RuntimeException {

        LostClaimException(Long id) {
            super("Reliability agent message " + id + " is no longer owned by this worker");
        }
    }

    private final ReliabilityConversationRepository conversations;
    private final ReliabilityMessageRepository messages;
    private final ReliabilityToolCallRepository toolCalls;
    private final ReliabilityAgentProperties properties;
    private final Clock clock;

    public ReliabilityAgentStore(ReliabilityConversationRepository conversations, ReliabilityMessageRepository messages,
                                 ReliabilityToolCallRepository toolCalls, ReliabilityAgentProperties properties, Clock clock) {
        this.conversations = conversations;
        this.messages = messages;
        this.toolCalls = toolCalls;
        this.properties = properties;
        this.clock = clock;
    }

    /** Fails abandoned answers, then claims the oldest pending question. */
    @Transactional
    public Optional<Claim> claimNext() {
        Instant now = clock.instant();
        messages.failAbandoned(now, ABANDONED);
        Optional<ReliabilityMessageEntity> next = messages.findFirstByStatusOrderByIdAsc(MessageStatus.PENDING);
        if (next.isEmpty()) {
            return Optional.empty();
        }
        String token = UUID.randomUUID().toString();
        int claimed = messages.claim(next.get().getId(), token, now.plus(Duration.ofSeconds(properties.leaseSeconds())), now);
        return claimed == 1 ? Optional.of(new Claim(next.get().getId(), token)) : Optional.empty();
    }

    @Transactional(readOnly = true)
    public ReliabilityMessageEntity get(Claim claim) {
        return owned(claim);
    }

    /** Earlier answered questions of the conversation, oldest first. */
    @Transactional(readOnly = true)
    public List<ReliabilityMessageEntity> earlier(ReliabilityMessageEntity message) {
        return messages.findByConversationIdOrderBySequenceAsc(message.getConversationId()).stream()
                .filter(m -> m.getSequence() < message.getSequence() && m.getStatus() == MessageStatus.COMPLETED && m.getAnswer() != null)
                .toList();
    }

    /** Stores a tool call together with the counters and token usage of the message. */
    @Transactional
    public void recordToolCall(Claim claim, ReliabilityToolCallEntity call, int iterations) {
        ReliabilityMessageEntity message = owned(claim);
        call.setMessageId(claim.id());
        call.setCreatedAt(clock.instant());
        toolCalls.save(call);
        message.setToolCallCount(call.getSequence());
        message.setIterations(iterations);
        message.setUpdatedAt(clock.instant());
    }

    @Transactional
    public void recordUsage(Claim claim, int iterations, AiUsage usage, String provider, String model) {
        ReliabilityMessageEntity message = owned(claim);
        message.setIterations(iterations);
        addUsage(message, usage, provider, model);
        message.setUpdatedAt(clock.instant());
    }

    @Transactional
    public void complete(Claim claim, ReliabilityAnswer answer) {
        ReliabilityMessageEntity message = owned(claim);
        message.setAnswer(answer);
        finish(message, MessageStatus.COMPLETED, null);
    }

    @Transactional
    public void fail(Claim claim, String error, AiUsage usage, String provider) {
        ReliabilityMessageEntity message = owned(claim);
        addUsage(message, usage, provider, null);
        finish(message, MessageStatus.FAILED, error);
    }

    private void finish(ReliabilityMessageEntity message, MessageStatus status, String error) {
        Instant now = clock.instant();
        message.setStatus(status);
        message.setErrorMessage(error == null || error.length() <= MAX_ERROR ? error : error.substring(0, MAX_ERROR));
        message.setClaimToken(null);
        message.setLeaseUntil(null);
        message.setCompletedAt(now);
        message.setUpdatedAt(now);
        message.setDurationMs(message.getStartedAt() == null ? null : Duration.between(message.getStartedAt(), now).toMillis());
        conversations.findById(message.getConversationId()).ifPresent(c -> c.setUpdatedAt(now));
    }

    private static void addUsage(ReliabilityMessageEntity message, AiUsage usage, String provider, String model) {
        if (usage != null) {
            message.setInputTokens(message.getInputTokens() + usage.inputTokens());
            message.setOutputTokens(message.getOutputTokens() + usage.outputTokens());
        }
        if (provider != null) {
            message.setProvider(provider.length() <= 32 ? provider : provider.substring(0, 32));
        }
        if (model != null) {
            message.setModel(model.length() <= 128 ? model : model.substring(0, 128));
        }
    }

    private ReliabilityMessageEntity owned(Claim claim) {
        ReliabilityMessageEntity message = messages.findById(claim.id()).orElseThrow(() -> new LostClaimException(claim.id()));
        if (message.getStatus() != MessageStatus.RUNNING || !claim.token().equals(message.getClaimToken())) {
            throw new LostClaimException(claim.id());
        }
        return message;
    }
}
