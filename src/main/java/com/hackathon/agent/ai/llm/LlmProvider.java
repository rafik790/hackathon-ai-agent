package com.hackathon.agent.ai.llm;

/**
 * A large language model. Implementations convert between the common contracts and their own API, are thread-safe
 * and never retry: retries, backoff and rate limiting belong to the caller.
 */
public interface LlmProvider {

    /** Provider name as used in the configuration. */
    String name();

    /** Whether invocations cost money and therefore count towards the daily quota. */
    default boolean consumesQuota() {
        return true;
    }

    /** Configured model. */
    String model();

    /**
     * @throws LlmProviderException if no complete answer was produced
     */
    LlmResponse generate(LlmRequest request);

    /** Whether {@link #converse} is implemented. */
    default boolean supportsTools() {
        return false;
    }

    /**
     * One turn of a conversation with native tool use: the model answers or asks for tools. The provider never runs
     * a tool itself.
     *
     * @throws LlmProviderException if no usable turn was produced, or the provider has no tool use
     */
    default LlmConversation.Turn converse(LlmConversation.Request request) {
        throw new LlmProviderException(LlmProviderException.Category.INVALID_REQUEST,
                "AI provider '" + name() + "' does not support tool use", null);
    }
}
