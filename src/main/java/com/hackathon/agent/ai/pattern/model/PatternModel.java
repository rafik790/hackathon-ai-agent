package com.hackathon.agent.ai.pattern.model;

/** Enumerations of failure pattern analysis. */
public final class PatternModel {

    private PatternModel() {
    }

    /** Analysed time period; the presets end now. */
    public enum AnalysisPeriod {
        LAST_7_DAYS(7),
        LAST_30_DAYS(30),
        LAST_90_DAYS(90),
        CUSTOM(0);

        private final int days;

        AnalysisPeriod(int days) {
            this.days = days;
        }

        public int days() {
            return days;
        }
    }

    public enum PatternAnalysisStatus {
        PENDING,
        RUNNING,
        COMPLETED,
        /** No AI result; the report, if present, still holds the statistics of the period. */
        FAILED;

        public boolean isActive() {
            return this == PENDING || this == RUNNING;
        }
    }

    public enum PatternConfidence {
        HIGH,
        MEDIUM,
        LOW
    }

    /** How urgently a pattern should be addressed, as the agent judged it from its frequency, spread and recurrence. */
    public enum PatternPriority {
        HIGH,
        MEDIUM,
        LOW
    }

    /** What one step of the agent was: a tool call, the final report, or an answer that could not be used. */
    public enum StepAction {
        CALL_TOOL,
        FINAL_REPORT,
        INVALID
    }

    /** SUCCEEDED, FAILED and REJECTED are tool call outcomes (see the shared tool guard); COMPLETED is the report. */
    public enum StepStatus {
        SUCCEEDED,
        FAILED,
        REJECTED,
        COMPLETED
    }
}
