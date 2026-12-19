package com.mediassistrover.backend.repository;
import com.mediassistrover.backend.entity.Alert;
import com.mediassistrover.backend.enums.AlertStatus;
import org.springframework.data.domain.*;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;
import java.util.*;
import java.time.Instant;
public interface AlertRepository extends JpaRepository<Alert,UUID> {
    @Query("select a.jobStep.jobTask.job.jobId from Alert a where a.alertId=:id") Optional<UUID> findJobId(@Param("id") UUID id);
    @Query("""
            select a from Alert a
            where a.archivedAt is null and (
                ((a.notificationType in ('DELIVERY_CREATED', 'DELIVERY_APPROACHING', 'DELIVERY_ARRIVED')
                    or (a.notificationType in ('DELIVERY_SOS_HANDOVER_ARRIVED','DELIVERY_SOS_RETURN_FAILED') and a.status in ('OPEN','ACKNOWLEDGED')))
                    and exists (select r from AlertRecipient r where r.alert = a and r.account.accountId = :accountId))
                or (a.notificationType in ('LOW_BATTERY', 'CRITICAL_BATTERY') and a.status in ('OPEN','ACKNOWLEDGED')
                    and exists (select r from AlertRecipient r where r.alert = a and r.account.accountId = :accountId))
                or (a.notificationType = 'PATROL_RESTRICTED_INTRUSION' and a.status in ('OPEN', 'ACKNOWLEDGED')
                    and exists (select d from DetectionEvent d where d = a.detectionEvent and d.map.mapId in :mapIds))
            )
            order by a.createdAt desc, a.alertId desc
            """)
    List<Alert> findStaffInbox(@Param("accountId") UUID accountId, @Param("mapIds") Set<UUID> mapIds,
                              Pageable pageable);
    @Query("""
            select a from Alert a where a.notificationType in :types
                and (:robotId is null or cast(function('json_unquote',function('json_extract',a.dataJson,'$.robot_id')) as String)=:robotId)
                and (:status is null or a.status=:status) and (:severity is null or a.severity=:severity)
                and (:from is null or a.createdAt>=:from) and (:to is null or a.createdAt<:to)
                and (:includeDeleted=true or a.archivedAt is null)
                and (:recipientId is null or exists (select r from AlertRecipient r where r.alert=a and r.account.accountId=:recipientId))
            """)
    Page<Alert> searchBattery(@Param("types") List<String> types,@Param("robotId") String robotId,
                              @Param("status") AlertStatus status,@Param("severity") com.mediassistrover.backend.enums.AlertSeverity severity,
                              @Param("from") Instant from,@Param("to") Instant to,@Param("includeDeleted") boolean includeDeleted,
                              @Param("recipientId") UUID recipientId,Pageable pageable);
    Optional<Alert> findByOperationKey(String operationKey);
    @Query("""
            select a from Alert a
            where a.serviceRequest.serviceRequestId = :requestId and a.jobStep.jobTask.job.jobId = :jobId
              and ((a.jobStep.stepCodeSnapshot = 'ARRIVAL_SOS' and a.notificationType = 'DELIVERY_SOS_HANDOVER_ARRIVED')
                or (a.jobStep.stepCodeSnapshot = 'MOVE_SOS' and a.notificationType = 'DELIVERY_SOS_RETURN_FAILED'))
              and a.archivedAt is null and a.status in ('OPEN','ACKNOWLEDGED')
            order by a.createdAt desc, a.alertId desc
            """)
    List<Alert> findActiveDeliverySosNotices(@Param("requestId") UUID requestId, @Param("jobId") UUID jobId);
    @Query("select a from Alert a where a.notificationType='PATROL_RESTRICTED_INTRUSION' " +
            "and a.archivedAt is null and a.status in ('OPEN','ACKNOWLEDGED') " +
            "and a.detectionEvent.robot.robotId=:robotId order by a.createdAt,a.alertId")
    List<Alert> findActiveRestrictedByRobotId(@Param("robotId") UUID robotId);
    @Query("select count(a)>0 from Alert a where a.notificationType='PATROL_RESTRICTED_INTRUSION' " +
            "and a.archivedAt is null and a.status in ('OPEN','ACKNOWLEDGED') " +
            "and a.detectionEvent.robot.robotId=:robotId")
    boolean existsActiveRestrictedByRobotId(@Param("robotId") UUID robotId);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Alert a where a.zone.zoneId = :zoneId and a.notificationType = :type and a.createdAt > :cutoff order by a.createdAt desc")
    List<Alert> findRecentZoneAlerts(@Param("zoneId") UUID zoneId, @Param("type") String type,
                                    @Param("cutoff") Instant cutoff, Pageable pageable);
    Page<Alert> findByStatus(AlertStatus status,Pageable pageable);
    List<Alert> findByIncidentIncidentId(UUID incidentId);
    long countByStatusIn(Collection<AlertStatus> statuses);
    @Lock(LockModeType.PESSIMISTIC_WRITE) @Query("select a from Alert a where a.alertId=:id") Optional<Alert> lockById(@Param("id") UUID id);
    @Query("select distinct a from Alert a join AlertRecipient r on r.alert=a where r.account.accountId=:accountId and (:status is null or a.status=:status)")
    Page<Alert> findForRecipient(@Param("accountId") UUID accountId,@Param("status") AlertStatus status,Pageable pageable);
    @Query("select a from Alert a where (:status is null or a.status=:status) and (:severity is null or a.severity=:severity) " +
            "and (:type is null or lower(a.notificationType)=lower(:type)) and (:from is null or a.createdAt>=:from) " +
            "and (:to is null or a.createdAt<:to)")
    Page<Alert> search(@Param("status") AlertStatus status,
                       @Param("severity") com.mediassistrover.backend.enums.AlertSeverity severity,
                       @Param("type") String type,@Param("from") Instant from,@Param("to") Instant to,
                       Pageable pageable);
}
