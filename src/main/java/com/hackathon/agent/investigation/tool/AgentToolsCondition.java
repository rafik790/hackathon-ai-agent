package com.hackathon.agent.investigation.tool;

import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;

/**
 * The read-only Kubernetes and Tekton tools exist when an agent that uses them is enabled: the agent investigation
 * ({@code agent.investigation.enabled}) or the interactive reliability agent ({@code agent.reliability.enabled}).
 * Each agent decides itself which tools it offers; the investigation's own registry, service and worker still need
 * {@code agent.investigation.enabled}.
 */
public class AgentToolsCondition extends AnyNestedCondition {

    AgentToolsCondition() {
        super(ConfigurationPhase.REGISTER_BEAN);
    }

    @ConditionalOnBooleanProperty(name = "agent.investigation.enabled")
    static class InvestigationEnabled {
    }

    @ConditionalOnBooleanProperty(name = "agent.reliability.enabled")
    static class ReliabilityAgentEnabled {
    }
}
