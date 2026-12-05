package com.hackathon.agent.ai.pattern.data;

import com.hackathon.agent.resolution.model.ResolutionStatus;
import java.time.Instant;

/**
 * One failed TaskRun of the analysed period with what is known about it. Messages are raw database values; they are
 * sanitized before they are used.
 *
 * @param pipelineRunId      null when the PipelineRun was not collected
 * @param resolution         OPEN when the TaskRun has no resolution record
 * @param resolvedAt         when it was last marked resolved, while it is resolved
 * @param reopenCount        times it was reopened
 * @param analysisCategory   category of its latest completed AI failure analysis, if any
 * @param analysisRootCause  root cause of that analysis
 * @param stepName           step of the primary failed container, if evidence was collected
 */
public record FailureRecord(
        Long taskRunId,
        String taskRunName,
        String taskName,
        String namespace,
        String pipelineName,
        String pipelineRunUid,
        String pipelineRunName,
        Long pipelineRunId,
        Instant startTime,
        String failureReason,
        String failureMessage,
        ResolutionStatus resolution,
        Instant resolvedAt,
        int reopenCount,
        String analysisCategory,
        String analysisRootCause,
        String stepName,
        String containerReason,
        Integer exitCode,
        String containerMessage,
        String podReason,
        String podMessage) {

    FailureRecord withPipelineRunId(Long id) {
        return new FailureRecord(taskRunId, taskRunName, taskName, namespace, pipelineName, pipelineRunUid, pipelineRunName, id,
                startTime, failureReason, failureMessage, resolution, resolvedAt, reopenCount, analysisCategory, analysisRootCause,
                stepName, containerReason, exitCode, containerMessage, podReason, podMessage);
    }

    FailureRecord withReopenCount(int count) {
        return new FailureRecord(taskRunId, taskRunName, taskName, namespace, pipelineName, pipelineRunUid, pipelineRunName,
                pipelineRunId, startTime, failureReason, failureMessage, resolution, resolvedAt, count, analysisCategory,
                analysisRootCause, stepName, containerReason, exitCode, containerMessage, podReason, podMessage);
    }

    FailureRecord withAnalysis(String category, String rootCause) {
        return new FailureRecord(taskRunId, taskRunName, taskName, namespace, pipelineName, pipelineRunUid, pipelineRunName,
                pipelineRunId, startTime, failureReason, failureMessage, resolution, resolvedAt, reopenCount, category, rootCause,
                stepName, containerReason, exitCode, containerMessage, podReason, podMessage);
    }

    FailureRecord withEvidence(String step, String reason, Integer code, String message, String pReason, String pMessage) {
        return new FailureRecord(taskRunId, taskRunName, taskName, namespace, pipelineName, pipelineRunUid, pipelineRunName,
                pipelineRunId, startTime, failureReason, failureMessage, resolution, resolvedAt, reopenCount, analysisCategory,
                analysisRootCause, step, reason, code, message, pReason, pMessage);
    }
}
