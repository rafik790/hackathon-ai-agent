package com.hackathon.agent.ai.pattern.entity;

import com.hackathon.agent.ai.pattern.model.FailurePatternReport;
import com.hackathon.agent.ai.pattern.model.PatternModel.AnalysisPeriod;
import com.hackathon.agent.ai.pattern.model.PatternModel.PatternAnalysisStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** A failure pattern analysis that a user started. {@code activeKey} is 'ACTIVE' while it is queued or running. */
@Entity
@Table(name = "failure_pattern_analysis")
public class FailurePatternAnalysisEntity {

    public static final String ACTIVE = "ACTIVE";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private AnalysisPeriod period;

    @Column(nullable = false)
    private Instant periodFrom;

    @Column(nullable = false)
    private Instant periodTo;

    @Column(length = 63)
    private String namespace;

    @Column(length = 253)
    private String pipelineName;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private PatternAnalysisStatus status;

    @Column(length = 8)
    private String activeKey;

    private Integer failedTaskRuns;

    private Integer patternCount;

    @Column(length = 2000)
    private String summary;

    @JdbcTypeCode(SqlTypes.JSON)
    private FailurePatternReport report;

    @Column(length = 4000)
    private String errorMessage;

    @Column(length = 32)
    private String provider;

    @Column(length = 128)
    private String model;

    @Column(nullable = false)
    private int inputTokens;

    @Column(nullable = false)
    private int outputTokens;

    /** Steps the agent took: tool calls and report attempts. */
    @Column(nullable = false)
    private int stepCount;

    /** Executed tool calls; refused calls are not counted. */
    @Column(nullable = false)
    private int toolCallCount;

    @Column(length = 36)
    private String claimToken;

    private Instant leaseUntil;

    private Instant startedAt;

    private Instant completedAt;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    public Long getId() {
        return id;
    }

    public AnalysisPeriod getPeriod() {
        return period;
    }

    public void setPeriod(AnalysisPeriod period) {
        this.period = period;
    }

    public Instant getPeriodFrom() {
        return periodFrom;
    }

    public void setPeriodFrom(Instant periodFrom) {
        this.periodFrom = periodFrom;
    }

    public Instant getPeriodTo() {
        return periodTo;
    }

    public void setPeriodTo(Instant periodTo) {
        this.periodTo = periodTo;
    }

    public String getNamespace() {
        return namespace;
    }

    public void setNamespace(String namespace) {
        this.namespace = namespace;
    }

    public String getPipelineName() {
        return pipelineName;
    }

    public void setPipelineName(String pipelineName) {
        this.pipelineName = pipelineName;
    }

    public PatternAnalysisStatus getStatus() {
        return status;
    }

    public void setStatus(PatternAnalysisStatus status) {
        this.status = status;
    }

    public String getActiveKey() {
        return activeKey;
    }

    public void setActiveKey(String activeKey) {
        this.activeKey = activeKey;
    }

    public Integer getFailedTaskRuns() {
        return failedTaskRuns;
    }

    public void setFailedTaskRuns(Integer failedTaskRuns) {
        this.failedTaskRuns = failedTaskRuns;
    }

    public Integer getPatternCount() {
        return patternCount;
    }

    public void setPatternCount(Integer patternCount) {
        this.patternCount = patternCount;
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }

    public FailurePatternReport getReport() {
        return report;
    }

    public void setReport(FailurePatternReport report) {
        this.report = report;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public String getProvider() {
        return provider;
    }

    public void setProvider(String provider) {
        this.provider = provider;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public int getInputTokens() {
        return inputTokens;
    }

    public void setInputTokens(int inputTokens) {
        this.inputTokens = inputTokens;
    }

    public int getOutputTokens() {
        return outputTokens;
    }

    public void setOutputTokens(int outputTokens) {
        this.outputTokens = outputTokens;
    }

    public String getClaimToken() {
        return claimToken;
    }

    public void setClaimToken(String claimToken) {
        this.claimToken = claimToken;
    }

    public Instant getLeaseUntil() {
        return leaseUntil;
    }

    public void setLeaseUntil(Instant leaseUntil) {
        this.leaseUntil = leaseUntil;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(Instant startedAt) {
        this.startedAt = startedAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    public void setCompletedAt(Instant completedAt) {
        this.completedAt = completedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public int getStepCount() {
        return stepCount;
    }

    public void setStepCount(int stepCount) {
        this.stepCount = stepCount;
    }

    public int getToolCallCount() {
        return toolCallCount;
    }

    public void setToolCallCount(int toolCallCount) {
        this.toolCallCount = toolCallCount;
    }
}
