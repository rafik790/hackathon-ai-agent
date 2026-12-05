package com.hackathon.agent.ai.pattern.data;

import com.hackathon.agent.ai.analysis.model.AnalysisStatus;
import com.hackathon.agent.enums.ExecutionStatus;
import com.hackathon.agent.resolution.model.ResolutionStatus;
import com.hackathon.agent.resolution.model.ResolutionTargetType;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Repository;

/**
 * Reads the failure history of a period from the database the collector fills: no Kubernetes request is made. A
 * fixed number of set-based queries per analysis, never one per run. The window, namespace and pipeline predicates
 * are those of the dashboard, so the totals match it.
 * <p>
 * Each additional source (AI analyses, container evidence, reopen counts, PipelineRun ids) is read on its own; when
 * one fails, the history is still returned and says what is missing.
 */
@Repository
@ConditionalOnBooleanProperty(name = "agent.patterns.enabled")
public class FailureHistoryRepository {

    private static final Logger log = LoggerFactory.getLogger(FailureHistoryRepository.class);

    /** Bounded IN lists. */
    static final int CHUNK = 500;

    private final EntityManager entityManager;

    public FailureHistoryRepository(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    /**
     * @param totalPipelineRuns PipelineRuns that started in the period
     * @param records           the most recent failed TaskRuns of the period, at most the requested number
     * @param missing           sources that could not be read
     */
    public record FailureHistory(long totalPipelineRuns, long failedPipelineRuns, long totalTaskRuns, long failedTaskRuns,
                                 List<FailureRecord> records, List<String> missing) {
    }

    public FailureHistory load(Instant from, Instant to, String namespace, String pipelineName, int maxTaskRuns) {
        Filter filter = new Filter(from, to, namespace, pipelineName);
        long[] pipelineCounts = counts("PipelineRunEntity", filter);
        long[] taskCounts = counts("TaskRunEntity", filter);
        List<FailureRecord> records = failedTaskRuns(filter, maxTaskRuns);
        List<String> missing = new ArrayList<>();
        if (!records.isEmpty()) {
            records = attempt(records, "AI failure analyses", missing, this::withAnalyses);
            records = attempt(records, "container failure evidence", missing, this::withEvidence);
            records = attempt(records, "resolution history", missing, this::withReopenCounts);
            records = attempt(records, "PipelineRun references", missing, this::withPipelineRunIds);
        }
        return new FailureHistory(pipelineCounts[0], pipelineCounts[1], taskCounts[0], taskCounts[1], List.copyOf(records),
                List.copyOf(missing));
    }

    private record Filter(Instant from, Instant to, String namespace, String pipelineName) {

        String where(String alias) {
            StringBuilder where = new StringBuilder(" where %1$s.startTime >= :from and %1$s.startTime < :to".formatted(alias));
            if (namespace != null) {
                where.append(" and %s.namespace = :namespace".formatted(alias));
            }
            if (pipelineName != null) {
                where.append(" and %s.pipelineName = :pipelineName".formatted(alias));
            }
            return where.toString();
        }

        void bind(TypedQuery<?> query) {
            query.setParameter("from", from);
            query.setParameter("to", to);
            if (namespace != null) {
                query.setParameter("namespace", namespace);
            }
            if (pipelineName != null) {
                query.setParameter("pipelineName", pipelineName);
            }
        }
    }

    /** {total, failed} */
    private long[] counts(String entity, Filter filter) {
        TypedQuery<Object[]> query = entityManager.createQuery("select count(e), sum(case when e.status = :failed then 1 else 0 end)"
                + " from " + entity + " e" + filter.where("e"), Object[].class);
        filter.bind(query);
        query.setParameter("failed", ExecutionStatus.FAILED);
        Object[] row = query.getSingleResult();
        return new long[] {number(row[0]), number(row[1])};
    }

    private List<FailureRecord> failedTaskRuns(Filter filter, int max) {
        TypedQuery<Object[]> query = entityManager.createQuery("""
                select t.id, t.taskRunName, t.taskName, t.namespace, t.pipelineName, t.pipelineRunUid, t.pipelineRunName,
                       t.startTime, t.failureReason, t.failureMessage, r.status, r.resolvedAt
                  from TaskRunEntity t left join ResolutionRecordEntity r on r.taskRunId = t.id and r.targetType = :taskRun
                """ + filter.where("t") + " and t.status = :failed order by t.startTime desc, t.id desc", Object[].class);
        filter.bind(query);
        query.setParameter("failed", ExecutionStatus.FAILED);
        query.setParameter("taskRun", ResolutionTargetType.TASK_RUN);
        query.setMaxResults(max);
        List<FailureRecord> records = new ArrayList<>();
        for (Object[] row : query.getResultList()) {
            ResolutionStatus status = row[10] == null ? ResolutionStatus.OPEN : (ResolutionStatus) row[10];
            records.add(new FailureRecord((Long) row[0], (String) row[1], (String) row[2], (String) row[3], (String) row[4],
                    (String) row[5], (String) row[6], null, (Instant) row[7], (String) row[8], (String) row[9], status,
                    (Instant) row[11], 0, null, null, null, null, null, null, null, null));
        }
        return records;
    }

    /** The latest completed AI failure analysis of each TaskRun (latest attempt, then latest analysis). */
    private List<FailureRecord> withAnalyses(List<FailureRecord> records) {
        Map<Long, Object[]> latest = new HashMap<>();
        forChunks(ids(records), ids -> {
            TypedQuery<Object[]> query = entityManager.createQuery("""
                    select e.taskRunId, e.attempt, a.id, a.failureCategory, a.rootCause
                      from FailureAnalysisEntity a, FailureEvidenceEntity e
                     where a.failureEvidenceId = e.id and e.taskRunId in :ids and a.analysisStatus = :completed
                    """, Object[].class);
            query.setParameter("ids", ids);
            query.setParameter("completed", AnalysisStatus.COMPLETED);
            for (Object[] row : query.getResultList()) {
                latest.merge((Long) row[0], row, (a, b) -> newer(a, b) ? a : b);
            }
        });
        return records.stream().map(r -> {
            Object[] row = latest.get(r.taskRunId());
            return row == null ? r : r.withAnalysis(row[3] == null ? null : row[3].toString(), (String) row[4]);
        }).toList();
    }

    /** The primary failed container of the latest evidence attempt of each TaskRun. */
    private List<FailureRecord> withEvidence(List<FailureRecord> records) {
        Map<Long, Object[]> latest = new HashMap<>();
        forChunks(ids(records), ids -> {
            TypedQuery<Object[]> query = entityManager.createQuery("""
                    select e.taskRunId, e.attempt, c.id, c.stepName, c.reason, c.exitCode, c.message, e.podReason, e.podMessage
                      from ContainerEvidenceEntity c, FailureEvidenceEntity e
                     where c.evidenceId = e.id and e.taskRunId in :ids and c.primaryFailure = true
                    """, Object[].class);
            query.setParameter("ids", ids);
            for (Object[] row : query.getResultList()) {
                latest.merge((Long) row[0], row, (a, b) -> newer(a, b) ? a : b);
            }
        });
        return records.stream().map(r -> {
            Object[] row = latest.get(r.taskRunId());
            return row == null ? r : r.withEvidence((String) row[3], (String) row[4], (Integer) row[5], (String) row[6],
                    (String) row[7], (String) row[8]);
        }).toList();
    }

    /** How often each TaskRun was reopened, from the append-only resolution history. */
    private List<FailureRecord> withReopenCounts(List<FailureRecord> records) {
        Map<Long, Integer> counts = new HashMap<>();
        forChunks(ids(records), ids -> {
            TypedQuery<Object[]> query = entityManager.createQuery("""
                    select r.taskRunId, count(h)
                      from ResolutionHistoryEntity h, ResolutionRecordEntity r
                     where h.resolutionRecordId = r.id and r.targetType = :taskRun and r.taskRunId in :ids
                       and h.newStatus = :reopened
                     group by r.taskRunId
                    """, Object[].class);
            query.setParameter("ids", ids);
            query.setParameter("taskRun", ResolutionTargetType.TASK_RUN);
            query.setParameter("reopened", ResolutionStatus.REOPENED);
            for (Object[] row : query.getResultList()) {
                counts.put((Long) row[0], (int) number(row[1]));
            }
        });
        return records.stream().map(r -> counts.containsKey(r.taskRunId()) ? r.withReopenCount(counts.get(r.taskRunId())) : r).toList();
    }

    private List<FailureRecord> withPipelineRunIds(List<FailureRecord> records) {
        Map<String, Long> ids = new HashMap<>();
        List<String> uids = records.stream().map(FailureRecord::pipelineRunUid).filter(Objects::nonNull).distinct().toList();
        forChunks(uids, chunk -> {
            TypedQuery<Object[]> query = entityManager.createQuery(
                    "select p.pipelineRunUid, p.id from PipelineRunEntity p where p.pipelineRunUid in :uids", Object[].class);
            query.setParameter("uids", chunk);
            for (Object[] row : query.getResultList()) {
                ids.put((String) row[0], (Long) row[1]);
            }
        });
        return records.stream().map(r -> r.pipelineRunUid() == null ? r : r.withPipelineRunId(ids.get(r.pipelineRunUid()))).toList();
    }

    private static List<FailureRecord> attempt(List<FailureRecord> records, String source, List<String> missing,
                                               UnaryOperator<List<FailureRecord>> enrich) {
        try {
            return enrich.apply(records);
        } catch (RuntimeException e) {
            log.warn("Failure pattern analysis could not read {}: {}", source, e.getClass().getSimpleName());
            missing.add(source);
            return records;
        }
    }

    /** Rows are {taskRunId, attempt, id, ...}. */
    private static boolean newer(Object[] a, Object[] b) {
        int attempt = Integer.compare(((Number) a[1]).intValue(), ((Number) b[1]).intValue());
        return attempt != 0 ? attempt > 0 : ((Number) a[2]).longValue() > ((Number) b[2]).longValue();
    }

    private static List<Long> ids(List<FailureRecord> records) {
        return records.stream().map(FailureRecord::taskRunId).toList();
    }

    private static <T> void forChunks(Collection<T> values, Consumer<List<T>> action) {
        List<T> all = values.stream().distinct().toList();
        for (int i = 0; i < all.size(); i += CHUNK) {
            action.accept(all.subList(i, Math.min(all.size(), i + CHUNK)));
        }
    }

    private static long number(Object value) {
        return value == null ? 0 : ((Number) value).longValue();
    }
}
