package com.hackathon.agent.ai.reliability;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Interactive reliability agent settings ({@code agent.reliability.*}). Disabled by default
 * ({@code INTERACTIVE_RELIABILITY_AGENT_ENABLED}); it also needs AI analysis ({@code ai.enabled}) with a provider that
 * supports tool use, and uses that provider's daily quota. It only answers questions users ask.
 *
 * @param maxIterations      questions to the model per user question, including the final answer
 * @param maxToolCalls       executed tools per user question
 * @param timeoutSeconds     total duration of one answer; checked between steps
 * @param maxToolResultChars text of one tool result passed to the model
 * @param maxStoredResultChars text of one tool result kept in the database and shown in the UI
 * @param maxContextChars    conversation text sent to the model; older tool results and turns are shortened beyond it
 * @param maxQuestionChars   length of a question
 * @param pollIntervalMs     how often the worker looks for new questions
 * @param leaseSeconds       after this time a running answer is considered abandoned
 */
@Validated
@ConfigurationProperties(prefix = "agent.reliability")
public record ReliabilityAgentProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("10") @Min(1) @Max(30) int maxIterations,
        @DefaultValue("10") @Min(1) @Max(30) int maxToolCalls,
        @DefaultValue("60") @Min(5) @Max(900) int timeoutSeconds,
        @DefaultValue("6000") @Min(500) @Max(50000) int maxToolResultChars,
        @DefaultValue("2000") @Min(200) @Max(8000) int maxStoredResultChars,
        @DefaultValue("40000") @Min(5000) @Max(400000) int maxContextChars,
        @DefaultValue("2000") @Min(100) @Max(8000) int maxQuestionChars,
        @DefaultValue("1000") @Min(200) long pollIntervalMs,
        @DefaultValue("600") @Min(60) int leaseSeconds) {

    public ReliabilityAgentProperties {
        if (leaseSeconds <= timeoutSeconds) {
            throw new IllegalArgumentException("agent.reliability.lease-seconds must exceed timeout-seconds");
        }
    }
}
