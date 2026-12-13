package com.mediassistrover.backend.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.ai.RobotFallEventService.EstimateMethod;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.exception.ConflictException;
import com.mediassistrover.backend.mqtt.MqttProperties;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.service.EmergencyFlowService;
import org.junit.jupiter.api.*;
import org.springframework.security.access.AccessDeniedException;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class VisionDetectionIngestionServiceTest {
    private final RobotRepository robots=mock(RobotRepository.class);
    private final DetectionEventRepository detections=mock(DetectionEventRepository.class);
    private final EmergencyIncidentRepository incidents=mock(EmergencyIncidentRepository.class);
    private final MonitoringReceiptService receipts=mock(MonitoringReceiptService.class);
    private final EmergencyFlowService emergencies=mock(EmergencyFlowService.class);
    private final MqttProperties mqtt=new MqttProperties();
    private final ObjectMapper json=new ObjectMapper();
    private final Instant now=Instant.parse("2026-11-12T03:00:00Z");
    private final UUID robotId=UUID.randomUUID();
    private VisionDetectionIngestionService service;

    @BeforeEach
    void setup() {
        mqtt.setEnabled(true);mqtt.setRobotIds(Set.of(robotId));
        var robot=Robot.builder().robotId(robotId).status(RobotStatus.IDLE)
                .currentMap(FacilityMap.builder().mapId(UUID.randomUUID()).build()).build();
        when(robots.findByIdForUpdate(robotId)).thenReturn(Optional.of(robot));
        var created = (org.mockito.stubbing.Answer<EmergencyFlowService.Result>) invocation -> {
            var incident=EmergencyIncident.builder().incidentId(UUID.randomUUID()).build();
            return new EmergencyFlowService.Result(incident,new ServiceRequest(),new Alert(),null);
        };
        when(emergencies.create(any())).thenAnswer(created);
        when(emergencies.createForStaffReview(any())).thenAnswer(created);
        service=new VisionDetectionIngestionService(mqtt,robots,detections,incidents,receipts,emergencies,
                Clock.fixed(now,ZoneOffset.UTC));
    }

    @Test
    void mapsAllEmergencyVisionTypes() {
        assertMapping("SUSPECTED_FALL",DetectionEventType.SUSPECTED_FALL,"AI_SUSPECTED_FALL",
                EmergencyIncidentSeverity.WARNING);
        assertMapping("SUSPECTED_SEIZURE",DetectionEventType.SUSPECTED_SEIZURE,"AI_SUSPECTED_SEIZURE",
                EmergencyIncidentSeverity.CRITICAL);
        assertMapping("GESTURE_SOS",DetectionEventType.SOS_SIGNAL,"AI_GESTURE_SOS",
                EmergencyIncidentSeverity.CRITICAL);
    }

    @Test
    void simulatedVisionStoresOnlyDetectionAndReceipt() {
        ObjectNode payload = payload("SUSPECTED_FALL").put("simulation", true);
        var result = service.ingest(robotId, payload);
        assertNull(result.incidentId());
        assertFalse(result.duplicate());
        verify(detections).saveAndFlush(any());
        verify(receipts).recordVision(eq(result.detectionEventId()), any(), same(payload),
                argThat(provenance -> provenance.path("simulation").asBoolean()));
        verifyNoInteractions(emergencies);
    }

    @Test
    void duplicateEventDoesNotCreateAnotherDetectionOrCall() {
        ObjectNode payload=payload("SUSPECTED_FALL");UUID id=UUID.fromString(payload.path("event_id").asText());
        UUID incidentId=UUID.randomUUID();
        when(receipts.duplicateVision(eq(id),any(),same(payload))).thenReturn(true);
        when(incidents.findByDetectionEventDetectionEventId(id))
                .thenReturn(Optional.of(EmergencyIncident.builder().incidentId(incidentId).build()));
        var result=service.ingest(robotId,payload);
        assertTrue(result.duplicate());assertEquals(incidentId,result.incidentId());
        verify(detections,never()).saveAndFlush(any());verifyNoInteractions(emergencies);
    }


    @Test
    void continuousTransitionDuringMoveReportsWithoutAJobOrReadyPose() {
        var f = new ContinuousFixture(now);
        // A recovery hold disables dispatch, while an authenticated camera
        // observation still reaches staff for review.
        f.robot.setStatus(RobotStatus.ERROR);
        var link = f.links.findById(f.robotId).orElseThrow();
        link.setDispatchReady(false);
        var result = f.service.record(f.request(PatrolFallEventService.DetectionKind.FALL_TRANSITION, null), f.device, null);
        assertFalse(result.duplicate());
        verify(f.emergencies).createForStaffReview(argThat(command -> command.xM() == null && command.yM() == null
                && command.data().path("location_basis").asText().equals("UNKNOWN")));
        verify(f.emergencies, never()).create(any());
        verifyNoInteractions(f.navigation);
        verify(f.registry).observationFresh(link);
        verify(f.registry, never()).fresh(any());
    }

    @Test
    void personAlreadyOnFloorRequiresActualSynchronizedDepth() {
        var f = new ContinuousFixture(now);
        assertThrows(com.mediassistrover.backend.exception.BusinessRuleException.class,
                () -> f.service.record(f.request(PatrolFallEventService.DetectionKind.PERSON_ON_FLOOR, null), f.device, null));
        verifyNoInteractions(f.emergencies, f.detections);
    }

    @Test
    void optedInCameraOnlyFloorObservationCreatesStaffReviewWithoutCoordinates() {
        var f = new ContinuousFixture(now);
        var request = new RobotFallEventService.Request(UUID.randomUUID(), UUID.randomUUID(), now,
                new java.math.BigDecimal(".9"), "test-model", PatrolFallEventService.DetectionKind.PERSON_ON_FLOOR,
                null, true);
        assertFalse(f.service.record(request, f.device, null).duplicate());
        verify(f.detections).saveAndFlush(argThat(detection -> detection.getLocationBasis() == DetectionLocationBasis.UNKNOWN
                && detection.getXM() == null && detection.getYM() == null
                && detection.getEventPayloadJson().path("floor_evidence").asText().equals("CAMERA_ONLY")));
        verify(f.emergencies).createForStaffReview(argThat(command -> command.xM() == null && command.yM() == null
                && !command.data().has("robot_viewpoint") && !command.data().has("patient_location")
                && command.data().path("patient_location_status").asText().equals("UNAVAILABLE")
                && command.data().path("floor_evidence").asText().equals("CAMERA_ONLY")));
        verify(f.emergencies, never()).create(any());
        verifyNoInteractions(f.navigation);
    }

    @Test
    void cameraOnlyFloorObservationRetainsVerifiedRobotViewpoint() {
        var f = new ContinuousFixture(now);
        var session = new RobotNavigationSession();
        session.setSessionId(UUID.randomUUID());
        session.setMap(f.map);
        session.setMapAssetHash(f.map.getAssetHash());
        session.setExpiresAt(now.plusSeconds(3600));
        when(f.sessions.findById(f.robotId)).thenReturn(Optional.of(session));
        when(f.locationEvidence.viewpoint(session, now)).thenReturn(
                new PatrolFallEventService.Viewpoint(java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, now));
        var request = new RobotFallEventService.Request(UUID.randomUUID(), UUID.randomUUID(), now,
                new java.math.BigDecimal(".9"), "test-model", PatrolFallEventService.DetectionKind.PERSON_ON_FLOOR,
                null, true);
        f.service.record(request, f.device, null);
        verify(f.emergencies).createForStaffReview(argThat(command -> command.xM() == null && command.yM() == null
                && !command.data().has("patient_location")
                && command.data().path("robot_viewpoint").path("x_m").asDouble() == 1.0
                && command.data().path("robot_viewpoint").path("captured_at").asText().equals(now.toString())));
    }

    @Test
    void stalePatientPositionStillCreatesStaffReviewWhenDeviceAllowsIt() {
        var f = new ContinuousFixture(now);
        var stale = new PatrolFallEventService.PatientLocation(java.math.BigDecimal.ONE, java.math.BigDecimal.ONE,
                java.math.BigDecimal.ONE, now, UUID.randomUUID(), f.map.getMapId(), f.map.getAssetHash(), 1L,
                java.math.BigDecimal.ZERO, new java.math.BigDecimal("0.2"));
        assertThrows(com.mediassistrover.backend.exception.BusinessRuleException.class,
                () -> f.service.record(f.request(PatrolFallEventService.DetectionKind.PERSON_ON_FLOOR, stale), f.device, null));
        var request = new RobotFallEventService.Request(UUID.randomUUID(), UUID.randomUUID(), now,
                new java.math.BigDecimal(".9"), "test-model", PatrolFallEventService.DetectionKind.PERSON_ON_FLOOR, stale, true);
        assertFalse(f.service.record(request, f.device, null).duplicate());
        verify(f.emergencies).createForStaffReview(argThat(command -> command.xM() == null && command.yM() == null
                && !command.data().has("patient_location")
                && command.data().path("patient_location_status").asText().equals("REJECTED")
                && command.data().path("floor_evidence").asText().equals("CAMERA_ONLY")));
    }

    @Test
    void continuousSuspicionCoalescesAnActiveIncidentInsteadOfOpeningAnotherCall() {
        var f = new ContinuousFixture(now);
        var detectionId = UUID.randomUUID();
        var incidentId = UUID.randomUUID();
        when(f.incidents.findFirstByRobotRobotIdAndIncidentTypeAndArchivedAtIsNullOrderByOccurredAtDesc(any(), any()))
                .thenReturn(Optional.of(EmergencyIncident.builder().incidentId(incidentId).status(EmergencyIncidentStatus.OPEN).map(f.map)
                        .occurredAt(now.minusSeconds(10)).detectionEvent(DetectionEvent.builder().detectionEventId(detectionId).build()).build()));
        var request = f.request(PatrolFallEventService.DetectionKind.FALL_TRANSITION, null);
        var result = f.service.record(request, f.device, null);
        assertTrue(result.duplicate());assertEquals(incidentId, result.incidentId());
        assertEquals(detectionId, result.detectionEventId());
        verify(f.receipts).recordContinuousFall(eq(request.eventId()), same(f.robot), any(),
                argThat(provenance -> provenance.path("incident_id").asText().equals(incidentId.toString())));
        verifyNoInteractions(f.emergencies, f.detections);
    }

    @Test
    void anOldOpenReviewOrDifferentPatientLocationCannotSuppressANewAlert() {
        var f = new ContinuousFixture(now);
        var old = EmergencyIncident.builder().incidentId(UUID.randomUUID()).status(EmergencyIncidentStatus.OPEN).map(f.map)
                .occurredAt(now.minusSeconds(60)).detectionEvent(DetectionEvent.builder()
                        .detectionEventId(UUID.randomUUID()).locationBasis(DetectionLocationBasis.OBJECT)
                        .xM(java.math.BigDecimal.ONE).yM(java.math.BigDecimal.ONE).build()).build();
        when(f.incidents.findFirstByRobotRobotIdAndIncidentTypeAndArchivedAtIsNullOrderByOccurredAtDesc(any(), any()))
                .thenReturn(Optional.of(old));
        assertFalse(f.service.record(f.request(PatrolFallEventService.DetectionKind.FALL_TRANSITION, null), f.device, null).duplicate());
        verify(f.emergencies).createForStaffReview(any());
        old.setOccurredAt(now.minusSeconds(5));
        var distant = new PatrolFallEventService.PatientLocation(new java.math.BigDecimal("4"), java.math.BigDecimal.ONE,
                java.math.BigDecimal.ONE, now, UUID.randomUUID(), f.map.getMapId(), f.map.getAssetHash(), 1L,
                java.math.BigDecimal.ZERO, new java.math.BigDecimal(".2"));
        assertFalse(RobotFallEventService.coalesces(old, distant, f.map, now, 30, 1.));
        var near = new PatrolFallEventService.PatientLocation(new java.math.BigDecimal("1.2"), java.math.BigDecimal.ONE,
                java.math.BigDecimal.ONE, now, UUID.randomUUID(), f.map.getMapId(), f.map.getAssetHash(), 1L,
                java.math.BigDecimal.ZERO, new java.math.BigDecimal(".2"));
        assertTrue(RobotFallEventService.coalesces(old, near, f.map, now, 30, 1.));
    }

    @Test
    void exactContinuousRetryReplaysEvenAfterMqttDisconnects() {
        var f = new ContinuousFixture(now);
        UUID detectionId = UUID.randomUUID(), incidentId = UUID.randomUUID();
        when(f.receipts.duplicateContinuousFall(any(), any(), any())).thenReturn(Optional.of(
                json.createObjectNode().put("incident_id", incidentId.toString()).put("detection_event_id", detectionId.toString())));
        var result = f.service.record(f.request(PatrolFallEventService.DetectionKind.FALL_TRANSITION, null), f.device, null);
        assertTrue(result.duplicate());assertEquals(incidentId, result.incidentId());
        verifyNoInteractions(f.links, f.emergencies, f.detections);
    }

    @Test
    void sustainedFloorPersonUsesVerifiedDepthAndDoesNotConfirmAnEmergencyAutomatically() {
        var f = new ContinuousFixture(now);
        var session = new RobotNavigationSession();session.setRobotId(f.robotId);session.setSessionId(UUID.randomUUID());
        session.setMap(f.map);session.setMapAssetHash(f.map.getAssetHash());session.setInitializationRevision(1);
        session.setExpiresAt(now.plusSeconds(3600));
        when(f.sessions.findById(f.robotId)).thenReturn(Optional.of(session));
        when(f.locationEvidence.viewpoint(session, now)).thenReturn(
                new PatrolFallEventService.Viewpoint(new java.math.BigDecimal("1"), new java.math.BigDecimal("1"), now));
        var location = new PatrolFallEventService.PatientLocation(new java.math.BigDecimal("2"), new java.math.BigDecimal("2"),
                new java.math.BigDecimal("1"), now, session.getSessionId(), f.map.getMapId(), f.map.getAssetHash(), 1L,
                java.math.BigDecimal.ZERO, new java.math.BigDecimal("0.2"));
        assertFalse(f.service.record(f.request(PatrolFallEventService.DetectionKind.PERSON_ON_FLOOR, location), f.device, null).duplicate());
        verify(f.emergencies).createForStaffReview(argThat(command ->
                command.data().path("detection_kind").asText().equals("PERSON_ON_FLOOR")
                && command.data().path("floor_evidence").asText().equals("RGBD_VERIFIED")
                && command.data().path("patient_location").path("floor_height_m").asDouble() == .2
                && command.description().contains("nằm gần sàn")));
        verify(f.emergencies, never()).create(any());
        var tooHigh = new PatrolFallEventService.PatientLocation(location.xM(), location.yM(), location.rangeM(), now,
                session.getSessionId(), f.map.getMapId(), f.map.getAssetHash(), 1L, java.math.BigDecimal.ZERO,
                new java.math.BigDecimal("0.7"));
        assertThrows(com.mediassistrover.backend.exception.BusinessRuleException.class,
                () -> PatrolFallEventService.requireFloorEvidence(PatrolFallEventService.DetectionKind.PERSON_ON_FLOOR, tooHigh));
    }

    @Nested
    class CheckpointLocation {
        final ContinuousFixture f = new ContinuousFixture(now);
        final JobStep step = JobStep.builder().jobStepId(UUID.randomUUID()).status(JobStepStatus.RUNNING)
                .stepTypeSnapshot("EXECUTE_SENSING").startedAt(now.minusSeconds(1))
                .resolvedInputsJson(json.createObjectNode().put("fall_detection", true)).build();
        final Job job = Job.builder().jobId(UUID.randomUUID()).robot(f.robot).map(f.map).status(JobStatus.RUNNING)
                .workflow(Workflow.builder().serviceType("PATROL").workflowCode("WF_PATROL_CHECK").build())
                .selectedJobStep(step).build();
        final UUID sessionId = UUID.randomUUID();
        final String model = "yolov8n-pose-ken-fall-v2-base-fallback";
        PatrolFallEventService checkpoint;

        @BeforeEach void enabledCheckpoint() {
            var steps = mock(JobStepRepository.class);
            var jobs = mock(JobRepository.class);
            var poses = mock(com.mediassistrover.backend.mqtt.NavigationLivePoseService.class);
            when(steps.findJobId(step.getJobStepId())).thenReturn(Optional.of(job.getJobId()));
            when(jobs.lockById(job.getJobId())).thenReturn(Optional.of(job));
            var link = new RobotMqttSession();
            link.setHelloJson(json.createObjectNode().set("capabilities", json.createArrayNode().add("PATROL_FALL")));
            when(f.links.findById(f.robotId)).thenReturn(Optional.of(link));
            when(f.registry.fresh(link)).thenReturn(true);
            var session = new RobotNavigationSession();
            session.setSessionId(sessionId);
            session.setRobotId(f.robotId);
            session.setMap(f.map);
            session.setMapAssetHash(f.map.getAssetHash());
            session.setInitializationRevision(1);
            when(f.sessions.findById(f.robotId)).thenReturn(Optional.of(session));
            var pose = json.createObjectNode().put("navigationSessionId", sessionId.toString())
                    .put("mapId", f.map.getMapId().toString()).put("mapAssetHash", f.map.getAssetHash())
                    .put("initializationRevision", 1L).put("capturedAt", now.toString());
            pose.putObject("pose").put("xM", 1.).put("yM", 1.);
            when(poses.nearest(f.robotId, now, Duration.ofSeconds(2))).thenReturn(pose);
            checkpoint = new PatrolFallEventService(f.scope, steps, jobs, f.robots, f.links, f.registry, f.sessions,
                    f.navigation, poses, f.detections, f.incidents, mock(ServiceRequestRepository.class),
                    f.receipts, f.emergencies, new com.mediassistrover.backend.mqtt.MqttWire(), Clock.fixed(now, ZoneOffset.UTC));
        }

        PatrolFallEventService.Request report(String algorithm, boolean review, EstimateMethod method, int skew) {
            var sample = new PatrolFallEventService.PatientLocation(new BigDecimal("1.55"), BigDecimal.ONE,
                    new BigDecimal(".6"), now, sessionId, f.map.getMapId(), f.map.getAssetHash(),
                    1L, BigDecimal.valueOf(skew), new BigDecimal(".02"));
            return new PatrolFallEventService.Request(UUID.randomUUID(), step.getJobStepId(), now, BigDecimal.ONE,
                    algorithm, null, PatrolFallEventService.DetectionKind.PERSON_ON_FLOOR, review, sample, method);
        }

        @Test void acceptsBothKenEstimatesOnTheActiveStepWithoutRoutingToTheRobot() {
            for (var method : EstimateMethod.values()) {
                var report = report(model, true, method, 2);
                var result = checkpoint.record(report, f.device, null);
                assertEquals(report.eventId(), result.detectionEventId());
                var cmd = org.mockito.ArgumentCaptor.forClass(EmergencyFlowService.Command.class);
                verify(f.emergencies, atLeastOnce()).createForStaffReview(cmd.capture());
                var command = cmd.getValue();
                assertNull(command.xM());
                assertNull(command.yM());
                assertEquals(DetectionLocationBasis.UNKNOWN, command.detectionEvent().getLocationBasis());
                assertEquals("ESTIMATED", command.data().path("patient_location_status").asText());
                assertEquals(1., command.data().path("robot_viewpoint").path("x_m").asDouble());
                var point = command.data().path("patient_location_estimate");
                assertEquals(method.name(), point.path("method").asText());
                assertEquals(1.55, point.path("x_m").asDouble());
                assertFalse(command.data().has("patient_location"));
            }
        }

        @Test void rejectedOptionalEstimateKeepsTheKenVisualReview() {
            checkpoint.record(report(model, true, EstimateMethod.KEN_BOX_CLUSTER, 41), f.device, null);
            var saved = org.mockito.ArgumentCaptor.forClass(DetectionEvent.class);
            verify(f.detections).saveAndFlush(saved.capture());
            var data = saved.getValue().getEventPayloadJson();
            assertFalse(data.has("patient_location_estimate"));
            assertFalse(data.has("patient_location_estimate_candidate"));
            assertEquals("CAMERA_ONLY", data.path("floor_evidence").asText());
            verify(f.emergencies).createForStaffReview(any());
        }

        @Test void checkpointRequiresKenVisualAuthorizationAndAnActivePatrol() {
            var box = EstimateMethod.KEN_BOX_CLUSTER;
            assertThrows(BusinessRuleException.class, () -> checkpoint.record(report("other", true, box, 1), f.device, null));
            assertThrows(BusinessRuleException.class, () -> checkpoint.record(report(model, false, box, 1), f.device, null));
            step.setStatus(JobStepStatus.SUCCEEDED);
            assertThrows(BusinessRuleException.class, () -> checkpoint.record(report(model, true, box, 1), f.device, null));
            verifyNoInteractions(f.emergencies);
        }
    }

    @Nested
    class FollowUpLocation {
        final ContinuousFixture f = new ContinuousFixture(now);
        final UUID event = UUID.randomUUID(), monitoring = UUID.randomUUID(), tracking = UUID.randomUUID();
        final RobotNavigationSession session = new RobotNavigationSession();
        final Instant observed = now.minusSeconds(4);
        final EmergencyIncident incident = EmergencyIncident.builder().incidentId(UUID.randomUUID())
                .robot(f.robot).map(f.map).status(EmergencyIncidentStatus.IN_PROGRESS).occurredAt(observed)
                .incidentType(EmergencyIncident.SUSPECTED_FALL_TYPE).build();

        @BeforeEach void initialReportWithoutDepth() {
            session.setRobotId(f.robotId);
            session.setSessionId(UUID.randomUUID());
            session.setMap(f.map);
            session.setMapAssetHash(f.map.getAssetHash());
            session.setInitializationRevision(1);
            session.setCreatedAt(now.minusSeconds(90));
            session.setExpiresAt(now.plusSeconds(600));
            when(f.sessions.findById(f.robotId)).thenReturn(Optional.of(session));
            when(f.locationEvidence.viewpoint(session, observed)).thenReturn(
                    new PatrolFallEventService.Viewpoint(BigDecimal.ZERO, BigDecimal.ONE, observed));
            when(f.locationEvidence.viewpoint(session, now)).thenReturn(
                    new PatrolFallEventService.Viewpoint(BigDecimal.ONE, BigDecimal.ONE, now));
            var request = new RobotFallEventService.Request(event, monitoring, observed, BigDecimal.ONE,
                    "yolov8n-pose-ken-fall-v2-base-fallback", PatrolFallEventService.DetectionKind.FALL_TRANSITION,
                    null, false, null, null, 8L, tracking);
            assertTrue(f.service.record(request, f.device, null).locationPending());
            var saved = org.mockito.ArgumentCaptor.forClass(DetectionEvent.class);
            verify(f.detections).saveAndFlush(saved.capture());
            incident.setDetectionEvent(saved.getValue());
            when(f.incidents.lockByRobotAndDetection(f.robotId, event)).thenReturn(Optional.of(incident));
        }

        RobotFallEventService.LocationUpdate sample(Instant at, String x, String height, int skew) {
            var location = new PatrolFallEventService.PatientLocation(new BigDecimal(x), BigDecimal.ONE,
                    new BigDecimal(".6"), at, session.getSessionId(), f.map.getMapId(), f.map.getAssetHash(),
                    session.getInitializationRevision(), BigDecimal.valueOf(skew), new BigDecimal(height));
            return new RobotFallEventService.LocationUpdate(monitoring, 8L, tracking, location);
        }

        @Test void kenEstimateIsOptionalOnTheFirstVisualAlertAndNeverBecomesAVerifiedPoint() {
            for (var method : EstimateMethod.values()) {
                for (int skew : new int[]{1, 41}) {
                    var candidate = sample(now, "1.55", ".01", skew).patientLocation();
                    var request = new RobotFallEventService.Request(UUID.randomUUID(), monitoring, now, BigDecimal.ONE,
                            "yolov8n-pose-ken-fall-v2", PatrolFallEventService.DetectionKind.PERSON_ON_FLOOR,
                            null, true, null, candidate, 8L, tracking, method);
                    var receipt = f.service.record(request, f.device, null);
                    assertTrue(receipt.locationPending());
                    assertEquals(skew > 40 ? null : method, receipt.estimateMethod());
                    var saved = org.mockito.ArgumentCaptor.forClass(DetectionEvent.class);
                    verify(f.detections, atLeastOnce()).saveAndFlush(saved.capture());
                    var detection = saved.getValue();
                    assertNull(detection.getXM());
                    assertNull(detection.getYM());
                    assertEquals(DetectionLocationBasis.UNKNOWN, detection.getLocationBasis());
                    var payload = detection.getEventPayloadJson();
                    assertFalse(payload.has("patient_location"));
                    assertFalse(payload.has("patient_location_estimate_candidate"));
                    assertEquals(skew > 40 ? "UNAVAILABLE" : "ESTIMATED", payload.path("patient_location_status").asText());
                    assertEquals(skew > 40 ? null : method.name(), payload.path("patient_location_estimate").path("method").asText(null));
                }
            }
            verify(f.emergencies, times(5)).createForStaffReview(any());
        }

        @Test void delayedKenBoxThenJointThenVerifiedUpgradeOneIncidentInOrder() {
            for (int delay : new int[]{2, 1}) {
                var at = now.minusSeconds(delay);
                when(f.locationEvidence.viewpoint(session, at)).thenReturn(
                        new PatrolFallEventService.Viewpoint(BigDecimal.ONE, BigDecimal.ONE, at));
                var method = delay == 2 ? EstimateMethod.KEN_BOX_CLUSTER : EstimateMethod.KEN_JOINT_CLUSTER;
                var update = new RobotFallEventService.LocationUpdate(monitoring, 8L, tracking, null,
                        sample(at, "1.55", ".02", 2).patientLocation(), method);
                var receipt = f.service.updateLocation(event, update, f.device);
                assertTrue(receipt.locationPending());
                assertEquals(method, receipt.estimateMethod());
                assertTrue(f.service.updateLocation(event, update, f.device).duplicate());
                assertNull(incident.getXM());
                assertNull(incident.getYM());
                var detection = incident.getDetectionEvent();
                assertNull(detection.getXM());
                assertEquals(DetectionLocationBasis.UNKNOWN, detection.getLocationBasis());
                assertEquals(method.name(), detection.getEventPayloadJson().path("patient_location_estimate").path("method").asText());
                var repeat = new RobotFallEventService.LocationUpdate(monitoring, 8L, tracking, null,
                        sample(now, "1.59", ".02", 2).patientLocation(), EstimateMethod.KEN_BOX_CLUSTER);
                assertThrows(ConflictException.class, () -> f.service.updateLocation(event, repeat, f.device));
            }
            verify(f.incidents, times(2)).advanceLocationVersion(incident.getIncidentId());
            var verified = f.service.updateLocation(event, sample(now, "1.57", ".01", 1), f.device);
            assertFalse(verified.locationPending());
            assertNull(verified.estimateMethod());
            assertEquals(new BigDecimal("1.5700"), incident.getXM());
            assertEquals(DetectionLocationBasis.OBJECT, incident.getDetectionEvent().getLocationBasis());
            verify(f.emergencies, times(1)).createForStaffReview(any());
        }

        @Test void rejectsEstimatedPositionWithoutKenEvidenceAndMixedOrOutOfBoundsUpdates() {
            var good = sample(now, "1.55", ".02", 2).patientLocation();
            var box = EstimateMethod.KEN_BOX_CLUSTER;
            for (var bad : List.of(sample(now, "1.55", ".13", 1), sample(now, "1.55", "-.07", 1),
                    sample(now, "1.55", ".01", 41), sample(now, "30", ".02", 1))) {
                var estimate = new RobotFallEventService.LocationUpdate(monitoring, 8L, tracking, null, bad.patientLocation(), box);
                assertThrows(BusinessRuleException.class, () -> f.service.updateLocation(event, estimate, f.device));
            }
            incident.getDetectionEvent().setModelVersion("other");
            for (var bad : List.of(new RobotFallEventService.LocationUpdate(monitoring, 8L, tracking, null, good, box),
                    new RobotFallEventService.LocationUpdate(monitoring, 8L, tracking, good, good, box),
                    new RobotFallEventService.LocationUpdate(monitoring, 8L, tracking, null, good, null),
                    new RobotFallEventService.LocationUpdate(monitoring, 8L, tracking, null, null, null))) {
                assertThrows(BusinessRuleException.class, () -> f.service.updateLocation(event, bad, f.device));
            }
            verify(f.incidents, never()).advanceLocationVersion(any());
            assertFalse(incident.getDetectionEvent().getEventPayloadJson().has("patient_location_estimate"));
        }

        @Test void firstAlertIncludesValidLocationOrRequestsAnotherFixWhenRejected() {
            for (int skew : new int[]{1, 41}) {
                var candidate = sample(now, "1.55", ".01", skew).patientLocation();
                var request = new RobotFallEventService.Request(UUID.randomUUID(), monitoring, now, BigDecimal.ONE,
                        "ken", PatrolFallEventService.DetectionKind.FALL_TRANSITION, candidate, false, null, null, 8L, tracking);
                assertEquals(skew > 40, f.service.record(request, f.device, null).locationPending());
            }
        }

        @Test void firstVerifiedSampleUpdatesOnlyTheSameIncidentAndCanReplay() {
            var sample = sample(now, "1.59", ".01", 1);
            var first = f.service.updateLocation(event, sample, f.device);
            assertFalse(first.duplicate());
            assertEquals(event, first.detectionEventId());
            assertEquals(incident.getIncidentId(), first.incidentId());
            assertEquals(EmergencyIncidentStatus.IN_PROGRESS, incident.getStatus());
            assertEquals(observed, incident.getOccurredAt());
            assertEquals(new BigDecimal("1.5900"), incident.getXM());
            var detection = incident.getDetectionEvent();
            assertEquals(incident.getXM(), detection.getXM());
            assertEquals(incident.getYM(), detection.getYM());
            assertEquals(DetectionLocationBasis.OBJECT, detection.getLocationBasis());
            assertEquals(observed, detection.getDetectedAt());
            var payload = detection.getEventPayloadJson();
            assertEquals("AVAILABLE", payload.path("patient_location_status").asText());
            assertEquals(observed.toString(), payload.path("robot_viewpoint").path("captured_at").asText());
            assertEquals(now.toString(), payload.path("patient_location").path("captured_at").asText());
            assertEquals(now.toString(), payload.path("location_refinement").path("robot_viewpoint").path("captured_at").asText());
            assertTrue(f.service.updateLocation(event, sample, f.device).duplicate());
            assertThrows(ConflictException.class, () -> f.service.updateLocation(event, sample(now, "1.6", ".01", 1), f.device));
            verify(f.emergencies, times(1)).createForStaffReview(any());
            verify(f.detections, times(1)).saveAndFlush(any());
        }

        @Test void noWrongDeviceOrTrackCanProvideTheFollowUp() {
            var good = sample(now, "1.59", ".01", 1);
            assertThrows(AccessDeniedException.class, () -> f.service.updateLocation(UUID.randomUUID(), good, f.device));
            for (var input : List.of(
                    new RobotFallEventService.LocationUpdate(monitoring, 9L, tracking, good.patientLocation()),
                    new RobotFallEventService.LocationUpdate(monitoring, 8L, UUID.randomUUID(), good.patientLocation()),
                    new RobotFallEventService.LocationUpdate(UUID.randomUUID(), 8L, tracking, good.patientLocation()))) {
                assertThrows(AccessDeniedException.class, () -> f.service.updateLocation(event, input, f.device));
            }
            assertNull(incident.getXM());
        }

        @Test void rejectsBadDepthMissingPoseChangedNavigationContextAndClosedReviews() {
            for (var input : List.of(sample(now, "1.59", ".01", 41), sample(observed, "1.59", ".01", 1),
                    sample(now, "1.59", ".51", 1), sample(now, "30", ".01", 1),
                    sample(now.plusSeconds(9), "1.59", ".01", 1), sample(now.minusSeconds(1), "1.59", ".01", 1))) {
                assertThrows(BusinessRuleException.class, () -> f.service.updateLocation(event, input, f.device));
            }
            session.setInitializationRevision(2);
            assertThrows(BusinessRuleException.class, () -> f.service.updateLocation(event, sample(now, "1.59", ".01", 1), f.device));
            session.setInitializationRevision(1);
            incident.setStatus(EmergencyIncidentStatus.FALSE_ALARM);
            assertThrows(BusinessRuleException.class, () -> f.service.updateLocation(event, sample(now, "1.59", ".01", 1), f.device));
            assertNull(incident.getXM());
            assertEquals(DetectionLocationBasis.UNKNOWN, incident.getDetectionEvent().getLocationBasis());
        }
    }

    private static class ContinuousFixture {
        final UUID robotId = UUID.randomUUID();
        final FacilityMap map = FacilityMap.builder().mapId(UUID.randomUUID()).status(MapStatus.ACTIVE)
                .assetHash("a".repeat(64)).originXM(java.math.BigDecimal.ZERO).originYM(java.math.BigDecimal.ZERO)
                .originYawRad(java.math.BigDecimal.ZERO).widthM(new java.math.BigDecimal("10"))
                .heightM(new java.math.BigDecimal("10")).build();
        final Robot robot = Robot.builder().robotId(robotId).robotCode("mar-v1").status(RobotStatus.BUSY)
                .deviceSecretHash("hash").deviceTokenVersion(1).currentMap(map).build();
        final com.mediassistrover.backend.security.DevicePrincipal device;
        final com.mediassistrover.backend.validation.DeviceResourceScopePolicy scope = mock(com.mediassistrover.backend.validation.DeviceResourceScopePolicy.class);
        final RobotRepository robots = mock(RobotRepository.class);
        final RobotMqttSessionRepository links = mock(RobotMqttSessionRepository.class);
        final com.mediassistrover.backend.mqtt.MqttSessionRegistry registry = mock(com.mediassistrover.backend.mqtt.MqttSessionRegistry.class);
        final RobotNavigationSessionRepository sessions = mock(RobotNavigationSessionRepository.class);
        final com.mediassistrover.backend.service.NavigationSessionService navigation = mock(com.mediassistrover.backend.service.NavigationSessionService.class);
        final PatrolFallEventService locationEvidence = mock(PatrolFallEventService.class);
        final DetectionEventRepository detections = mock(DetectionEventRepository.class);
        final EmergencyIncidentRepository incidents = mock(EmergencyIncidentRepository.class);
        final MonitoringReceiptService receipts = mock(MonitoringReceiptService.class);
        final EmergencyFlowService emergencies = mock(EmergencyFlowService.class);
        final com.mediassistrover.backend.service.RuntimeSettingService settings = mock(com.mediassistrover.backend.service.RuntimeSettingService.class);
        final RobotFallEventService service;
        final Instant now;
        ContinuousFixture(Instant now) {
            this.now = now;
            device = new com.mediassistrover.backend.security.DevicePrincipal(robotId, "mar-v1", 1, "test", now.plusSeconds(3600));
            when(scope.requireCurrentDevice(device)).thenReturn(robot);
            when(robots.findByIdForUpdate(robotId)).thenReturn(Optional.of(robot));
            var link = new RobotMqttSession();
            link.setHelloJson(new ObjectMapper().createObjectNode().set("capabilities", new ObjectMapper().createArrayNode().add("continuous-fall-v1")));
            when(links.findById(robotId)).thenReturn(Optional.of(link));when(registry.observationFresh(link)).thenReturn(true);
            when(settings.getLong(anyString(), anyLong(), anyLong(), anyLong())).thenReturn(30L);
            when(detections.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
            when(emergencies.createForStaffReview(any())).thenReturn(new EmergencyFlowService.Result(
                    EmergencyIncident.builder().incidentId(UUID.randomUUID()).build(), new ServiceRequest(), new Alert(), null));
            service = new RobotFallEventService(scope, robots, links, registry, sessions, navigation, locationEvidence,
                    detections, incidents, receipts, emergencies, settings, new com.mediassistrover.backend.mqtt.MqttWire(),
                    Clock.fixed(now, ZoneOffset.UTC));
        }
        RobotFallEventService.Request request(PatrolFallEventService.DetectionKind kind, PatrolFallEventService.PatientLocation location) {
            return new RobotFallEventService.Request(UUID.randomUUID(), UUID.randomUUID(), now, new java.math.BigDecimal(".9"),
                    "test-model", kind, location);
        }
    }

    private void assertMapping(String sourceType,DetectionEventType storedType,String incidentType,
                               EmergencyIncidentSeverity severity) {
        clearInvocations(detections,receipts,emergencies);
        ObjectNode payload=payload(sourceType);
        var result=service.ingest(robotId,payload);
        assertFalse(result.duplicate());
        var detectionCaptor=org.mockito.ArgumentCaptor.forClass(DetectionEvent.class);
        verify(detections).saveAndFlush(detectionCaptor.capture());
        assertEquals(storedType,detectionCaptor.getValue().getEventType());
        assertEquals(DetectionLocationBasis.UNKNOWN,detectionCaptor.getValue().getLocationBasis());
        var commandCaptor=org.mockito.ArgumentCaptor.forClass(EmergencyFlowService.Command.class);
        if (storedType == DetectionEventType.SUSPECTED_FALL) {
            verify(emergencies).createForStaffReview(commandCaptor.capture());
            verify(emergencies, never()).create(any());
            assertTrue(commandCaptor.getValue().data().path("staff_review_required").asBoolean());
        } else {
            verify(emergencies).create(commandCaptor.capture());
        }
        assertEquals(incidentType,commandCaptor.getValue().incidentType());
        assertEquals(severity,commandCaptor.getValue().severity());
        assertFalse(commandCaptor.getValue().data().path("simulation").asBoolean());
    }

    private ObjectNode payload(String type) {
        ObjectNode payload=json.createObjectNode();
        payload.put("event_id",UUID.randomUUID().toString());payload.put("robot_id",robotId.toString());
        payload.put("event_type",type);payload.put("source","VISION_AI");payload.put("detected_at",now.toString());
        payload.put("algorithm","test-model");payload.put("confidence",0.91);payload.put("simulation",false);
        return payload;
    }
}
