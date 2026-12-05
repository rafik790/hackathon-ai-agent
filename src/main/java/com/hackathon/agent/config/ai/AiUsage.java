package com.hackathon.agent.config.ai;

/**
 * Billed tokens of one request; input includes cached input.
 */
public record AiUsage(int inputTokens, int outputTokens) {

    public static final AiUsage NONE = new AiUsage(0, 0);
}
