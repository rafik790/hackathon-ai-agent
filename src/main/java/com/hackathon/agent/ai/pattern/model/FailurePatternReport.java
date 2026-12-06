package com.hackathon.agent.ai.pattern.model;

import com.hackathon.agent.ai.investigate.model.AgentReport.Team;
import com.hackathon.agent.ai.pattern.model.PatternModel.PatternConfidence;
import com.hackathon.agent.ai.pattern.model.PatternModel.PatternPriority;
import com.hackathon.agent.resolution.model.ResolutionStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Result of a failure pattern analysis, stored as JSON. Every number, date and run reference is computed by the
 * backend from the database; the model only names, explains and assesses groups of failures that the backend formed.
 *
 * @param statistics      what was analysed
 * @param summary         overview written by the model, or by the backend when the model was not asked
 * @param patterns        recurring patterns confirmed by the model, the most frequent first
 * @param signatureGroups failures with the same normalized error signature that occurred more than once, computed
 *                        without AI; shown even when the model was not available
 * @param evidenceGaps    what would be needed for a more certain analysis
 * @param limitations     what this analysis did not or could not cover
 * @param aiAnalysed      whether the model produced the patterns
 */
public record FailurePatternReport(
        Statistics statistics,
        String summary,
        List<Pattern> patterns,
        List<SignatureGroup> signatureGroups,
        List<String> evidenceGaps,
        List<String> limitations,
        boolean aiAnalysed) {

    /**
     * @param sampledTaskRuns        failed TaskRuns that were read and grouped (the most recent ones)
     * @param taskRunsWithAiAnalysis sampled failed TaskRuns with a completed AI failure analysis
     * @param failuresByCategory     sampled failed TaskRuns by the category of their AI failure analysis, UNANALYSED without one
     * @param failuresByResolution   sampled failed TaskRuns by resolution status; without a record they are OPEN
     * @param reopenedTaskRuns       sampled failed TaskRuns that were reopened at least once
     */
    public record Statistics(
            Instant from,
            Instant to,
            String namespace,
            String pipelineName,
            long totalPipelineRuns,
            long failedPipelineRuns,
            long totalTaskRuns,
            long failedTaskRuns,
            int sampledTaskRuns,
            boolean sampled,
            int taskRunsWithAiAnalysis,
            int signatureGroupCount,
            Map<String, Long> failuresByCategory,
            Map<ResolutionStatus, Long> failuresByResolution,
            int reopenedTaskRuns) {
    }

    /**
     * @param percentage share of the sampled failed TaskRuns
     * @param confidenceReason  the agent's explanation of the confidence and, if the backend lowered it, why; null in
     *                          older reports when it was not lowered
     * @param signatureGroupIds groups of {@link #signatureGroups} the pattern consists of
     * @param groupingEvidence  for each of these groups: its error signature and why its failures belong together
     * @param priority          how urgent the agent judged the pattern; null in reports made before the agent
     */
    public record Pattern(
            String title,
            String description,
            String failureCategory,
            int occurrences,
            BigDecimal percentage,
            Instant firstOccurrence,
            Instant lastOccurrence,
            int affectedPipelineRunCount,
            int affectedTaskRunCount,
            List<RunRef> affectedPipelineRuns,
            List<RunRef> affectedTaskRuns,
            List<String> taskNames,
            List<String> pipelineNames,
            List<String> namespaces,
            String commonRootCause,
            List<String> evidence,
            Team responsibleTeam,
            String teamReason,
            PatternResolution resolution,
            List<String> preventiveActions,
            PatternConfidence confidence,
            String confidenceReason,
            List<String> signatureGroupIds,
            List<String> groupingEvidence,
            PatternPriority priority) {
    }

    /** A run of the database; id is null when the PipelineRun of a TaskRun was not collected. */
    public record RunRef(Long id, String name, String namespace) {
    }

    /**
     * @param byStatus                   failed TaskRuns by resolution status; without a record they are OPEN
     * @param unresolved                 failed TaskRuns not RESOLVED
     * @param reopenCount                times a TaskRun of the pattern was reopened
     * @param recurrencesAfterResolution failures that started after another failure of the pattern was marked resolved
     */
    public record PatternResolution(
            Map<ResolutionStatus, Integer> byStatus,
            int unresolved,
            int reopenCount,
            int recurrencesAfterResolution) {
    }

    /**
     * Failures with the same task, analysis category and normalized error signature and, where AI analyses exist,
     * matching root causes.
     *
     * @param groupingBasis why these failures are one group
     */
    public record SignatureGroup(
            String id,
            String signature,
            String failureCategory,
            int occurrences,
            int pipelineRuns,
            List<String> taskNames,
            Instant firstOccurrence,
            Instant lastOccurrence,
            PatternResolution resolution,
            String groupingBasis) {
    }
}
