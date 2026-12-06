package com.hackathon.agent.ai.pattern;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Failure pattern analysis settings ({@code agent.patterns.*}). Disabled by default; it also needs AI analysis
 * ({@code ai.enabled}), whose LLM provider and daily quota it uses (one invocation per model call). Analyses only run
 * when a user starts one.
 *
 * @param maxTaskRuns        most recent failed TaskRuns of the period that are read; older ones are counted but not grouped
 * @param maxGroups          failure signature groups the agent can see, the largest first
 * @param maxPeriodDays      longest custom period
 * @param maxPromptChars     size of the agent's conversation and of the report prompt; older tool results are shortened
 * @param pollIntervalMs     how often the worker looks for analyses that users started
 * @param leaseSeconds       after this time a running analysis is considered abandoned; keep it above timeoutSeconds
 * @param maxSteps           most steps (tool calls and report attempts); the last one is kept for the report
 * @param maxToolCalls       most executed tool calls
 * @param timeoutSeconds     longest time of the agent's work
 * @param toolTimeoutSeconds longest time of one tool call
 * @param maxToolOutputChars largest tool result the model sees
 */
@Validated
@ConfigurationProperties(prefix = "agent.patterns")
public record FailurePatternProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("2000") @Min(10) @Max(20000) int maxTaskRuns,
        @DefaultValue("40") @Min(1) @Max(200) int maxGroups,
        @DefaultValue("93") @Min(1) @Max(366) int maxPeriodDays,
        @DefaultValue("60000") @Min(10000) @Max(400000) int maxPromptChars,
        @DefaultValue("2000") @Min(200) long pollIntervalMs,
        @DefaultValue("900") @Min(60) int leaseSeconds,
        @DefaultValue("14") @Min(2) @Max(40) int maxSteps,
        @DefaultValue("12") @Min(1) @Max(30) int maxToolCalls,
        @DefaultValue("300") @Min(30) @Max(3600) int timeoutSeconds,
        @DefaultValue("20") @Min(1) @Max(120) int toolTimeoutSeconds,
        @DefaultValue("8000") @Min(1000) @Max(50000) int maxToolOutputChars) {
}
