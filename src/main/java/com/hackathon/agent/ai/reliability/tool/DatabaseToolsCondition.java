package com.hackathon.agent.ai.reliability.tool;

import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;

/** The database tools exist while an agent that uses them is enabled: the reliability agent or the pattern agent. */
public class DatabaseToolsCondition extends AnyNestedCondition {

    DatabaseToolsCondition() {
        super(ConfigurationPhase.REGISTER_BEAN);
    }

    @ConditionalOnBooleanProperty(name = "agent.reliability.enabled")
    static class ReliabilityAgentEnabled {
    }

    @ConditionalOnBooleanProperty(name = "agent.patterns.enabled")
    static class PatternAgentEnabled {
    }
}
