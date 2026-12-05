package com.hackathon.agent.ai.reliability.model;

import java.util.List;

/** Enumerations and value types of the interactive reliability agent. */
public final class ReliabilityModel {

    private ReliabilityModel() {
    }

    /** Status of the answer to one question; PENDING and RUNNING are active. */
    public enum MessageStatus {
        PENDING,
        RUNNING,
        COMPLETED,
        FAILED;

        public boolean isActive() {
            return this == PENDING || this == RUNNING;
        }
    }

    /**
     * SUCCEEDED: the tool ran and returned data; FAILED: it ran and could not read the data; REJECTED: the backend
     * refused the request (unknown tool, invalid arguments, repetition, budget).
     */
    public enum ToolCallStatus {
        SUCCEEDED,
        FAILED,
        REJECTED
    }

    public enum ReferenceType {
        PIPELINE_RUN,
        TASK_RUN,
        FAILURE_PATTERN_ANALYSIS
    }

    /** A run or analysis a tool returned; the UI links to it. Never taken from the model's text. */
    public record RunReference(ReferenceType type, Long id, String name, String namespace) {
    }

    /** A statement backed by the numbered tool calls of the answer that returned it. */
    public record Fact(String statement, List<Integer> toolCalls) {
    }

    /**
     * The final answer, validated: facts cite successful tool calls; everything else is a conclusion, a
     * recommendation or missing evidence.
     */
    public record ReliabilityAnswer(String answer, List<Fact> facts, List<String> conclusions, List<String> recommendations,
                                    List<String> missingEvidence, List<RunReference> references) {
    }
}
