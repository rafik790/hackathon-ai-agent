package com.hackathon.agent.tool;

import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;

/**
 * The shared tool infrastructure (the {@link ToolGuard} and the read-only Kubernetes and Tekton tools) exists when an
 * agent that uses tools is enabled: the agent investigation ({@code agent.investigation.enabled}), the interactive
 * reliability agent ({@code agent.reliability.enabled}) or the pattern analysis agent ({@code agent.patterns.enabled}).
 * A tool existing does not make it available: each agent offers only the tools of its own allowlist.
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

    @ConditionalOnBooleanProperty(name = "agent.patterns.enabled")
    static class PatternAgentEnabled {
    }
}
