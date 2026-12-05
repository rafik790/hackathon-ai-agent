package com.hackathon.agent.ai.investigate.repository;

import com.hackathon.agent.ai.investigate.entity.AgentInvestigationStepEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AgentInvestigationStepRepository extends JpaRepository<AgentInvestigationStepEntity, Long> {

    List<AgentInvestigationStepEntity> findByInvestigationIdOrderByStepNumber(Long investigationId);
}
