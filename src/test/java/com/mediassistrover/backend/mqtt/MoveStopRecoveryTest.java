package com.mediassistrover.backend.mqtt;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.ai.AiSensingService;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.mapping.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.service.*;
import com.mediassistrover.backend.validation.*;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MoveStopRecoveryTest {
    private final Instant now=Instant.parse("2026-12-17T04:00:00Z");
    private final Clock clock=Clock.fixed(now,ZoneOffset.UTC);
    private final MqttWire wire=new MqttWire();
    private final MqttContractValidator contracts=new MqttContractValidator();
    private final UUID robotId=UUID.randomUUID(), jobId=UUID.randomUUID(), stepId=UUID.randomUUID();
    private final UUID producer=UUID.randomUUID(), transport=UUID.randomUUID();
    private final Account admin=Account.builder().accountId(UUID.randomUUID()).role(Role.ADMIN).build();
    private final RequestMetadata metadata=new RequestMetadata("127.0.0.1","test","stop-move");
    private final Robot robot=Robot.builder().robotId(robotId).status(RobotStatus.BUSY).build();
    private final JobTask task=JobTask.builder().status(JobTaskStatus.RUNNING).build();
    private final JobStep step=JobStep.builder().jobStepId(stepId).jobTask(task).status(JobStepStatus.RUNNING)
            .stepTypeSnapshot("MOVE").operationKey("move:1").resolvedInputsJson(wire.object()).build();
    private final Job job=Job.builder().jobId(jobId).robot(robot).selectedJobStep(step).status(JobStatus.RUNNING)
            .serviceRequest(ServiceRequest.builder().build()).schemaVersion(3).beOrchestrated(true).build();
    private final RobotMqttSession link=new RobotMqttSession();
    private final RobotCommandOutbox execute=command("EXECUTE_STEP","STARTED");
    private final RobotCommandOutbox cancel=command("CANCEL_STEP","PUBLISHED");
    private final JobRepository jobs=mock(JobRepository.class);
    private final RobotCommandOutboxRepository commands=mock(RobotCommandOutboxRepository.class);
    private final MappingLifecycleService mapping=mock(MappingLifecycleService.class);
    private final MappingSessionRepository mappingSessions=mock(MappingSessionRepository.class);
    private final DeliveryReleasePolicy delivery=mock(DeliveryReleasePolicy.class);
    private final JobEventRepository events=mock(JobEventRepository.class);
    private final MqttRuntimeEvents runtime;
    private final MqttSessionRegistry registry;
    private final JobCancellationService cancellation;
    private int sequence;

    MoveStopRecoveryTest() {
        var sessions=mock(RobotMqttSessionRepository.class);
        var robots=mock(RobotRepository.class);
        var steps=mock(JobStepRepository.class);
        var tasks=mock(JobTaskRepository.class);
        var policy=mock(StepExecutionPolicy.class);
        var work=mock(OrchestrationWorkService.class);
        var updates=mock(ApplicationEventPublisher.class);
        var connection=new MqttConnectionState();
        connection.connectedNow();
        link.setConnectionId(connection.connectionId());link.setOwnerInstanceId(connection.instanceId());
        link.setProducerSessionId(producer);link.setTransportSessionId(transport);link.setRobotId(robotId);
        link.setHelloJson(wire.object());link.setHandshakeAccepted(true);link.setHandshakeAcked(true);
        link.setDispatchReady(true);link.setLastHeartbeatAt(now.minusSeconds(1));
        var safety=new MqttJobSafety(events,tasks,commands,work,wire,clock,updates,delivery,jobs,mappingSessions);
        registry=new MqttSessionRegistry(sessions,robots,jobs,steps,commands,mock(FacilityMapRepository.class),
                mock(RobotLocationHistoryRepository.class),mock(RobotStatusHistoryRepository.class),work,safety,
                connection,new MqttProperties(),clock,mock(RobotNavigationProfileRepository.class),mapping,
                mock(MappingPreviewService.class),updates,mock(NavigationSessionService.class),mock(MappingCompletionService.class));
        var control=new MqttOperationControlService(commands,sessions,robots,steps,tasks,events,registry,new MqttProperties(),
                safety,contracts,wire,work,updates,clock,mapping,policy,mock(JobSuspensionService.class),jobs,delivery);
        runtime=new MqttRuntimeEvents(steps,commands,events,tasks,mock(StepResultContractValidator.class),work,
                safety,clock,updates,control,wire,mock(EntityManager.class),mock(NavigationTargetService.class),mapping,
                mock(AiSensingService.class),policy,mock(OperationAuthorizationService.class),delivery,mock(DeliveryNoticeService.class));
        cancellation=new JobCancellationService(jobs,steps,tasks,robots,commands,mock(RobotOperationAuthorizationRepository.class),
                control,mapping,mock(AuditService.class),updates,clock,delivery);
        when(robots.findByIdForUpdate(robotId)).thenReturn(Optional.of(robot));
        when(jobs.lockById(jobId)).thenReturn(Optional.of(job));
        when(tasks.findByJobJobIdOrderBySequenceNoAsc(jobId)).thenReturn(List.of(task));
        when(steps.lockById(stepId)).thenReturn(Optional.of(step));
        when(steps.findByJobId(jobId)).thenReturn(List.of(step));
        when(steps.findById(stepId)).thenReturn(Optional.of(step));
        when(policy.executor(3,StepType.MOVE,step.getResolvedInputsJson())).thenReturn(StepExecutorKind.PI);
        when(sessions.lock(robotId)).thenReturn(Optional.of(link));
        when(mapping.telemetryMatches(eq(robotId),any())).thenReturn(true);
        when(commands.lock(execute.getCommandId())).thenReturn(Optional.of(execute));
        when(commands.lock(cancel.getCommandId())).thenReturn(Optional.of(cancel));
        when(commands.findByJobStepId(stepId)).thenReturn(Optional.of(execute));
        when(commands.findByJobStepIdAndCommandType(stepId,"CANCEL_STEP")).thenReturn(Optional.of(cancel));
        when(commands.findByJobIdOrderByCreatedAt(jobId)).thenReturn(List.of(execute,cancel));
    }

    private RobotCommandOutbox command(String type,String state) {
        var payload=wire.object();
        if("EXECUTE_STEP".equals(type))payload.putObject("step").put("stepType","MOVE");
        return RobotCommandOutbox.builder().commandType(type).commandId(UUID.randomUUID()).jobId(jobId).robotId(robotId)
                .jobStepId(stepId).operationKey(step.getOperationKey()).sendAttempts(1).expiresAt(now.plusSeconds(10))
                .state(state).payloadJson(payload).build();
    }

    private MqttWire.Envelope event(String type,RobotCommandOutbox row,ObjectNode payload) {
        var e=new MqttWire.Envelope("1.0",UUID.randomUUID(),step.getOperationKey(),row.getCommandId(),robotId,
                jobId,stepId,type,now.toString(),producer,++sequence,transport,payload);
        contracts.inbound(wire.tree(e));
        return e;
    }

    private MqttWire.Envelope error(UUID earlier) {
        var p=wire.object().put("stepType","MOVE").put("retryable",false).put("physicalStopConfirmed",earlier!=null)
                .put("status",earlier==null?"RECOVERY_REQUIRED":"FAILED")
                .put("errorCode",earlier==null?"PHYSICAL_STOP_UNCONFIRMED":"PATH_UNAVAILABLE");
        var details=p.putObject("details");
        if(earlier!=null)details.put("stopRecheckOf",earlier.toString());
        return event("STEP_ERROR",execute,p);
    }

    private MqttWire.Envelope ack(boolean accepted) {
        return event("COMMAND_ACK",cancel,wire.object().put("commandId",cancel.getCommandId().toString())
                .put("commandType","CANCEL_STEP").put("accepted",accepted).put("physicalStopConfirmed",accepted)
                .put("status",accepted?"FAILED":"RECOVERY_REQUIRED"));
    }

    private void heartbeat(String status,Instant at) {
        var p=wire.object().put("status",status).putNull("currentMapId").putNull("mapAssetHash").putNull("activeJobStepId");
        p.putArray("capabilities");
        registry.heartbeat(new MqttWire.Envelope("1.0",UUID.randomUUID(),null,null,robotId,null,null,
                "HEARTBEAT",at.toString(),producer,++sequence,transport,p));
    }

    private UUID uncertain() {
        var first=error(null);
        runtime.apply(job,first);
        assertEquals(wire.tree(first),execute.getResultEnvelopeJson());
        when(jobs.lockRobotJobs(eq(robotId),any())).thenReturn(List.of(job));
        heartbeat("ERROR",now.minusMillis(100));
        assertFalse(link.isDispatchReady());
        assertTrue(MqttSessionRegistry.heldForRecovery(link,job));
        return first.messageId();
    }

    private ObjectNode recoveringMoveWithoutCancel() {
        when(commands.findByJobStepIdAndCommandType(stepId,"CANCEL_STEP")).thenReturn(Optional.empty());
        when(commands.findByJobIdOrderByCreatedAt(jobId)).thenReturn(List.of(execute));
        when(commands.save(any(RobotCommandOutbox.class))).thenAnswer(call->call.getArgument(0));
        var hello=wire.object();
        hello.putArray("capabilities").add("cancel-stop-recheck-v1").add("remote-move-stop-v1");
        hello.putArray("enabledStepTypes").add("MOVE");
        hello.putArray("states").addObject().put("jobId",jobId.toString()).put("jobStepId",stepId.toString())
                .put("operationKey",step.getOperationKey()).put("status","RECOVERY_REQUIRED");
        link.setHelloJson(hello);
        link.setHelloReceivedAt(now.minusSeconds(1));
        uncertain();
        assertTrue(registry.observationFresh(link));
        return hello;
    }

    private RobotCommandOutbox queuedCancel() {
        var saved=ArgumentCaptor.forClass(RobotCommandOutbox.class);
        verify(commands).save(saved.capture());
        var row=saved.getValue();
        assertEquals("CANCEL_STEP",row.getCommandType());
        assertEquals("PENDING",row.getState());
        contracts.command(row.getPayloadJson());
        when(commands.lock(row.getCommandId())).thenReturn(Optional.of(row));
        when(commands.findByJobStepIdAndCommandType(stepId,"CANCEL_STEP")).thenReturn(Optional.of(row));
        when(commands.findByJobIdOrderByCreatedAt(jobId)).thenReturn(List.of(execute,row));
        return row;
    }

    private void assertRemoteMoveStop(RobotCommandOutbox row) {
        contracts.command(row.getPayloadJson());
        assertEquals(transport.toString(),row.getPayloadJson().path("transportSessionId").asText());
        assertEquals(wire.object().put("executeCommandId",execute.getCommandId().toString())
                        .put("operationKey",step.getOperationKey()).put("producerSessionId",producer.toString()),
                row.getPayloadJson().path("remoteMoveStop"));
        assertTrue(job.stopOutstanding());
        assertFalse(execute.getPhysicalStopConfirmed());
        assertFalse(link.isDispatchReady());
    }

    private ObjectNode publishedCancelAck(RobotCommandOutbox row) {
        row.setSendAttempts(row.getSendAttempts()+1);
        row.setState("PUBLISHED");
        row.setLastPublishAt(now);
        return wire.object().put("commandId",row.getCommandId().toString()).put("commandType","CANCEL_STEP")
                .put("accepted",true).put("status","CANCELLED").put("physicalStopConfirmed",true);
    }

    private void requiresNewIdle() {
        assertFalse(link.isDispatchReady());
        assertFalse(link.isClosed());
        when(jobs.lockRobotJobs(eq(robotId),any())).thenReturn(List.of());
        registry.hello(new MqttWire.Envelope("1.0",UUID.randomUUID(),null,null,robotId,null,null,"HELLO",
                now.toString(),producer,++sequence,transport,wire.object()),List.of());
        assertFalse(link.isDispatchReady());
        heartbeat("IDLE",now);
        assertFalse(link.isDispatchReady());
        assertEquals(RobotStatus.STARTING,robot.getStatus());
        heartbeat("BUSY",now.plusMillis(1));
        assertFalse(link.isDispatchReady());
        heartbeat("IDLE",now.plusMillis(2));
        assertTrue(registry.fresh(link));
        assertEquals(RobotStatus.IDLE,robot.getStatus());
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void firstValidReceiptClosesFailedAndCannotBeOverwritten(boolean ackFirst) {
        var earlier=uncertain();
        runtime.apply(job,ack(false));
        assertEquals(JobStatus.RECOVERY_REQUIRED,job.getStatus());
        var proof=error(earlier);
        var stopped=ack(true);
        runtime.apply(job,ackFirst?stopped:proof);
        assertEquals(JobStatus.FAILED,job.getStatus());
        assertEquals(JobStepStatus.FAILED,step.getStatus());
        assertEquals(JobTaskStatus.FAILED,task.getStatus());
        assertEquals(ServiceRequestStatus.FAILED,job.getServiceRequest().getStatus());
        assertEquals(now,job.getEndedAt());
        runtime.apply(job,ackFirst?proof:stopped);
        runtime.apply(job,ack(false));
        assertEquals("COMPLETED",execute.getState());
        assertTrue(execute.getPhysicalStopConfirmed());
        assertEquals(ackFirst?"STOP_CONFIRMED":"ABANDONED",cancel.getState());
        assertEquals(wire.tree(ackFirst?stopped:proof), (ackFirst?cancel:execute).getResultEnvelopeJson());
        verify(events,times(1)).save(argThat(e->"MQTT_RECOVERY_AUTO_FAILED".equals(e.getEventType())));
        requiresNewIdle();
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void userCancellationWaitsForEitherProofAndNeverBecomesFailed(boolean ackFirst) {
        cancellation.cancel(job,null,"stop",null);
        var earlier=uncertain();
        assertEquals(JobStopStatus.RECOVERY_REQUIRED,job.getStopStatus());
        runtime.apply(job,ackFirst?ack(true):error(earlier));
        cancellation.advance(jobId);
        runtime.apply(job,ackFirst?error(earlier):ack(true));
        assertEquals(JobStatus.CANCELLED,job.getStatus());
        assertEquals(JobStopStatus.CONFIRMED,job.getStopStatus());
        assertEquals(JobStepStatus.CANCELLED,step.getStatus());
        assertEquals(ServiceRequestStatus.CANCELLED,job.getServiceRequest().getStatus());
        requiresNewIdle();
    }

    @Test void delayedProofNeedsNoCancelCommand() {
        when(commands.findByJobStepIdAndCommandType(stepId,"CANCEL_STEP")).thenReturn(Optional.empty());
        when(commands.findByJobIdOrderByCreatedAt(jobId)).thenReturn(List.of(execute));
        var earlier=uncertain();
        runtime.apply(job,error(earlier));
        assertEquals(JobStatus.FAILED,job.getStatus());
        assertEquals("PATH_UNAVAILABLE",job.getErrorCode());
        verify(commands,never()).save(any());
        requiresNewIdle();
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void adminStopTargetsOriginalMoveAndRequiresConfirmedAck(boolean previouslyRejected) {
        recoveringMoveWithoutCancel();
        cancellation.cancel(job,admin,"stop",metadata,!previouslyRejected);
        var row=queuedCancel();
        if(previouslyRejected) {
            assertFalse(row.getPayloadJson().has("remoteMoveStop"));
            var priorExpiry=row.getExpiresAt();
            var rejected=publishedCancelAck(row).put("accepted",false).put("status","RECOVERY_REQUIRED")
                    .put("physicalStopConfirmed",false);
            runtime.apply(job,event("COMMAND_ACK",row,rejected));
            cancellation.advance(jobId);
            assertEquals("REJECTED",row.getState());
            assertEquals(JobStopStatus.RECOVERY_REQUIRED,job.getStopStatus());
            assertFalse(row.getPayloadJson().has("remoteMoveStop"));
            cancellation.cancel(job,admin,"retry stop",metadata,true);
            verify(commands,times(1)).save(any(RobotCommandOutbox.class));
            assertEquals("PENDING",row.getState());
            assertTrue(row.getExpiresAt().isAfter(priorExpiry));
            assertNull(row.getAcknowledgedAt());
            assertNull(row.getLastPublishAt());
        }
        assertRemoteMoveStop(row);
        var stopped=event("COMMAND_ACK",row,publishedCancelAck(row));
        runtime.apply(job,stopped);
        cancellation.advance(jobId);
        assertEquals(wire.tree(stopped),row.getResultEnvelopeJson());
        assertEquals("STOP_CONFIRMED",row.getState());
        assertTrue(row.getPhysicalStopConfirmed());
        assertEquals("COMPLETED",execute.getState());
        assertTrue(execute.getPhysicalStopConfirmed());
        assertEquals(JobStatus.CANCELLED,job.getStatus());
        assertEquals(JobStepStatus.CANCELLED,step.getStatus());
        assertEquals(JobStopStatus.CONFIRMED,job.getStopStatus());
        assertEquals(now,job.getStopConfirmedAt());
        requiresNewIdle();
    }

    @ParameterizedTest @ValueSource(strings={"rejected","unconfirmed","contradictory","nonterminal"})
    void remoteCancelAckWithoutConsistentStopEvidenceKeepsRobotHeld(String evidence) {
        recoveringMoveWithoutCancel();
        cancellation.cancel(job,admin,"stop",metadata,true);
        var row=queuedCancel();
        assertRemoteMoveStop(row);
        var payload=publishedCancelAck(row);
        switch(evidence) {
            case "rejected" -> payload.put("accepted",false);
            case "unconfirmed" -> payload.put("physicalStopConfirmed",false);
            case "contradictory" -> payload.putObject("result").put("physicalStopConfirmed",false);
            case "nonterminal" -> payload.put("status","RECOVERY_REQUIRED");
        }
        runtime.apply(job,event("COMMAND_ACK",row,payload));
        cancellation.advance(jobId);
        assertEquals("rejected".equals(evidence)?"REJECTED":"RECOVERY_REQUIRED",row.getState());
        assertEquals(JobStatus.CANCELLED,job.getStatus());
        assertEquals(JobStopStatus.RECOVERY_REQUIRED,job.getStopStatus());
        assertNull(job.getStopConfirmedAt());
        assertFalse(execute.getPhysicalStopConfirmed());
        assertEquals(RobotStatus.ERROR,robot.getStatus());
        assertFalse(link.isDispatchReady());
    }

    @ParameterizedTest @ValueSource(strings={"scheduler","legacy","stale","wrongOperation","running"})
    void ordinaryCancelOmitsRemoteStopWithoutExplicitRecheckOrMatchingRecovery(String scenario) {
        var hello=recoveringMoveWithoutCancel();
        switch(scenario) {
            case "legacy" -> hello.putArray("capabilities").add("cancel-stop-recheck-v1");
            case "stale" -> link.setLastHeartbeatAt(now.minusSeconds(30));
            case "wrongOperation" -> ((ObjectNode)hello.at("/states/0")).put("operationKey","move:2");
            case "running" -> ((ObjectNode)hello.at("/states/0")).put("status","RUNNING");
        }
        if("scheduler".equals(scenario)) {
            job.setStatus(JobStatus.CANCELLED);
            job.setStopStatus(JobStopStatus.RECOVERY_REQUIRED);
            job.setCancelRequestedAt(now);
            cancellation.advance(jobId);
        } else cancellation.cancel(job,admin,"stop",metadata,true);
        assertFalse(queuedCancel().getPayloadJson().has("remoteMoveStop"));
        assertTrue(job.stopOutstanding());
        assertFalse(execute.getPhysicalStopConfirmed());
    }

    @Test void schedulerDoesNotCarryRemoteStopAcrossTransports() {
        recoveringMoveWithoutCancel();
        cancellation.cancel(job,admin,"stop",metadata,true);
        var row=queuedCancel();
        assertRemoteMoveStop(row);
        link.setTransportSessionId(UUID.randomUUID());
        cancellation.advance(jobId);
        contracts.command(row.getPayloadJson());
        assertEquals(link.getTransportSessionId().toString(),row.getPayloadJson().path("transportSessionId").asText());
        assertFalse(row.getPayloadJson().has("remoteMoveStop"));
        assertTrue(job.stopOutstanding());
        assertFalse(execute.getPhysicalStopConfirmed());
    }

    @ParameterizedTest @ValueSource(strings={"mapping","robotMapping","cargo","anotherJob","unsettled","manual"})
    void otherRecoveryObligationsRemainHeld(String blocker) {
        var earlier=uncertain();
        switch(blocker) {
            case "mapping" -> when(mapping.open(jobId)).thenReturn(true);
            case "robotMapping" -> when(mappingSessions.findByRobotIdAndPotentiallyOpenTrue(robotId)).thenReturn(List.of(new MappingSession()));
            case "cargo" -> when(delivery.requiresReconciliation(job)).thenReturn(true);
            case "anotherJob" -> when(jobs.findByRobotRobotIdAndStatusIn(eq(robotId),any()))
                    .thenReturn(List.of(Job.builder().jobId(UUID.randomUUID()).status(JobStatus.RUNNING).build()));
            case "unsettled" -> when(commands.findByJobIdOrderByCreatedAt(jobId)).thenReturn(List.of(execute,cancel,command("EXECUTE_STEP","STARTED")));
            case "manual" -> {
                job.setErrorCode("MANUAL_RECOVERY");
                runtime.apply(job,ack(false));
                assertEquals("MANUAL_RECOVERY",job.getErrorCode());
            }
        }
        runtime.apply(job,error(earlier));
        assertEquals(JobStatus.RECOVERY_REQUIRED,job.getStatus());
        assertNull(job.getEndedAt());
        assertFalse(link.isDispatchReady());
        assertEquals(RobotStatus.ERROR,robot.getStatus());
        if("cargo".equals(blocker))verify(delivery).retain(job);
    }

    @Test void mismatchedOrContradictoryCancelIsNotProof() {
        uncertain();
        var invalid=ack(true);
        ((ObjectNode)invalid.payload()).putObject("result").put("physicalStopConfirmed",false);
        runtime.apply(job,invalid);
        cancel.setOperationKey("wrong:visit");
        assertThrows(BusinessRuleException.class,()->runtime.apply(job,ack(true)));
        assertEquals(JobStatus.RECOVERY_REQUIRED,job.getStatus());
        assertFalse(execute.getPhysicalStopConfirmed());
        assertFalse(link.isDispatchReady());
    }

    @Test void wrongRecheckIdCannotReplaceTheUnconfirmedError() {
        var earlier=uncertain();
        assertThrows(BusinessRuleException.class,()->runtime.apply(job,error(UUID.randomUUID())));
        assertEquals(earlier.toString(),execute.getResultEnvelopeJson().path("messageId").asText());
        assertEquals(JobStatus.RECOVERY_REQUIRED,job.getStatus());
        assertFalse(link.isDispatchReady());
    }

    @Test void cancellationRequestedAfterUncertainErrorStillTakesPrecedence() {
        var earlier=uncertain();
        cancellation.cancel(job,null,"stop",null);
        assertTrue(job.stopOutstanding());
        runtime.apply(job,error(earlier));
        cancellation.advance(jobId);
        assertEquals(JobStatus.CANCELLED,job.getStatus());
        assertEquals(JobStopStatus.CONFIRMED,job.getStopStatus());
        requiresNewIdle();
    }

    @Test void operatorReviewSurvivesLaterStopAck() {
        uncertain();
        runtime.apply(job,event("OPERATOR_RECONCILED",execute,wire.object().put("status","CANCELLED").put("reason","inspection")));
        runtime.apply(job,ack(true));
        assertEquals(JobStatus.RECOVERY_REQUIRED,job.getStatus());
        assertFalse(link.isDispatchReady());
    }

    @Test void pendingUserCancelRequestClosesAsCancelledInsteadOfFailed() {
        var earlier=uncertain();
        job.setCancelRequestedAt(now);
        runtime.apply(job,error(earlier));
        assertEquals(JobStatus.CANCELLED,job.getStatus());
        assertEquals(JobStopStatus.CONFIRMED,job.getStopStatus());
        assertEquals(JobStepStatus.CANCELLED,step.getStatus());
        assertEquals(JobTaskStatus.CANCELLED,task.getStatus());
        assertEquals(ServiceRequestStatus.CANCELLED,job.getServiceRequest().getStatus());
        requiresNewIdle();
    }
}
