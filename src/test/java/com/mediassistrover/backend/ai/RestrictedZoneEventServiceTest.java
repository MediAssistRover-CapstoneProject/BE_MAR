package com.mediassistrover.backend.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.exception.ConflictException;
import com.mediassistrover.backend.mqtt.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.DevicePrincipal;
import com.mediassistrover.backend.service.NavigationProfileService;
import com.mediassistrover.backend.service.NavigationSessionService;
import com.mediassistrover.backend.service.PatrolInterruptionEvents;
import com.mediassistrover.backend.service.SosResponderRouting;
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
    final Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    final MqttWire wire = new MqttWire();
    final JobRepository jobs = mock(JobRepository.class);
    final NavigationSessionService navigation = mock(NavigationSessionService.class);
    final NavigationProfileService profiles = mock(NavigationProfileService.class);
    final PatrolFallEventService locations = mock(PatrolFallEventService.class);
    final DetectionEventRepository detections = mock(DetectionEventRepository.class);
    final RestrictedIntrusionAlertService alerts = mock(RestrictedIntrusionAlertService.class);
    final MonitoringIngestionReceiptRepository receiptStore = mock(MonitoringIngestionReceiptRepository.class);
    final MonitoringReceiptService receipts = spy(new MonitoringReceiptService(receiptStore,wire,clock,mapper));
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
                wire, clock,notices,inbox);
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

    private RestrictedZoneEventService.Request estimated(String source, double x, double confidence) {
        var point=new PatrolFallEventService.PatientLocation(valueOf(x),ONE,valueOf(1.05),now,session.getSessionId(),
                map.getMapId(),map.getAssetHash(),2L,ONE,valueOf(.16));
        return new RestrictedZoneEventService.Request(event,null,null,now,"yolov8n-pose-ken-fall-v2",
                valueOf(confidence),zone.getZoneId(),3L,point,source);
    }

    private ObjectNode pairedHips() {
        ObjectNode body=mapper.valueToTree(estimated("KEN_BODY_PAIR",.15,.75));
        var current=(ObjectNode)body.get("personLocation");
        current.put("floorHeightM",.30).put("rangeM",4).put("depthSkewMs",40);
        body.set("previousBodyLocation",current.deepCopy().put("capturedAt",now.minusSeconds(1).toString())
                .put("xM",.05).put("floorHeightM",-.08).put("depthSkewMs",-40));
        return body.put("previousConfidence",.75);
    }

    private RestrictedZoneEventService.Request parse(ObjectNode body) {
        return mapper.convertValue(body,RestrictedZoneEventService.Request.class);
    }

    private void reject(ObjectNode body) {
        var request=parse(body);
        assertThrows(BusinessRuleException.class,()->service.record(request,device),body::toString);
    }

    @Test void pairedHipEvidenceAtInclusiveLimitsCreatesOneTrackedIntrusionAndIdentifiesSourceToStaff() {
        var request=parse(pairedHips());
        assertEquals(new RestrictedZoneEventService.Result(event,alert,false),service.record(request,device));
        var saved=ArgumentCaptor.forClass(DetectionEvent.class);
        verify(alerts).recordTracked(saved.capture(),isNull());
        var detection=saved.getValue();
        assertEquals(DetectionEventType.RESTRICTED_INTRUSION,detection.getEventType());
        assertEquals(DetectionLocationBasis.OBJECT,detection.getLocationBasis());
        assertEquals(request.personLocation().xM(),detection.getXM());
        var payload=detection.getEventPayloadJson();
        assertEquals("KEN_BODY_PAIR",payload.path("location_source").asText());
        assertEquals(.75,payload.path("previous_confidence").asDouble());
        assertEquals(PatrolFallEventService.patientPayload(request.previousBodyLocation(),wire),payload.get("previous_body_location"));
        assertEquals(PatrolFallEventService.patientPayload(request.personLocation(),wire),payload.get("person_location"));
        verify(locations).viewpoint(session,now);
        verifyNoMoreInteractions(locations);

        var routing=mock(SosResponderRouting.class);
        when(routing.resolve(map,now,null)).thenReturn(new SosResponderRouting.Assignment(
                EmergencyIncident.SosRoutingStatus.NO_ACTIVE_SHIFT,null,null,null,"NO_CHECKED_IN_STAFF"));
        when(inbox.saveAndFlush(any(Alert.class))).thenAnswer(i->{
            Alert result=i.getArgument(0);
            result.setAlertId(alert);
            return result;
        });
        var interruptions=mock(PatrolInterruptionEvents.class);
        var staff=new RestrictedIntrusionAlertService(new AiProperties(),inbox,mock(AlertRecipientRepository.class),
                routing,mapper,clock,interruptions,notices).recordTracked(detection,null);
        assertEquals("KEN_BODY_PAIR",staff.getDataJson().path("location_source").asText());
        assertTrue(staff.getMessage().contains("hông"));
        verify(interruptions).hold(robot.getRobotId(),"RESTRICTED_ALERT",alert);
    }

    @Test void pairedRetryReusesReceiptAfterRelocalizationButChangingEitherSampleOrSourceConflicts() {
        var body=pairedHips();
        service.record(parse(body),device);
        var stored=ArgumentCaptor.forClass(MonitoringIngestionReceipt.class);
        verify(receiptStore).saveAndFlush(stored.capture());
        when(receiptStore.findById(event)).thenReturn(Optional.of(stored.getValue()));
        session.setInitializationRevision(3);
        assertEquals(new RestrictedZoneEventService.Result(event,alert,true),service.record(parse(body),device));
        for(var key:List.of("previousBodyLocation","personLocation")) {
            var changed=body.deepCopy();
            ((ObjectNode)changed.get(key)).put("xM",.1);
            assertThrows(ConflictException.class,()->service.record(parse(changed),device));
        }
        assertThrows(ConflictException.class,()->service.record(parse(body.deepCopy().put("previousConfidence",.9)),device));
        body.remove(List.of("locationSource","previousBodyLocation","previousConfidence"));
        assertThrows(ConflictException.class,()->service.record(parse(body),device));
        verify(alerts).recordTracked(any(),isNull());
        verify(detections).saveAndFlush(any());
    }

    @Test void onlyExplicitCompleteKenHipPairsCanUseTheNewFormalPath() {
        assertThrows(BusinessRuleException.class,()->service.observe(parse(pairedHips()),device));
        for(var key:List.of("previousBodyLocation","previousConfidence","locationSource")) {
            var body=pairedHips();
            body.remove(key);
            reject(body);
        }
        for(var source:List.of("FEET","KEN_BODY","KEN_BOX","OTHER"))
            reject(pairedHips().put("locationSource",source));
        reject(pairedHips().put("algorithm","other"));
        for(var key:List.of("confidence","previousConfidence")) {
            reject(pairedHips().put(key,.749));
            reject(pairedHips().put(key,1.01));
        }
        verifyNoInteractions(alerts,detections,notices);
    }

    @Test void bothHipSamplesNeedCurrentSessionDepthAndZoneClearance() {
        for(var key:List.of("previousBodyLocation","personLocation")) {
            var body=pairedHips();
            ((ObjectNode)body.get("personLocation")).put("xM",.10);
            var point=(ObjectNode)body.get(key);
            var invalid=Map.of("navigationSessionId",UUID.randomUUID(),"mapId",UUID.randomUUID(),"mapAssetHash","outdated",
                    "initializationRevision",1,"depthSkewMs",-40.01,"rangeM",4.01,"floorHeightM",.301,"xM",.049);
            invalid.forEach((field,value)->{
                var original=point.replace(field,mapper.valueToTree(value));
                reject(body);
                point.set(field,original);
            });
            point.put("floorHeightM",-.081);
            reject(body);
            point.remove("floorHeightM");
            reject(body);
            var outside=pairedHips();
            ((ObjectNode)outside.get("personLocation")).put("xM",1.95);
            ((ObjectNode)outside.get("previousBodyLocation")).put("xM",1.95);
            ((ObjectNode)outside.get(key)).put("xM",2.01);
            reject(outside);
        }
        verifyNoInteractions(alerts,detections,notices);
    }

    @Test void hipPairRequiresTwoOrderedCloseExposuresAndOneFreshViewpoint() {
        var body=pairedHips();
        var first=(ObjectNode)body.get("previousBodyLocation");
        first.remove("capturedAt");
        reject(body);
        for(var time:List.of(now,now.plusMillis(1),now.minusSeconds(1).minusNanos(1))) {
            first.put("capturedAt",time.toString());
            reject(body);
        }
        first.put("capturedAt",now.minusSeconds(1).toString()).put("xM",.07).put("yM",1.08);
        reject(body);
        when(locations.viewpoint(session,now)).thenReturn(new PatrolFallEventService.Viewpoint(ZERO,ZERO,now.plusMillis(1001)));
        reject(pairedHips());
        verifyNoInteractions(alerts,detections,notices);
    }

    @Test void kenHintsUseMeasuredHeightAndNeverWriteIncidents() {
        for(var source:List.of("KEN_BODY","KEN_BOX")) {
            var input=estimated(source,source.equals("KEN_BODY") ? .05 : .07,.91);
            assertTrue(service.observe(input,device));
            assertThrows(BusinessRuleException.class,()->service.record(input,device));
        }
        var hints=ArgumentCaptor.forClass(com.mediassistrover.backend.service.RestrictedObservations.Hint.class);
        verify(notices,times(2)).publishEvent(hints.capture());
        assertEquals(List.of("KEN_BODY","KEN_BOX"),hints.getAllValues().stream().map(h->h.locationSource()).toList());
        assertTrue(hints.getAllValues().stream().allMatch(h->"SUSPECTED".equals(h.status())));
        verifyNoInteractions(receipts,alerts,detections,jobs);
    }

    @Test void observationWireFormatSupportsOldPiAndExposesItsOwnSchema() throws Exception {
        var type=RestrictedZoneEventService.Request.class;
        ObjectNode input=mapper.valueToTree(estimated("KEN_BODY",1,.91));
        assertTrue(service.observe(mapper.treeToValue(input,type),device));
        input.remove("locationSource");
        assertEquals("FEET",mapper.treeToValue(input,type).locationSource());
        var schema=io.swagger.v3.core.converter.ModelConverters.getInstance().read(type)
                .get("RestrictedZoneObservationRequest");
        assertNotNull(schema);
        assertTrue(schema.getProperties().keySet().containsAll(List.of("zoneId","locationSource","personLocation",
                "previousBodyLocation","previousConfidence")));
    }

    @Test void noEstimatesFromNearEdgeWeakOrStaleMeasurements() {
        for(var input:List.of(estimated("KEN_BODY",.049,.91),estimated("KEN_BOX",.069,.91),
                estimated("KEN_BODY",1,.74),estimated("KEN_BOX",1,.79),estimated("UNKNOWN",1,.95)))
            assertThrows(BusinessRuleException.class,()->service.observe(input,device));
        session.setInitializationRevision(3);
        assertThrows(BusinessRuleException.class,()->service.observe(estimated("KEN_BODY",1,.91),device));
        verifyNoInteractions(receipts,alerts,detections,notices);
    }

    @Test void previewUsesSameGeometryButCannotCreateAnAlertOrHoldPatrol() {
        assertTrue(service.observe(request(null,null),device));
        var eventCaptor=ArgumentCaptor.forClass(com.mediassistrover.backend.service.RestrictedObservations.Hint.class);
        verify(notices).publishEvent(eventCaptor.capture());
        assertEquals(event,eventCaptor.getValue().observationId());
        assertEquals("FEET",eventCaptor.getValue().locationSource());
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
        assertEquals("FEET",saved.getValue().getEventPayloadJson().path("location_source").asText());
        verify(receipts).recordRestrictedZone(eq(event),eq(robot),argThat(payload->!payload.has("location_source")),any());
    }

    @Test void standaloneRetryAfterSessionChangeReturnsReceiptWithoutNewAlert() {
        doReturn(Optional.of(wire.object().put("detection_event_id",event.toString()).put("alert_id",alert.toString())))
                .when(receipts).duplicateRestrictedZone(eq(event),eq(robot),any());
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
