package com.hackathon.agent.ai.reliability.repository;

import com.hackathon.agent.ai.reliability.entity.ReliabilityConversationEntity;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ReliabilityConversationRepository extends JpaRepository<ReliabilityConversationEntity, Long> {
}
