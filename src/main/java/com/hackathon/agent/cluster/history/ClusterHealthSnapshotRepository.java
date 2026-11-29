package com.hackathon.agent.cluster.history;

import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface ClusterHealthSnapshotRepository extends JpaRepository<ClusterHealthSnapshotEntity, Long> {

    List<ClusterHealthSnapshotEntity> findByCapturedAtGreaterThanEqualAndCapturedAtLessThanOrderByCapturedAtAsc(Instant from, Instant to);

    @Modifying
    @Transactional
    @Query("delete from ClusterHealthSnapshotEntity s where s.capturedAt < :before")
    int deleteOlderThan(@Param("before") Instant before);
}
