package com.hackathon.agent.ai.reliability.repository;

import com.hackathon.agent.ai.reliability.entity.ReliabilityMessageEntity;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.MessageStatus;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ReliabilityMessageRepository extends JpaRepository<ReliabilityMessageEntity, Long> {

    List<ReliabilityMessageEntity> findByConversationIdOrderBySequenceAsc(Long conversationId);

    List<ReliabilityMessageEntity> findByConversationIdInOrderBySequenceAsc(Collection<Long> conversationIds);

    Optional<ReliabilityMessageEntity> findFirstByStatusOrderByIdAsc(MessageStatus status);

    Optional<ReliabilityMessageEntity> findFirstByConversationIdOrderBySequenceDesc(Long conversationId);

    /** Claims a pending message; only one worker of all instances can succeed. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update ReliabilityMessageEntity m
               set m.status = com.hackathon.agent.ai.reliability.model.ReliabilityModel.MessageStatus.RUNNING,
                   m.claimToken = :token, m.leaseUntil = :leaseUntil, m.startedAt = :now, m.updatedAt = :now
             where m.id = :id
               and m.status = com.hackathon.agent.ai.reliability.model.ReliabilityModel.MessageStatus.PENDING
            """)
    int claim(@Param("id") Long id, @Param("token") String token, @Param("leaseUntil") Instant leaseUntil, @Param("now") Instant now);

    /** Running answers whose worker disappeared, e.g. because the application was killed. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update ReliabilityMessageEntity m
               set m.status = com.hackathon.agent.ai.reliability.model.ReliabilityModel.MessageStatus.FAILED,
                   m.errorMessage = :message, m.claimToken = null, m.leaseUntil = null, m.completedAt = :now, m.updatedAt = :now
             where m.status = com.hackathon.agent.ai.reliability.model.ReliabilityModel.MessageStatus.RUNNING
               and m.leaseUntil < :now
            """)
    int failAbandoned(@Param("now") Instant now, @Param("message") String message);
}
