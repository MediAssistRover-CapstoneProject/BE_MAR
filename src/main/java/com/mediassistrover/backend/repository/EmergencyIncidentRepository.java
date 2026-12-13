package com.mediassistrover.backend.repository;
import com.mediassistrover.backend.entity.EmergencyIncident;
import com.mediassistrover.backend.enums.EmergencyIncidentStatus;
import org.springframework.data.domain.*;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
public interface EmergencyIncidentRepository extends JpaRepository<EmergencyIncident,UUID> {
    java.util.List<EmergencyIncident> findByRobotRobotIdAndStatusInAndArchivedAtIsNull(UUID robotId, Collection<EmergencyIncidentStatus> statuses);
    Page<EmergencyIncident> findByStatus(EmergencyIncidentStatus status,Pageable pageable);
    Optional<EmergencyIncident> findByDetectionEventDetectionEventId(UUID detectionEventId);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from EmergencyIncident i where i.robot.robotId=:robotId and i.detectionEvent.detectionEventId=:eventId")
    Optional<EmergencyIncident> lockByRobotAndDetection(@Param("robotId") UUID robotId, @Param("eventId") UUID eventId);
    @Modifying(flushAutomatically = true)
    @Query("update EmergencyIncident i set i.rowVersion=i.rowVersion+1 where i.incidentId=:id")
    void advanceLocationVersion(@Param("id") UUID id);
    boolean existsByRobotRobotIdAndIncidentTypeAndStatusInAndArchivedAtIsNull(UUID robotId, String incidentType,
                                                                            Collection<EmergencyIncidentStatus> statuses);
    Optional<EmergencyIncident> findFirstByRobotRobotIdAndIncidentTypeAndArchivedAtIsNullOrderByOccurredAtDesc(
            UUID robotId, String incidentType);
    @Query("""
        select i.incidentId from EmergencyIncident i where i.incidentType='SOS' and i.sosRoutingStatus is not null
        and i.status='OPEN' and i.archivedAt is null and i.sosEscalatedAt is null and i.acknowledgedByAccount is null
        and exists (select a.alertId from Alert a where a.incident=i
            and a.notificationType='SOS' and (i.sosResponder is null or a.expiresAt <= :now))
        order by i.occurredAt, i.incidentId
        """)
    java.util.List<UUID> findSosNeedingEscalation(@Param("now") Instant now, Pageable page);
    long countByStatusIn(Collection<EmergencyIncidentStatus> statuses);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from EmergencyIncident i where i.incidentId=:id")
    Optional<EmergencyIncident> lockById(@Param("id") UUID id);
    @Query("select i from EmergencyIncident i left join i.map m left join i.endpoint e left join e.room r " +
            "where (:status is null or i.status=:status) " +
            "and (:severity is null or i.severity=:severity) and (:type is null or lower(i.incidentType)=lower(:type)) " +
            "and (:mapId is null or m.mapId=:mapId) and (:roomId is null or r.roomId=:roomId) " +
            "and (:from is null or i.occurredAt>=:from) and (:to is null or i.occurredAt<:to)")
    Page<EmergencyIncident> search(@Param("status") EmergencyIncidentStatus status,
            @Param("severity") com.mediassistrover.backend.enums.EmergencyIncidentSeverity severity,
            @Param("type") String type,@Param("mapId") UUID mapId,@Param("roomId") UUID roomId,
            @Param("from") Instant from,@Param("to") Instant to,Pageable pageable);
}
