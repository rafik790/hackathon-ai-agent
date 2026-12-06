package com.hackathon.agent.tool;

import java.util.Map;

/**
 * One requested tool call after the guard decided about it.
 *
 * @param number     number of the call within the run
 * @param toolName   the name the model asked for (untrusted text)
 * @param known      whether the name is one of the approved tools
 * @param arguments  the arguments as the model sent them (untrusted, not yet redacted)
 * @param result     the redacted and bounded result as JSON; only when SUCCEEDED
 * @param resultChars length of the redacted result before it was bounded
 * @param error      why the call was refused or failed, redacted; null when SUCCEEDED
 */
public record ToolCallRecord(int number, String toolName, boolean known, Map<String, Object> arguments, Status status,
                             String result, int resultChars, String error, long durationMs) {

    public enum Status {
        /** The tool ran and returned a result. */
        SUCCEEDED,
        /** The tool ran but could not read what was asked for. */
        FAILED,
        /** The guard refused the call: unknown tool, invalid arguments, repetition or exhausted budget. */
        REJECTED
    }

    /** What the model is told about the call. */
    public String modelText() {
        return switch (status) {
            case SUCCEEDED -> result;
            case FAILED -> "Tool failed: " + error;
            case REJECTED -> "Refused: " + error;
        };
    }
}
