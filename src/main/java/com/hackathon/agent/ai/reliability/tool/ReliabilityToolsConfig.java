package com.hackathon.agent.ai.reliability.tool;

import com.hackathon.agent.ai.analysis.service.FailureAnalysisQueryService;
import com.hackathon.agent.ai.pattern.repository.FailurePatternAnalysisRepository;
import com.hackathon.agent.ai.reliability.agent.ReliabilityAnswerParser;
import com.hackathon.agent.config.MonitoringProperties;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.repository.AgentPipelineRunLookup;
import com.hackathon.agent.repository.AgentTaskRunLookup;
import com.hackathon.agent.repository.TaskRunRepository;
import com.hackathon.agent.resolution.service.ResolutionService;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * The read-only database tools of {@link ReliabilityDataTools}, registered with Spring AI. They were written for the
 * reliability agent and are shared with the pattern analysis agent, so they exist while either is enabled. Which tools
 * an agent is offered is decided by its own allowlist ({@link ReliabilityTools}, {@code PatternAgent#TOOLS}); the shared
 * Kubernetes and Tekton tools are registered by the shared tool configuration.
 */
@Configuration(proxyBeanMethods = false)
@Conditional(DatabaseToolsCondition.class)
public class ReliabilityToolsConfig {

    @Bean
    @ConditionalOnBooleanProperty(name = "agent.reliability.enabled")
    ReliabilityAnswerParser reliabilityAnswerParser(LogSanitizer sanitizer) {
        return new ReliabilityAnswerParser(sanitizer);
    }

    @Bean
    ReliabilityQueries reliabilityQueries(EntityManager entityManager) {
        return new ReliabilityQueries(entityManager);
    }

    @Bean
    ReliabilityDataTools reliabilityDataTools(ReliabilityQueries queries, ResolutionService resolutions, MonitoringProperties monitoring,
                                              AgentTaskRunLookup taskRuns, AgentPipelineRunLookup pipelineRuns,
                                              TaskRunRepository taskRunRepository, FailureAnalysisQueryService analyses,
                                              FailurePatternAnalysisRepository patterns, Clock clock) {
        return new ReliabilityDataTools(queries, resolutions, monitoring, taskRuns, pipelineRuns, taskRunRepository, analyses, patterns, clock);
    }

    /** The database tools as Spring AI tool callbacks, generated from their @Tool methods. */
    @Bean
    ToolCallbackProvider reliabilityDatabaseTools(ReliabilityDataTools tools) {
        return MethodToolCallbackProvider.builder().toolObjects(tools).build();
    }
}
