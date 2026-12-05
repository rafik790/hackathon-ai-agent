package com.hackathon.agent.ai.pattern.repository;

import com.hackathon.agent.ai.pattern.entity.FailurePatternAnalysisEntity;
import com.hackathon.agent.ai.pattern.model.PatternModel.PatternAnalysisStatus;
import java.time.Instant;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface FailurePatternAnalysisRepository extends JpaRepository<FailurePatternAnalysisEntity, Long> {

    /** The analysis that is queued or running; there is at most one. */
    Optional<FailurePatternAnalysisEntity> findFirstByActiveKey(String activeKey);

    Optional<FailurePatternAnalysisEntity> findFirstByStatusOrderByIdAsc(PatternAnalysisStatus status);

    Page<FailurePatternAnalysisEntity> findByStatus(PatternAnalysisStatus status, Pageable pageable);

    /** Claims a pending analysis; only one worker of all instances can succeed. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update FailurePatternAnalysisEntity a
               set a.status = com.hackathon.agent.ai.pattern.model.PatternModel.PatternAnalysisStatus.RUNNING,
                   a.claimToken = :token, a.leaseUntil = :leaseUntil, a.startedAt = :now, a.updatedAt = :now
             where a.id = :id
               and a.status = com.hackathon.agent.ai.pattern.model.PatternModel.PatternAnalysisStatus.PENDING
            """)
    int claim(@Param("id") Long id, @Param("token") String token, @Param("leaseUntil") Instant leaseUntil,
              @Param("now") Instant now);

    /** Running analyses whose worker disappeared, e.g. because the application was killed. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update FailurePatternAnalysisEntity a
               set a.status = com.hackathon.agent.ai.pattern.model.PatternModel.PatternAnalysisStatus.FAILED,
                   a.errorMessage = :message, a.activeKey = null, a.claimToken = null, a.leaseUntil = null,
                   a.completedAt = :now, a.updatedAt = :now
             where a.status = com.hackathon.agent.ai.pattern.model.PatternModel.PatternAnalysisStatus.RUNNING
               and a.leaseUntil < :now
            """)
    int failAbandoned(@Param("now") Instant now, @Param("message") String message);
}
