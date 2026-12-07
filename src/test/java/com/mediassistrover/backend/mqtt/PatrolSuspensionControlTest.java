package com.mediassistrover.backend.mqtt;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.mapping.MappingLifecycleService;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.service.*;
import com.mediassistrover.backend.validation.StepExecutionPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PatrolSuspensionControlTest {
    final Instant now=Instant.parse("2026-11-16T03:00:00Z");
    final RobotCommandOutboxRepository commands=mock(RobotCommandOutboxRepository.class);
    final RobotRepository robots=mock(RobotRepository.class);
    final RobotMqttSessionRepository sessions=mock(RobotMqttSessionRepository.class);
    final JobRepository jobs=mock(JobRepository.class);
    final JobStepRepository steps=mock(JobStepRepository.class);
    final JobTaskRepository tasks=mock(JobTaskRepository.class);
    final JobSuspensionService suspension=mock(JobSuspensionService.class);
    final MqttOperationControlService control=mock(MqttOperationControlService.class,CALLS_REAL_METHODS);
    final Robot robot=Robot.builder().robotId(UUID.randomUUID()).status(RobotStatus.BUSY).build();
    final Job job=Job.builder().jobId(UUID.randomUUID()).robot(robot).status(JobStatus.SUSPENDING).resumeRequested(true).build();
    final JobStep step=JobStep.builder().jobStepId(UUID.randomUUID()).jobTask(JobTask.builder().job(job).build()).status(JobStepStatus.CANCELLED)
        .interruptionReason("JOB_SUSPEND").stepTypeSnapshot("MOVE").resolvedInputsJson(new ObjectMapper().createObjectNode()).build();
    final RobotCommandOutbox execute=RobotCommandOutbox.builder().commandId(UUID.randomUUID()).sendAttempts(1).physicalStopConfirmed(true).state("COMPLETED").build();

    PatrolSuspensionControlTest(){
        job.setSelectedJobStep(step);var wire=mock(MqttWire.class);when(wire.object()).thenAnswer(i->new ObjectMapper().createObjectNode());
        Map.ofEntries(Map.entry("commands",commands),Map.entry("robots",robots),Map.entry("sessions",sessions),Map.entry("jobs",jobs),
            Map.entry("steps",steps),Map.entry("tasks",tasks),Map.entry("suspension",suspension),Map.entry("executionPolicy",mock(StepExecutionPolicy.class)),
            Map.entry("wire",wire),Map.entry("events",mock(JobEventRepository.class)),Map.entry("updates",mock(ApplicationEventPublisher.class)),
            Map.entry("wakeups",mock(OrchestrationWorkService.class)),Map.entry("mapping",mock(MappingLifecycleService.class)),
            Map.entry("deliveryRelease",mock(DeliveryReleasePolicy.class)),
            Map.entry("clock",Clock.fixed(now,ZoneOffset.UTC))).forEach((key,value)->ReflectionTestUtils.setField(control,key,value));
        when(robots.findByIdForUpdate(robot.getRobotId())).thenReturn(Optional.of(robot));
        when(commands.findByJobStepId(step.getJobStepId())).thenReturn(Optional.of(execute));
        when(suspension.deadline(job)).thenReturn(now.plusSeconds(60));
    }

    @Test void resumedJobPassesSettledSuspendOperationToContinuationInsteadOfLivelock(){
        job.setStatus(JobStatus.RUNNING);
        assertFalse(control.handle(job,step));verify(suspension,never()).settled(any());
        assertEquals(JobStatus.RUNNING,job.getStatus());
    }
    @Test void successfulStepRacingWithStopAlsoPassesToNormalGraphSuccessorAfterResume(){
        job.setStatus(JobStatus.RUNNING);step.setStatus(JobStepStatus.SUCCEEDED);
        assertFalse(control.handle(job,step));assertEquals(JobStepStatus.SUCCEEDED,step.getStatus());
    }
    @Test void confirmedStopSettlesBusinessJobWithoutCancellingIt(){
        control.completeStopped(job,step,execute,"JOB_SUSPEND");
        verify(suspension).settled(job);assertEquals(JobStatus.SUSPENDING,job.getStatus(),"Suspension service owns the transition");
        assertNull(job.getEndedAt());assertTrue(job.isResumeRequested());
    }
    @Test void oldStopReceiptCannotSuspendNewSelectedOperation(){
        job.setStatus(JobStatus.RUNNING);job.setSelectedJobStep(JobStep.builder().jobStepId(UUID.randomUUID()).build());
        control.completeStopped(job,step,execute,"JOB_SUSPEND");verify(suspension,never()).settled(any());
        assertEquals(JobStatus.RUNNING,job.getStatus());
    }
    @Test void permanentCancellationWinsWhileSuspendingAndDoesNotReleaseAnotherOwner(){
        job.setCancelRequestedAt(now);
        when(jobs.findByRobotRobotIdAndStatusIn(eq(robot.getRobotId()),any())).thenReturn(List.of(Job.builder().jobId(UUID.randomUUID()).status(JobStatus.RUNNING).build()));
        control.completeStopped(job,step,execute,"JOB_SUSPEND");
        assertEquals(JobStatus.CANCELLED,job.getStatus());assertFalse(job.isResumeRequested());
        assertEquals(RobotStatus.BUSY,robot.getStatus());verify(suspension,never()).settled(any());
    }

    @Test void cancelledJobCreatesDurableCancelAndRenewsOnlyForMatchingReconnectJournal(){
        job.setStatus(JobStatus.CANCELLED);job.setStopStatus(JobStopStatus.PENDING);job.setCancelRequestedAt(now);
        step.setStatus(JobStepStatus.RUNNING);step.setInterruptionReason("JOB_CANCEL");step.setOperationKey("move:1");
        execute.setPhysicalStopConfirmed(false);execute.setState("STARTED");
        var session=new RobotMqttSession();session.setTransportSessionId(UUID.randomUUID());
        when(sessions.lock(robot.getRobotId())).thenReturn(Optional.of(session));
        var registry=mock(MqttSessionRegistry.class);when(registry.fresh(session)).thenReturn(true);
        when(registry.observationFresh(session)).thenReturn(true);
        var properties=new MqttProperties();
        ReflectionTestUtils.setField(control,"registry",registry);
        ReflectionTestUtils.setField(control,"properties",properties);
        ReflectionTestUtils.setField(control,"contracts",mock(com.mediassistrover.backend.validation.MqttContractValidator.class));
        when(commands.save(any(RobotCommandOutbox.class))).thenAnswer(i->i.getArgument(0));
        assertTrue(control.handle(job,step));
        var capture=org.mockito.ArgumentCaptor.forClass(RobotCommandOutbox.class);
        verify(commands).save(capture.capture());var cancel=capture.getValue();
        assertEquals("CANCEL_STEP",cancel.getCommandType());assertEquals(job.getJobId(),cancel.getJobId());
        assertEquals(step.getJobStepId(),cancel.getJobStepId());assertEquals("PENDING",cancel.getState());
        when(commands.findByJobStepIdAndCommandType(step.getJobStepId(),"CANCEL_STEP")).thenReturn(Optional.of(cancel));
        var previousTransport=session.getTransportSessionId();session.setTransportSessionId(UUID.randomUUID());
        // Empty journal must not renew the deadline or retarget the operation.
        session.setHelloJson(new ObjectMapper().createObjectNode());
        control.handle(job,step);
        assertEquals(previousTransport.toString(),cancel.getPayloadJson().path("transportSessionId").asText());
        var hello=new ObjectMapper().createObjectNode();hello.putArray("states").addObject()
            .put("jobId",job.getJobId().toString()).put("jobStepId",step.getJobStepId().toString()).put("operationKey",step.getOperationKey());
        session.setHelloJson(hello);control.handle(job,step);
        assertEquals(session.getTransportSessionId().toString(),cancel.getPayloadJson().path("transportSessionId").asText());
        verify(commands,times(1)).save(any(RobotCommandOutbox.class));
    }

    @Test void recoveryRequestProbesRejectedMoveAcceptedAfterCurrentHello(){
        job.setStatus(JobStatus.CANCELLED);job.setStopStatus(JobStopStatus.RECOVERY_REQUIRED);job.setCancelRequestedAt(now);
        step.setStatus(JobStepStatus.RECOVERY_REQUIRED);step.setInterruptionReason("JOB_CANCEL");step.setOperationKey("move:1");
        var json=new ObjectMapper();
        var session=new RobotMqttSession();session.setTransportSessionId(UUID.randomUUID());
        var hello=json.createObjectNode();hello.putArray("capabilities").add("cancel-stop-recheck-v1");
        session.setHelloJson(hello);
        var registry=mock(MqttSessionRegistry.class);
        when(registry.observationFresh(session)).thenReturn(true);
        ReflectionTestUtils.setField(control,"registry",registry);
        ReflectionTestUtils.setField(control,"properties",new MqttProperties());
        when(sessions.lock(robot.getRobotId())).thenReturn(Optional.of(session));
        var payload=json.createObjectNode().put("transportSessionId",session.getTransportSessionId().toString());
        execute.setPayloadJson(payload.deepCopy());execute.setAcknowledgedAt(now.minusSeconds(10));
        execute.setState("RECOVERY_REQUIRED");execute.setPhysicalStopConfirmed(false);
        var cancel=RobotCommandOutbox.builder().commandId(UUID.randomUUID()).state("REJECTED")
                .payloadJson(payload).expiresAt(now.plusSeconds(1)).acknowledgedAt(now.minusSeconds(2)).build();
        when(commands.findByJobStepIdAndCommandType(step.getJobStepId(),"CANCEL_STEP")).thenReturn(Optional.of(cancel));
        control.handle(job,step);
        assertEquals("REJECTED",cancel.getState());
        control.handle(job,step,true);
        assertEquals("PENDING",cancel.getState());
        assertNull(cancel.getAcknowledgedAt());
        assertEquals(JobStopStatus.RECOVERY_REQUIRED,job.getStopStatus());
        assertFalse(execute.getPhysicalStopConfirmed());
        verify(commands,never()).save(any());
    }
}
