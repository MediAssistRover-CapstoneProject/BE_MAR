package com.mediassistrover.backend.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.mqtt.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.DevicePrincipal;
import com.mediassistrover.backend.service.NavigationProfileService;
import com.mediassistrover.backend.service.NavigationSessionService;
import com.mediassistrover.backend.validation.DeviceResourceScopePolicy;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.*;
import java.util.*;

import static java.math.BigDecimal.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RestrictedZoneEventServiceTest {
    final Instant now = Instant.parse("2026-12-15T08:47:57Z");
    final MqttWire wire = new MqttWire();
    final JobRepository jobs = mock(JobRepository.class);
    final NavigationSessionService navigation = mock(NavigationSessionService.class);
    final NavigationProfileService profiles = mock(NavigationProfileService.class);
    final PatrolFallEventService locations = mock(PatrolFallEventService.class);
    final DetectionEventRepository detections = mock(DetectionEventRepository.class);
    final RestrictedIntrusionAlertService alerts = mock(RestrictedIntrusionAlertService.class);
    final MonitoringReceiptService receipts = mock(MonitoringReceiptService.class);
    final org.springframework.context.ApplicationEventPublisher notices=mock(org.springframework.context.ApplicationEventPublisher.class);
    final AlertRepository inbox=mock(AlertRepository.class);
    final FacilityMap map = FacilityMap.builder().mapId(UUID.randomUUID()).assetHash("a".repeat(64))
            .originXM(ZERO).originYM(ZERO).originYawRad(ZERO).widthM(TEN).heightM(TEN).build();
    final Robot robot = Robot.builder().robotId(UUID.randomUUID()).currentMap(map).status(RobotStatus.IDLE).build();
    final DevicePrincipal device = new DevicePrincipal(robot.getRobotId(), "MAR", 1, "id", now.plusSeconds(60));
    final Zone zone = Zone.builder().zoneId(UUID.randomUUID()).map(map).zoneType(ZoneType.KEEP_OUT).active(true)
            .polygonJson(new ObjectMapper().valueToTree(new int[][]{{0,0},{0,2},{2,2},{2,0}})).build();
    final RobotMqttSession link = new RobotMqttSession();
    final RobotNavigationSession session = new RobotNavigationSession();
    final UUID event = UUID.randomUUID(), alert = UUID.randomUUID();
    final RestrictedZoneEventService service;

    RestrictedZoneEventServiceTest() {
        var scope = mock(DeviceResourceScopePolicy.class);
        var robots = mock(RobotRepository.class);
        var zones = mock(ZoneRepository.class);
        var links = mock(RobotMqttSessionRepository.class);
        var sessions = mock(RobotNavigationSessionRepository.class);
        var registry = mock(MqttSessionRegistry.class);
        service = new RestrictedZoneEventService(scope, jobs, robots, zones, links, sessions, registry,
                navigation, profiles, locations, detections, alerts, receipts, mock(RobotCommandOutboxRepository.class),
                wire, Clock.fixed(now, ZoneOffset.UTC),notices,inbox);
        when(zones.findById(zone.getZoneId())).thenReturn(Optional.of(zone));
        ObjectNode hello = wire.object().put("simulation", false);
        hello.putArray("capabilities").add("continuous-restricted-v1");
        link.setHelloJson(hello);
        session.setSessionId(UUID.randomUUID());
        session.setMap(map);
        session.setMapAssetHash(map.getAssetHash());
        session.setInitializationRevision(2);
        when(scope.requireCurrentDevice(device)).thenReturn(robot);
        when(robots.findByIdForUpdate(robot.getRobotId())).thenReturn(Optional.of(robot));
        when(zones.lockById(zone.getZoneId())).thenReturn(Optional.of(zone));
        when(links.findById(robot.getRobotId())).thenReturn(Optional.of(link));
        when(sessions.findById(robot.getRobotId())).thenReturn(Optional.of(session));
        when(registry.observationFresh(link)).thenReturn(true);
        when(profiles.currentProfileAcknowledged(robot,link)).thenReturn(true);
        when(locations.viewpoint(session,now)).thenReturn(new PatrolFallEventService.Viewpoint(ZERO,ZERO,now));
        when(detections.saveAndFlush(any(DetectionEvent.class))).thenAnswer(i -> i.getArgument(0));
        when(alerts.recordTracked(any(),any())).thenReturn(Alert.builder().alertId(alert).build());
    }

    private RestrictedZoneEventService.Request request(UUID job, UUID step) {
        var point = new PatrolFallEventService.PatientLocation(ONE,ONE,valueOf(1.28),now,session.getSessionId(),
                map.getMapId(),map.getAssetHash(),2L,ONE,ZERO);
        return new RestrictedZoneEventService.Request(event, job, step, now, "ken", valueOf(.9), zone.getZoneId(),3L,point);
    }

    @Test void previewUsesSameGeometryButCannotCreateAnAlertOrHoldPatrol() {
        assertTrue(service.observe(request(null,null),device));
        var eventCaptor=ArgumentCaptor.forClass(com.mediassistrover.backend.service.RestrictedObservations.Hint.class);
        verify(notices).publishEvent(eventCaptor.capture());
        assertEquals(event,eventCaptor.getValue().observationId());
        assertEquals(now.plusSeconds(5),eventCaptor.getValue().expiresAt());
        session.setInitializationRevision(3);
        assertThrows(BusinessRuleException.class,()->service.observe(request(null,null),device));
        session.setInitializationRevision(2);
        zone.setPolygonJson(new ObjectMapper().valueToTree(new int[][]{{2,2},{2,3},{3,3},{3,2}}));
        assertThrows(BusinessRuleException.class,()->service.observe(request(null,null),device));
        verifyNoMoreInteractions(notices);
        verifyNoInteractions(receipts,alerts,detections,jobs);
    }

    @Test void existingAlertSuppressesPreviewAndWrongJobIsRejected() {
        when(inbox.findActiveRestrictedByRobotId(robot.getRobotId())).thenReturn(List.of(Alert.builder().zone(zone).build()));
        assertFalse(service.observe(request(null,null),device));
        assertThrows(BusinessRuleException.class,()->service.observe(request(null,UUID.randomUUID()),device));
        verifyNoInteractions(receipts,alerts,detections,notices);
    }

    @Test void idleMonitoringPersistsVerifiedPointWithoutInventingAJob() {
        var result = service.record(request(null,null),device);
        assertEquals(new RestrictedZoneEventService.Result(event,alert,false),result);
        verifyNoInteractions(jobs);
        verify(navigation).requireReadyContext(robot.getRobotId(),session.getSessionId(),map.getMapId());
        var saved = ArgumentCaptor.forClass(DetectionEvent.class);
        verify(alerts).recordTracked(saved.capture(),isNull());
        assertEquals(DetectionLocationBasis.OBJECT,saved.getValue().getLocationBasis());
        assertEquals(ONE,saved.getValue().getXM());
        assertEquals(zone,saved.getValue().getZone());
        assertFalse(saved.getValue().getEventPayloadJson().has("job_id"));
        assertFalse(saved.getValue().getEventPayloadJson().has("job_step_id"));
        verify(receipts).recordRestrictedZone(eq(event),eq(robot),any(),any());
    }

    @Test void standaloneRetryAfterSessionChangeReturnsReceiptWithoutNewAlert() {
        when(receipts.duplicateRestrictedZone(eq(event),eq(robot),any())).thenReturn(Optional.of(wire.object()
                .put("detection_event_id",event.toString()).put("alert_id",alert.toString())));
        session.setInitializationRevision(3);
        assertTrue(service.record(request(null,null),device).duplicate());
        verifyNoInteractions(jobs,navigation,profiles,alerts,detections);
    }

    @Test void partialPatrolContextCannotBecomeStandalone() {
        assertThrows(BusinessRuleException.class, () -> service.record(request(UUID.randomUUID(),null),device));
        assertThrows(BusinessRuleException.class, () -> service.record(request(null,UUID.randomUUID()),device));
        verifyNoInteractions(jobs,alerts,detections);
    }

    @Test void wrongRevisionStaleProfileOrMissingViewpointCannotRaiseAnAlert() {
        when(profiles.currentProfileAcknowledged(robot,link)).thenReturn(false);
        assertThrows(BusinessRuleException.class, () -> service.record(request(null,null),device));
        when(profiles.currentProfileAcknowledged(robot,link)).thenReturn(true);
        session.setInitializationRevision(3);
        assertThrows(BusinessRuleException.class, () -> service.record(request(null,null),device));
        session.setInitializationRevision(2);
        when(locations.viewpoint(session,now)).thenReturn(null);
        assertThrows(BusinessRuleException.class, () -> service.record(request(null,null),device));
        verifyNoInteractions(alerts,detections);
    }

    @Test void personOutsideZoneCannotRaiseAnAlert() {
        zone.setPolygonJson(new ObjectMapper().valueToTree(new int[][]{{2,2},{2,3},{3,3},{3,2}}));
        assertThrows(BusinessRuleException.class, () -> service.record(request(null,null),device));
        verifyNoInteractions(alerts,detections);
    }

    @Test void suppliedPatrolStillRequiresTheRunningStepAndPreservesItsIdentity() {
        UUID jobId = UUID.randomUUID(), stepId = UUID.randomUUID();
        var step = JobStep.builder().jobStepId(stepId).stepTypeSnapshot("MOVE").status(JobStepStatus.RUNNING).build();
        var patrol = Job.builder().jobId(jobId).robot(robot).map(map).workflow(Workflow.builder().serviceType("PATROL").build())
                .beOrchestrated(true).schemaVersion(3).status(JobStatus.RUNNING).selectedJobStep(step).build();
        when(jobs.lockById(jobId)).thenReturn(Optional.of(patrol));
        assertThrows(BusinessRuleException.class, () -> service.record(request(jobId,UUID.randomUUID()),device));
        service.record(request(jobId,stepId),device);
        verify(alerts).recordTracked(any(),same(step));
    }
}
