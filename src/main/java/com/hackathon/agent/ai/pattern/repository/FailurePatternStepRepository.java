package com.hackathon.agent.ai.pattern.repository;

import com.hackathon.agent.ai.pattern.entity.FailurePatternStepEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FailurePatternStepRepository extends JpaRepository<FailurePatternStepEntity, Long> {

    List<FailurePatternStepEntity> findByAnalysisIdOrderByStepNumberAsc(Long analysisId);
}
