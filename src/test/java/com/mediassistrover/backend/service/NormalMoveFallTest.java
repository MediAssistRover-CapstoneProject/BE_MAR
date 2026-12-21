package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.ai.FallObservationService;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.mapping.MappingLifecycleService;
import com.mediassistrover.backend.media.MediaSessionRepository;
import com.mediassistrover.backend.mqtt.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.security.DevicePrincipal;
import com.mediassistrover.backend.validation.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NormalMoveFallTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Instant now = Instant.parse("2026-12-22T07:00:00Z");
    private final Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    private final UUID robotId = UUID.randomUUID(), jobId = UUID.randomUUID(), stepId = UUID.randomUUID();
    private final UUID observationId = UUID.randomUUID();
    private final String hash = "a".repeat(64);
    private final FacilityMap map = FacilityMap.builder().mapId(UUID.randomUUID()).assetHash(hash).status(MapStatus.ACTIVE).build();
    private final Robot robot = Robot.builder().robotId(robotId).currentMap(map).mapAssetHash(hash)
            .robotCode("mar").deviceTokenVersion(1).deviceSecretHash("configured").status(RobotStatus.BUSY).build();
    private final DevicePrincipal pi = new DevicePrincipal(robotId, "mar", 1, "device", now.plusSeconds(60));
    private final Job job = Job.builder().jobId(jobId).robot(robot).map(map).beOrchestrated(true).schemaVersion(3)
            .status(JobStatus.RUNNING).startedAt(now.minusSeconds(20)).workflow(Workflow.builder().serviceType("CUSTOM").build()).build();
    private final ObjectNode params = json.createObjectNode().put("mode", "NORMAL").put("map_id", map.getMapId().toString())
            .put("endpoint_id", UUID.randomUUID().toString()).put("max_speed_mps", .35);
    private final Step definition = Step.builder().stepId(UUID.randomUUID()).stepCode("MOVE_1").stepType(StepType.MOVE)
            .paramsJson(params).inputMappingJson(json.createObjectNode()).build();
    private final JobStep move = JobStep.builder().jobStepId(stepId).step(definition).jobTask(JobTask.builder().job(job).build())
            .status(JobStepStatus.PENDING).stepTypeSnapshot("MOVE").stepCodeSnapshot("MOVE_1").operationKey(jobId + ":MOVE_1:1")
            .resolvedInputsJson(params).visitNo(1).timeoutSecSnapshot(120).build();
    private final RobotMqttSession session = new RobotMqttSession();
    private final ObjectNode hello = json.createObjectNode();
    private final RobotRepository robots = mock(RobotRepository.class);
    private final JobRepository jobs = mock(JobRepository.class);
    private final RobotCommandOutboxRepository commands = mock(RobotCommandOutboxRepository.class);
    private final RobotMqttSessionRepository sessions = mock(RobotMqttSessionRepository.class);
    private final MqttSessionRegistry registry = mock(MqttSessionRegistry.class);
    private final NavigationSessionService navigation = mock(NavigationSessionService.class);
    private final NavigationProfileService profiles = mock(NavigationProfileService.class);
    private final EmergencyIncidentRepository incidents = mock(EmergencyIncidentRepository.class);
    private final JobSuspensionHoldRepository holds = mock(JobSuspensionHoldRepository.class);
    private final List<JobSuspensionHold> rows = new ArrayList<>();
    private final FallObservationRepository observations = mock(FallObservationRepository.class);
    private final VoiceInteractionRepository voices = mock(VoiceInteractionRepository.class);
    private final MediaSessionRepository media = mock(MediaSessionRepository.class);
    private final AlertRepository alerts = mock(AlertRepository.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final JobSuspensionService suspension = new JobSuspensionService(jobs, robots, holds, mock(JobEventRepository.class),
            commands, sessions, registry, profiles, navigation, mock(OrchestrationWorkService.class), events,
            json, clock, voices, incidents, media, alerts);
    private final FallObservationService service = new FallObservationService(observations, jobs, robots, commands,
            sessions, incidents, new DeviceResourceScopePolicy(robots, clock), null, suspension,
            mock(PatrolInterruptionEvents.class), registry, null, clock);
    private final FallObservationService.Request input = new FallObservationService.Request(observationId, UUID.randomUUID(),
            UUID.randomUUID(), jobId, stepId, move.getOperationKey(), now, 3, "LOW_HORIZONTAL_POSTURE", .5, "capture");

    NormalMoveFallTest() {
        job.setSelectedJobStep(move);
        session.setRobotId(robotId);
        session.setTransportSessionId(UUID.randomUUID());
        hello.putArray("enabledStepTypes").add("MOVE");
        hello.putArray("capabilities").add("fall-observation-v1").add("normal-fall-observation-v1").add("move-start-commit-v1");
        session.setHelloJson(hello);
        session.setHeartbeatJson(json.createObjectNode().put("status", "IDLE").putNull("activeJobStepId"));
        session.setLastHeartbeatAt(now);
        when(jobs.lockById(jobId)).thenReturn(Optional.of(job));
        when(jobs.findRobotJobIds(eq(robotId), any())).thenReturn(List.of(jobId));
        when(robots.findByIdForUpdate(robotId)).thenReturn(Optional.of(robot));
        when(sessions.lock(robotId)).thenReturn(Optional.of(session));
        when(sessions.findById(robotId)).thenReturn(Optional.of(session));
        when(registry.fresh(session)).thenReturn(true);
        when(registry.observationFresh(session)).thenReturn(true);
        when(profiles.ready(robot, session, params)).thenReturn(hash);
        when(navigation.commandContext(robotId, hash)).thenReturn(json.createObjectNode()
                .put("session_id", UUID.randomUUID().toString()).put("map_id", map.getMapId().toString())
                .put("initialization_revision", 1).put("map_asset_hash", hash).put("profile_hash", hash));
        when(holds.save(any())).thenAnswer(i -> { rows.add(i.getArgument(0)); return i.getArgument(0); });
        when(holds.findByJobJobIdOrderByCreatedAt(jobId)).thenReturn(rows);
        when(holds.existsByJobJobIdAndReleasedAtIsNull(jobId)).thenAnswer(i -> rows.stream().anyMatch(h -> h.getReleasedAt() == null));
        when(holds.findByJobJobIdAndSourceAndSourceId(eq(jobId), any(), any())).thenAnswer(i -> rows.stream()
                .filter(h -> h.getSource().equals(i.getArgument(1)) && h.getSourceId().equals(i.getArgument(2))).findFirst());
        var owner = mock(FallObservationRepository.Owner.class);
        when(owner.getJobId()).thenReturn(jobId);
        when(owner.getRobotId()).thenReturn(robotId);
        when(observations.findOwner(observationId)).thenReturn(Optional.of(owner));
        ReflectionTestUtils.setField(suspension, "fallObservations", observations);
    }

    private RobotCommandOutbox dispatch() {
        var properties = new MqttProperties();
        properties.setRobotIds(Set.of(robotId));
        properties.setEnabledStepTypes(Set.of("MOVE"));
        properties.setEnabled(true);
        properties.setDispatchEnabled(true);
        var rollout = mock(MqttRolloutService.class);
        when(rollout.dispatchAllowed()).thenReturn(true);
        var policy = mock(StepExecutionPolicy.class);
        when(policy.requiresMqtt(definition)).thenReturn(true);
        var dispatch = new MqttStepDispatchService(properties, policy, registry, sessions, commands, null, robots,
                mock(StepInputContractValidator.class), mock(StepInputScopeValidator.class), new MqttContractValidator(),
                new MqttWire(), clock, null, profiles, mock(MappingLifecycleService.class), null, rollout, navigation, events);
        dispatch.dispatch(move);
        var saved = ArgumentCaptor.forClass(RobotCommandOutbox.class);
        verify(commands).save(saved.capture());
        var command = saved.getValue();
        command.setState("STARTED");
        move.setStatus(JobStepStatus.RUNNING);
        when(commands.findByJobStepId(stepId)).thenReturn(Optional.of(command));
        return command;
    }

    private FallObservationService.Request early(String reason,double seconds) {
        return new FallObservationService.Request(observationId,input.monitoringSessionId(),
                input.trackingRevision(),jobId,stepId,move.getOperationKey(),now,3,reason,seconds,"capture");
    }

    @Test void oneStrongMovingFrameCanOnlyRequestSuspension() {
        dispatch();
        var result=service.request(early("KEN_MOVING_LYING_SINGLE",0.),pi);
        assertEquals(FallObservation.State.SUSPENDING, result.state());
        assertNull(result.stopConfirmedAt());
        assertNull(result.incidentId());
    }

    @Test void pairUsesRealCaptureIntervalAndLegacyRulesRemainStrict() {
        dispatch();
        assertThrows(BusinessRuleException.class, () -> service.request(early("LOW_HORIZONTAL_POSTURE",.49),pi));
        assertThrows(BusinessRuleException.class, () -> service.request(early("KEN_MOVING_LYING_SINGLE",.2),pi));
        assertThrows(BusinessRuleException.class, () -> service.request(early("KEN_MOVING_LYING_PAIR",0.),pi));
        assertThrows(BusinessRuleException.class, () -> service.request(early("KEN_MOVING_LYING_PAIR",1.01),pi));
        assertEquals(FallObservation.State.SUSPENDING,service.request(early("KEN_MOVING_LYING_PAIR",.23),pi).state());
    }

    private FallObservation stopAndObserve() {
        var command = dispatch();
        assertTrue(command.getPayloadJson().path("fallObservation").asBoolean());
        assertEquals(params, command.getPayloadJson().at("/step/params"));
        assertEquals(FallObservation.State.SUSPENDING, service.request(input, pi).state());
        assertEquals(JobStatus.SUSPENDING, job.getStatus());
        assertFalse(suspension.isPatrol(job));
        assertThrows(BusinessRuleException.class, () -> suspension.settled(job));
        move.setStatus(JobStepStatus.CANCELLED);
        move.setInterruptionReason("JOB_SUSPEND");
        command.setPhysicalStopConfirmed(true);
        command.setState("COMPLETED");
        suspension.settled(job);
        job.setSuspendedAt(now.minusSeconds(5));
        var saved = ArgumentCaptor.forClass(FallObservation.class);
        verify(observations).saveAndFlush(saved.capture());
        when(observations.lock(observationId)).thenReturn(Optional.of(saved.getValue()));
        assertEquals(FallObservation.State.OBSERVING, service.get(observationId, pi).state());
        return saved.getValue();
    }

    @Test void clearWaitsForFreshHeartbeatAndLocalizationThenResumes() {
        stopAndObserve();
        service.complete(observationId, new FallObservationService.Complete(FallObservationService.Outcome.CLEAR, null), pi);
        assertEquals("WAIT_POST_OBSERVATION_HEARTBEAT", suspension.resumeBlockReason(job));
        session.setLastHeartbeatAt(now.plusSeconds(1));
        assertEquals("LOCALIZATION_NOT_READY", suspension.resumeBlockReason(job));
        when(navigation.localized(robotId, session)).thenReturn(true);
        reconcile();
        assertEquals(JobStatus.RUNNING, job.getStatus());
        assertEquals(RobotStatus.BUSY, robot.getStatus());
        assertTrue(JobSuspensionService.suspendedExecution(move));
    }

    private void reconcile() {
        var tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var reconciler = new PatrolInterruptionReconciler(jobs, holds, voices, media, incidents, alerts, suspension, tx);
        ReflectionTestUtils.setField(reconciler, "fallObservations", observations);
        reconciler.reconcileOne(jobId);
    }

    @Test void expiryCannotActAsClearEvenIfReconcilerRunsFirst() {
        var observation = stopAndObserve();
        observation.setExpiresAt(now.minusMillis(1));
        when(observations.findByJobIdAndStateIn(jobId, FallObservation.ACTIVE)).thenReturn(List.of(observation));
        reconcile();
        assertTrue(suspension.hasHolds(job));
        assertEquals(FallObservation.State.EXPIRED, service.get(observationId, pi).state());
        assertTrue(suspension.pendingFallReview(job));
        assertFalse(suspension.tryResume(job));
    }

    @Test void inconclusiveRequiresAuthorizedManualRelease() {
        stopAndObserve();
        service.complete(observationId, new FallObservationService.Complete(FallObservationService.Outcome.INCONCLUSIVE, null), pi);
        assertTrue(suspension.pendingFallReview(job));
        var accounts = mock(AccountRepository.class);
        var actor = mock(AccountPrincipal.class);
        when(actor.accountId()).thenReturn(UUID.randomUUID());
        when(accounts.findById(actor.accountId())).thenReturn(Optional.of(new Account()));
        var scope = mock(StaffOperationalScopePolicy.class);
        var control = new PatrolJobControlService(jobs, mock(JobService.class), suspension, scope, accounts, mock(AuditService.class));
        control.resume(jobId, "Staff reviewed camera", actor, null);
        verify(scope).requireJobAccess(job, actor);
        assertFalse(suspension.hasHolds(job));
        assertThrows(BusinessRuleException.class, () -> control.resume(jobId, "Again", actor, null));
    }

    @Test void fallWithoutObservationIdHoldsOnlyThisRobotAndMapUntilStaffResolve() {
        dispatch();
        var id = UUID.randomUUID();
        var incident = EmergencyIncident.builder().incidentId(id).robot(robot).incidentType(EmergencyIncident.SUSPECTED_FALL_TYPE)
                .map(FacilityMap.builder().mapId(UUID.randomUUID()).build()).status(EmergencyIncidentStatus.OPEN).build();
        when(incidents.findById(id)).thenReturn(Optional.of(incident));
        suspension.holdRobot(robotId, "INCIDENT", id);
        suspension.holdRobot(robotId, "VOICE", id);
        assertEquals(JobStatus.RUNNING, job.getStatus());
        incident.setMap(map);
        suspension.holdRobot(robotId, "INCIDENT", id);
        assertEquals(JobStatus.SUSPENDING, job.getStatus());
        assertTrue(suspension.hasHolds(job));
        when(incidents.findByRobotRobotIdAndStatusInAndArchivedAtIsNull(eq(robotId), any())).thenReturn(List.of(incident));
        reconcile();
        assertTrue(suspension.hasHolds(job));
        when(incidents.findByRobotRobotIdAndStatusInAndArchivedAtIsNull(eq(robotId), any())).thenReturn(List.of());
        reconcile();
        assertFalse(suspension.hasHolds(job));
    }

    @Test void oldFirmwareCannotEnableObservationsOnAnAlreadyPublishedCommand() {
        hello.putArray("capabilities").add("fall-observation-v1");
        assertFalse(dispatch().getPayloadJson().has("fallObservation"));
        hello.withArray("capabilities").add("normal-fall-observation-v1");
        assertThrows(BusinessRuleException.class, () -> service.request(input, pi));
        assertFalse(suspension.hasHolds(job));
    }

    @Test void incidentDuringObservationBlocksResumeAcrossMissedCallbacks() {
        stopAndObserve();
        var id = UUID.randomUUID();
        var incident = EmergencyIncident.builder().incidentId(id).robot(robot).map(map)
                .incidentType(EmergencyIncident.SUSPECTED_FALL_TYPE).status(EmergencyIncidentStatus.OPEN).build();
        when(incidents.findById(id)).thenReturn(Optional.of(incident));
        when(incidents.findByRobotRobotIdAndStatusInAndArchivedAtIsNull(eq(robotId), any())).thenReturn(List.of(incident));
        service.complete(observationId, new FallObservationService.Complete(FallObservationService.Outcome.INCIDENT, id), pi);
        assertEquals("INCIDENT_ACTIVE", suspension.resumeBlockReason(job));
        reconcile();
        assertTrue(suspension.hasHolds(job));
        assertFalse(suspension.pendingFallReview(job));
        when(incidents.findByRobotRobotIdAndStatusInAndArchivedAtIsNull(eq(robotId), any())).thenReturn(List.of());
        reconcile();
        assertEquals("WAIT_POST_OBSERVATION_HEARTBEAT", suspension.resumeBlockReason(job));
        session.setLastHeartbeatAt(now.plusSeconds(1));
        when(navigation.localized(robotId, session)).thenReturn(true);
        reconcile();
        assertEquals(JobStatus.RUNNING, job.getStatus());
    }

    @Test void markerNeedsNavigationContextAndNeverAppliesToPatrolOrSimulation() {
        var command = (ObjectNode) dispatch().getPayloadJson();
        var validator = new MqttContractValidator();
        ((ObjectNode) command.at("/step/params")).put("mode", "PATROL");
        assertThrows(BusinessRuleException.class, () -> validator.command(command));
        ((ObjectNode) command.at("/step/params")).put("mode", "NORMAL");
        command.remove(List.of("navigationContext", "startMode"));
        assertThrows(BusinessRuleException.class, () -> validator.command(command));
        hello.put("simulation", true);
        assertFalse(NormalMoveFallPolicy.capable(hello));
    }

    @Test void neverOptInDeliveryEscortChargeOrRecovery() {
        for (var type : List.of("DELIVERY", "AUTO_CHARGING", "ROBOT_TEST", "PATROL")) {
            job.getWorkflow().setServiceType(type);
            assertFalse(NormalMoveFallPolicy.eligible(job, move));
        }
        job.getWorkflow().setServiceType("NAVIGATION");
        assertTrue(NormalMoveFallPolicy.eligible(job, move));
        job.setRecoveryOfJob(new Job());
        assertFalse(NormalMoveFallPolicy.eligible(job, move));
        job.setRecoveryOfJob(null);
        params.put("mode", "ESCORT");
        assertFalse(NormalMoveFallPolicy.eligible(job, move));
        params.put("mode", "NORMAL");
        job.setServiceRequest(new ServiceRequest());
        assertFalse(dispatch().getPayloadJson().has("fallObservation"));
    }
}
