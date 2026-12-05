package com.hackathon.agent.ai.pattern.api;

import com.hackathon.agent.ai.pattern.model.FailurePatternReport;
import com.hackathon.agent.ai.pattern.model.PatternModel.PatternAnalysisStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;

/** Request and response bodies of {@code /api/v1/failure-pattern-analyses}. */
public final class FailurePatternDtos {

    private FailurePatternDtos() {
    }

    /**
     * @param period LAST_7_DAYS, LAST_30_DAYS, LAST_90_DAYS or CUSTOM
     * @param from   CUSTOM only: start of the period (inclusive)
     * @param to     CUSTOM only: end of the period (exclusive); a future end is shortened to now
     */
    @Schema(description = "Period to analyse and an optional scope")
    public record StartPatternAnalysisRequest(
            @Schema(example = "LAST_7_DAYS", allowableValues = {"LAST_7_DAYS", "LAST_30_DAYS", "LAST_90_DAYS", "CUSTOM"})
            String period,
            @Schema(example = "2026-11-01T00:00:00Z", description = "Required for CUSTOM") Instant from,
            @Schema(example = "2026-11-28T23:59:59Z", description = "Required for CUSTOM") Instant to,
            @Schema(description = "Optional; one of the monitored namespaces") String namespace,
            @Schema(description = "Optional; exact Tekton pipeline name") String pipelineName) {
    }

    /**
     * @param report       null in lists; read a single analysis for it
     * @param errorMessage why a FAILED analysis has no AI result
     */
    public record PatternAnalysisResponse(
            Long id,
            String period,
            Instant from,
            Instant to,
            String namespace,
            String pipelineName,
            PatternAnalysisStatus status,
            Integer failedTaskRuns,
            Integer patternCount,
            String summary,
            FailurePatternReport report,
            String errorMessage,
            String provider,
            String model,
            int inputTokens,
            int outputTokens,
            Instant createdAt,
            Instant startedAt,
            Instant completedAt) {
    }
}
