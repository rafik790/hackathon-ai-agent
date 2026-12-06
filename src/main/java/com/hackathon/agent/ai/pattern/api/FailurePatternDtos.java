package com.hackathon.agent.ai.pattern.api;

import com.hackathon.agent.ai.pattern.model.FailurePatternReport;
import com.hackathon.agent.ai.pattern.model.PatternModel.PatternAnalysisStatus;
import com.hackathon.agent.ai.pattern.model.PatternModel.StepAction;
import com.hackathon.agent.ai.pattern.model.PatternModel.StepStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.Map;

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
     * @param report        null in lists; read a single analysis for it
     * @param errorMessage  why a FAILED analysis has no AI result
     * @param stepCount     steps the agent took so far (0 for analyses made before the agent)
     * @param toolCallCount tool calls the agent executed so far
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
            Instant completedAt,
            int stepCount,
            int toolCallCount) {
    }

    /**
     * One step of the pattern analysis agent, as persisted.
     *
     * @param arguments     sanitized arguments as the model requested them, with the tool name under "toolName"
     * @param reasoning     what the model wrote before choosing the tool
     * @param resultSummary sanitized, shortened tool result (JSON), or the summary of the final report
     */
    public record PatternStepResponse(
            int stepNumber,
            StepAction action,
            String toolName,
            Map<String, String> arguments,
            String reasoning,
            StepStatus status,
            String resultSummary,
            String errorMessage,
            Long durationMs,
            Instant createdAt) {
    }
}
