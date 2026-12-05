package com.hackathon.agent.ai.reliability.repository;

import com.hackathon.agent.ai.reliability.entity.ReliabilityToolCallEntity;
import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ReliabilityToolCallRepository extends JpaRepository<ReliabilityToolCallEntity, Long> {

    List<ReliabilityToolCallEntity> findByMessageIdInOrderByMessageIdAscSequenceAsc(Collection<Long> messageIds);
}
