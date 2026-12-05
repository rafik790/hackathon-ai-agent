package com.hackathon.agent.ai.pattern;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Failure pattern analysis settings ({@code agent.patterns.*}). Disabled by default; it also needs AI analysis
 * ({@code ai.enabled}), whose LLM provider and daily quota it uses. Analyses only run when a user starts one.
 *
 * @param maxTaskRuns    most recent failed TaskRuns of the period that are read; older ones are counted but not grouped
 * @param maxGroups      failure signature groups passed to the model, the largest first
 * @param maxPeriodDays  longest custom period
 * @param maxPromptChars size of the prompt; examples are dropped beyond it
 * @param pollIntervalMs how often the worker looks for analyses that users started
 * @param leaseSeconds   after this time a running analysis is considered abandoned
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
        @DefaultValue("900") @Min(60) int leaseSeconds) {
}
