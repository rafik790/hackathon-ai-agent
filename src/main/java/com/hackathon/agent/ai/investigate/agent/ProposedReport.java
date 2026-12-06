package com.hackathon.agent.ai.investigate.agent;

import java.math.BigDecimal;
import java.util.List;

/**
 * The final report as the model wrote it; nothing in it is trusted yet. Team and confidence names are raw strings, so
 * that an unknown value can be normalized instead of rejecting the whole report.
 */
public record ProposedReport(String summary, String rootCause, String failureCategory, BigDecimal confidence,
                             List<ProposedEvidence> evidence, List<String> recommendedActions,
                             String title, String ownerTeam, String ownershipConfidence, String ownershipReason,
                             List<ProposedStep> resolutionSteps, List<ProposedTeamCheck> otherTeamChecks,
                             List<ProposedStep> verificationSteps, String expectedOutcome,
                             List<String> missingInformation, String nextDiagnosticAction) {

    /** A report without ownership and resolution, as written before those fields existed. */
    public ProposedReport(String summary, String rootCause, String failureCategory, BigDecimal confidence,
                          List<ProposedEvidence> evidence, List<String> recommendedActions) {
        this(summary, rootCause, failureCategory, confidence, evidence, recommendedActions, null, null, null, null,
                List.of(), List.of(), List.of(), null, List.of(), null);
    }

    public record ProposedEvidence(int step, String observation) {
    }

    public record ProposedStep(String action, String command) {
    }

    public record ProposedTeamCheck(String team, String request) {
    }
}
