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
}
