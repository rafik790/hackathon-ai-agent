package com.hackathon.agent.reliability.repository;

import com.hackathon.agent.reliability.entity.ReliabilityConversationEntity;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ReliabilityConversationRepository extends JpaRepository<ReliabilityConversationEntity, Long> {
}
