package com.hackathon.agent.ai.pattern;

import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.ai.pattern.agent.PatternAnswerParser;
import com.hackathon.agent.ai.pattern.agent.PatternPromptBuilder;
import com.hackathon.agent.ai.pattern.agent.PatternReportBuilder;
import com.hackathon.agent.ai.pattern.data.FailureGrouping;
import com.hackathon.agent.ai.pattern.tool.PatternDataTools;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Pattern analysis components without dependencies on Spring. Nothing of the feature exists while it is disabled,
 * except its table and its REST controller, which then reports that the feature is disabled.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty(name = "agent.patterns.enabled")
public class FailurePatternConfig {

    @Bean
    FailureGrouping failureGrouping(LogSanitizer sanitizer) {
        return new FailureGrouping(sanitizer);
    }

    @Bean
    PatternPromptBuilder patternPromptBuilder(LogSanitizer sanitizer) {
        return new PatternPromptBuilder(sanitizer);
    }

    @Bean
    PatternAnswerParser patternAnswerParser() {
        return new PatternAnswerParser();
    }

    @Bean
    PatternReportBuilder patternReportBuilder(LogSanitizer sanitizer) {
        return new PatternReportBuilder(sanitizer);
    }

    @Bean
    PatternDataTools patternDataTools(LogSanitizer sanitizer) {
        return new PatternDataTools(sanitizer);
    }

    /** The pattern agent's own tools as Spring AI tool callbacks, generated from their @Tool methods. */
    @Bean
    ToolCallbackProvider patternTools(PatternDataTools tools) {
        return MethodToolCallbackProvider.builder().toolObjects(tools).build();
    }
}
