package com.mediassistrover.backend.repository;
import com.mediassistrover.backend.entity.DetectionEvent;
import com.mediassistrover.backend.enums.DetectionEventType;
import org.springframework.data.domain.*;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.time.Instant;
import java.util.UUID;
public interface DetectionEventRepository extends JpaRepository<DetectionEvent,UUID> {
    interface ExpiredSnapshot {
        UUID getRobotId();
        UUID getEventId();
        String getEvidenceRef();
    }

    @Query("""
        select d.robot.robotId as robotId, d.detectionEventId as eventId, d.evidenceRef as evidenceRef
          from DetectionEvent d
         where d.eventType='SUSPECTED_FALL' and d.receivedAt <= :cutoff
           and d.evidenceRef like '/api/v1/emergency-incidents/%/snapshot'
         order by d.receivedAt, d.detectionEventId
        """)
    java.util.List<ExpiredSnapshot> expiredFallSnapshots(@Param("cutoff") Instant cutoff, Pageable page);

    @Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("update DetectionEvent d set d.evidenceRef=null where d.detectionEventId=:id and d.evidenceRef=:ref")
    int clearExpiredSnapshot(@Param("id") UUID eventId, @Param("ref") String expectedRef);

    boolean existsByEvidenceRef(String evidenceRef);
    @Query("select d from DetectionEvent d where (:robotId is null or d.robot.robotId=:robotId) and (:type is null or d.eventType=:type) and (:from is null or d.detectedAt>=:from) and (:to is null or d.detectedAt<:to)")
    Page<DetectionEvent> search(@Param("robotId") UUID robotId,@Param("type") DetectionEventType type,@Param("from") Instant from,@Param("to") Instant to,Pageable pageable);
}
