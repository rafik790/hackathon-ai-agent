package com.hackathon.agent.tool;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The tool budget and history of one agent run (an investigation, or the answer to one question). It travels to every
 * tool call in Spring AI's {@code ToolContext} under {@link ToolGuard#RUN}; a guarded tool refuses to run without it.
 * Only the agent's thread uses it.
 */
public final class ToolRun {

    /**
     * Stores one tool call the way the agent records its work and returns what the model is told about it.
     */
    @FunctionalInterface
    public interface Recorder {
        String record(ToolCallRecord call);
    }

    private final List<String> approved;
    private final int maxToolCalls;
    private final Instant deadline;
    private final Clock clock;
    private final int maxResultChars;
    private final String budgetRefusal;
    private final Recorder recorder;
    private final Duration toolTimeout;
    private final Map<String, Integer> executed = new HashMap<>();
    private int toolCalls;
    private int numbers;

    /**
     * @param approved       names of the tools offered to the model, for refusal messages
     * @param maxResultChars bound of a result as the model sees it
     * @param budgetRefusal  what the model is told once {@code maxToolCalls} calls were made
     */
    public ToolRun(List<String> approved, int maxToolCalls, Instant deadline, Clock clock, int maxResultChars,
                   String budgetRefusal, Recorder recorder) {
        this(approved, maxToolCalls, deadline, clock, maxResultChars, budgetRefusal, recorder, null);
    }

    /**
     * @param toolTimeout longest time one tool may run; null when the tools bound themselves (e.g. Kubernetes requests
     *                    with their own timeouts)
     */
    public ToolRun(List<String> approved, int maxToolCalls, Instant deadline, Clock clock, int maxResultChars,
                   String budgetRefusal, Recorder recorder, Duration toolTimeout) {
        this.toolTimeout = toolTimeout;
        this.approved = List.copyOf(approved);
        this.maxToolCalls = maxToolCalls;
        this.deadline = deadline;
        this.clock = clock;
        this.maxResultChars = maxResultChars;
        this.budgetRefusal = budgetRefusal;
        this.recorder = recorder;
    }

    /** Executed tool calls (succeeded or failed); refused calls are not counted. */
    public int toolCalls() {
        return toolCalls;
    }

    /** The next number of the run: tool calls are numbered, and agents may number their own steps in between. */
    public int nextNumber() {
        return ++numbers;
    }

    public int lastNumber() {
        return numbers;
    }

    List<String> approved() {
        return approved;
    }

    int maxResultChars() {
        return maxResultChars;
    }

    Duration toolTimeout() {
        return toolTimeout;
    }

    /** Why no further tool may run now, or null. */
    String limitReached() {
        if (toolCalls >= maxToolCalls) {
            return budgetRefusal;
        }
        return clock.instant().isBefore(deadline) ? null : "the time limit is reached; answer with what you have";
    }

    /** The number of the earlier executed call with the same tool and arguments, or null. */
    Integer earlier(String key) {
        return executed.get(key);
    }

    void executed(String key, int number) {
        toolCalls++;
        executed.putIfAbsent(key, number);
    }

    String record(ToolCallRecord call) {
        return recorder.record(call);
    }
}
