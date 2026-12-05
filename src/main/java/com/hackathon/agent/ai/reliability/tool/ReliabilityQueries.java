package com.hackathon.agent.ai.reliability.tool;

import com.hackathon.agent.ai.analysis.model.AnalysisStatus;
import com.hackathon.agent.entity.PipelineRunEntity;
import com.hackathon.agent.entity.TaskRunEntity;
import com.hackathon.agent.enums.ExecutionStatus;
import com.hackathon.agent.resolution.model.ResolutionStatus;
import com.hackathon.agent.resolution.model.ResolutionTargetType;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fixed, parameterized read-only queries for the search tools. The model never supplies query text: it only fills
 * validated parameters. Every query is bounded.
 */
public class ReliabilityQueries {

    private final EntityManager entityManager;

    public ReliabilityQueries(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    /** PipelineRuns started since {@code since}, newest first. */
    public List<PipelineRunEntity> pipelineRuns(Instant since, String namespace, String pipelineName, ExecutionStatus status,
                                                List<String> namespaces, int limit) {
        Map<String, Object> parameters = new LinkedHashMap<>();
        String where = filter("p", since, namespace, pipelineName, namespaces, parameters);
        if (status != null) {
            where += " and p.status = :status";
            parameters.put("status", status);
        }
        TypedQuery<PipelineRunEntity> query = entityManager.createQuery(
                "select p from PipelineRunEntity p" + where + " order by p.startTime desc, p.id desc", PipelineRunEntity.class);
        parameters.forEach(query::setParameter);
        return query.setMaxResults(limit).getResultList();
    }

    /** A failed TaskRun with its resolution status (OPEN without a record). */
    public record FailedTaskRun(TaskRunEntity taskRun, ResolutionStatus resolution) {
    }

    /** Failed TaskRuns started since {@code since}, newest first. */
    public List<FailedTaskRun> failedTaskRuns(Instant since, String namespace, String pipelineName, String taskName,
                                              List<String> namespaces, int limit) {
        Map<String, Object> parameters = new LinkedHashMap<>();
        String where = filter("t", since, namespace, pipelineName, namespaces, parameters) + " and t.status = :failed";
        parameters.put("failed", ExecutionStatus.FAILED);
        parameters.put("taskRun", ResolutionTargetType.TASK_RUN);
        if (taskName != null) {
            where += " and t.taskName = :taskName";
            parameters.put("taskName", taskName);
        }
        TypedQuery<Object[]> query = entityManager.createQuery("select t, r.status from TaskRunEntity t"
                + " left join ResolutionRecordEntity r on r.taskRunId = t.id and r.targetType = :taskRun"
                + where + " order by t.startTime desc, t.id desc", Object[].class);
        parameters.forEach(query::setParameter);
        return query.setMaxResults(limit).getResultList().stream()
                .map(row -> new FailedTaskRun((TaskRunEntity) row[0], row[1] == null ? ResolutionStatus.OPEN : (ResolutionStatus) row[1]))
                .toList();
    }

    /** Category, summary and root cause of the latest completed AI failure analysis. */
    public record LatestAnalysis(String category, String summary, String rootCause) {
    }

    /** The latest completed AI failure analysis of each TaskRun (latest attempt, then latest analysis). */
    public Map<Long, LatestAnalysis> latestAnalyses(List<Long> taskRunIds) {
        Map<Long, Object[]> latest = new HashMap<>();
        if (taskRunIds.isEmpty()) {
            return Map.of();
        }
        TypedQuery<Object[]> query = entityManager.createQuery("""
                select e.taskRunId, e.attempt, a.id, a.failureCategory, a.summary, a.rootCause
                  from FailureAnalysisEntity a, FailureEvidenceEntity e
                 where a.failureEvidenceId = e.id and e.taskRunId in :ids and a.analysisStatus = :completed
                """, Object[].class);
        query.setParameter("ids", taskRunIds);
        query.setParameter("completed", AnalysisStatus.COMPLETED);
        for (Object[] row : query.getResultList()) {
            latest.merge((Long) row[0], row, (a, b) -> {
                int attempt = Integer.compare(((Number) a[1]).intValue(), ((Number) b[1]).intValue());
                return (attempt != 0 ? attempt > 0 : ((Number) a[2]).longValue() > ((Number) b[2]).longValue()) ? a : b;
            });
        }
        Map<Long, LatestAnalysis> result = new HashMap<>();
        latest.forEach((id, row) -> result.put(id, new LatestAnalysis(row[3] == null ? null : row[3].toString(), (String) row[4],
                (String) row[5])));
        return result;
    }

    /** Monitored namespaces only, also when no namespace was asked for. */
    private static String filter(String alias, Instant since, String namespace, String pipelineName, List<String> namespaces,
                                 Map<String, Object> parameters) {
        StringBuilder where = new StringBuilder(" where %1$s.startTime >= :since and %1$s.namespace in :namespaces".formatted(alias));
        parameters.put("since", since);
        parameters.put("namespaces", namespace == null ? namespaces : List.of(namespace));
        if (pipelineName != null) {
            where.append(" and ").append(alias).append(".pipelineName = :pipelineName");
            parameters.put("pipelineName", pipelineName);
        }
        return where.toString();
    }
}
