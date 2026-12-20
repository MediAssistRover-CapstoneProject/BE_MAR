package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.mapping.MappingLifecycleService;
import com.mediassistrover.backend.repository.RobotCommandOutboxRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StandaloneMoveFailureTest {
    private final PatrolContinuationTest f=new PatrolContinuationTest();
    private final Job job=f.job;
    private final JobStep step=f.completed(f.move, JobStepStatus.FAILED);
    private final RobotCommandOutboxRepository commands=mock(RobotCommandOutboxRepository.class);
    private final RobotCommandOutbox record;
    private final StepTransition route=StepTransition.builder().fromStep(f.move).outcome(TransitionOutcome.FAILURE)
            .terminalStatus(TerminalStatus.RECOVERY_REQUIRED).defaultTransition(true).priority(1).build();

    StandaloneMoveFailureTest() throws Exception {
        f.wf.setServiceType("CUSTOM");
        f.wf.setDefinitionHash("published");
        job.setWorkflowHash("published");
        job.setMap(FacilityMap.builder().mapId(UUID.randomUUID()).build());
        when(f.suspension.isPatrol(job)).thenReturn(false);
        f.wf.setCompiledDefinitionJson(f.json.readTree("""
                {"steps":[{"stepCode":"MOVE_A","stepType":"MOVE"}],"requiredCapabilities":[],
                 "transitions":[{"outcome":"FAILURE","terminalStatus":"RECOVERY_REQUIRED"},
                     {"outcome":"SUCCESS","terminalStatus":"SUCCEEDED"},{"outcome":"TIMEOUT","terminalStatus":"RECOVERY_REQUIRED"}]}
                """));
        f.wf.setInputUiJson(f.json.readTree("""
                {"designer":{"version":1,"terminalRoutes":{"MOVE_A:SUCCESS:1":"end"},"automaticErrorRoutes":[
                    {"fromStepCode":"MOVE_A","outcome":"FAILURE","terminalStatus":"RECOVERY_REQUIRED"},
                    {"fromStepCode":"MOVE_A","outcome":"TIMEOUT","terminalStatus":"RECOVERY_REQUIRED"}]}}
                """));
        step.setErrorCode("PATH_UNAVAILABLE");
        step.setResolvedInputsJson(f.json.createObjectNode().put("mode","NORMAL").put("map_id",job.getMap().getMapId().toString())
                .put("endpoint_id",UUID.randomUUID().toString()).put("max_speed_mps",.35));
        step.setErrorDetailsJson(f.json.createObjectNode().put("status","FAILED").put("errorCode","PATH_UNAVAILABLE")
                .put("physicalStopConfirmed",true).put("retryable",false));
        UUID commandId=UUID.randomUUID();
        record=RobotCommandOutbox.builder().commandId(commandId).robotId(f.robot.getRobotId()).jobId(job.getJobId()).jobStepId(step.getJobStepId())
                .operationKey(step.getOperationKey()).sendAttempts(1).state("COMPLETED").physicalStopConfirmed(true)
                .payloadJson(f.json.createObjectNode().set("step",f.json.createObjectNode().put("stepType","MOVE")))
                .resultEnvelopeJson(f.json.createObjectNode().put("messageType","STEP_ERROR")
                        .put("messageId",UUID.randomUUID().toString()).put("correlationId",commandId.toString())
                        .put("robotId",f.robot.getRobotId().toString()).put("jobId",job.getJobId().toString())
                        .put("jobStepId",step.getJobStepId().toString()).put("operationKey",step.getOperationKey())
                        .set("payload",step.getErrorDetailsJson().deepCopy())).build();
        ReflectionTestUtils.setField(f.control,"commands",commands);
        doCallRealMethod().when(f.control).confirmedStandaloneStop(job,step);
        when(commands.findByJobIdOrderByCreatedAt(job.getJobId())).thenReturn(List.of(record));
        when(f.transitions.resolve(step)).thenReturn(route);
    }

    private void recordedFailure(String errorCode) {
        step.setErrorCode(errorCode);
        ((ObjectNode)step.getErrorDetailsJson()).put("status",step.getStatus().name()).put("errorCode",errorCode);
        ((ObjectNode)record.getResultEnvelopeJson()).set("payload",step.getErrorDetailsJson().deepCopy());
    }

    @ParameterizedTest
    @ValueSource(strings={"PATH_UNAVAILABLE","CARGO_ESCAPE_SCAN_NOT_READY","FINAL_ALIGNMENT_BLOCKED",
            "ENDPOINT_FINAL_POSE_NOT_CONFIRMED","ENDPOINT_POSITION_NOT_CONFIRMED","NAV_GATE_BLOCKED",
            "NAV_ABORTED","NAV_OSCILLATION","NAV_RECOVERY_NO_CLEAR_MANEUVER","CARGO_REVERSE_BLOCKED",
            "CARGO_ESCAPE_TURN_BLOCKED","FINAL_ALIGNMENT_TIMEOUT"})
    void stoppedPathFailureFinishesOnTheSameAdvanceWithoutDisconnect(String errorCode) {
        recordedFailure(errorCode);
        f.orchestrator.advance(job.getJobId());
        assertEquals(JobStatus.FAILED,job.getStatus());
        assertEquals(errorCode,job.getErrorCode());
        assertEquals(f.now,job.getEndedAt());
        assertEquals(RobotStatus.IDLE,f.robot.getStatus());
        assertEquals(JobTaskStatus.FAILED,f.runtimeTask.getStatus());
        assertEquals(TerminalStatus.RECOVERY_REQUIRED,route.getTerminalStatus());
        verify(f.dispatch,never()).dispatch(any());
    }

    @Test void piTimeoutRequiresMatchingTerminalReceipt() {
        route.setOutcome(TransitionOutcome.TIMEOUT);
        step.setStatus(JobStepStatus.TIMED_OUT);
        recordedFailure("STEP_TIMEOUT");
        f.orchestrator.advance(job.getJobId());
        assertEquals(JobStatus.FAILED,job.getStatus());
        assertEquals("STEP_TIMEOUT",job.getErrorCode());
        assertEquals(RobotStatus.IDLE,f.robot.getStatus());
    }

    private void remainsHeld() {
        f.orchestrator.advance(job.getJobId());
        assertEquals(JobStatus.RECOVERY_REQUIRED,job.getStatus());
        assertNull(job.getEndedAt());
        assertEquals(RobotStatus.ERROR,f.robot.getStatus());
    }

    @Test void explicitAdminRecoveryWinsEvenWithStaleAutomaticMetadata() {
        ((ObjectNode)f.wf.getInputUiJson().at("/designer/terminalRoutes")).put("MOVE_A:FAILURE:1","recovery");
        remainsHeld();
    }

    @Test void timeoutWithoutStopCannotRelease() {
        route.setOutcome(TransitionOutcome.TIMEOUT);
        step.setStatus(JobStepStatus.TIMED_OUT);
        recordedFailure("STEP_TIMEOUT");
        record.setPhysicalStopConfirmed(false);
        remainsHeld();
    }

    @Test void interruptedExecutionKeepsTheOriginalCancellationPath() {
        route.setOutcome(TransitionOutcome.TIMEOUT);
        step.setStatus(JobStepStatus.TIMED_OUT);
        step.setInterruptionReason("STEP_TIMEOUT");
        recordedFailure("STEP_TIMEOUT");
        remainsHeld();
    }

    @ParameterizedTest
    @ValueSource(strings={"PHYSICAL_STOP_UNCONFIRMED","GOAL_STOP_UNCONFIRMED","UNKNOWN_FAULT","CONNECTION_LOST"})
    void unrelatedOrUncertainFailuresCannotRelease(String errorCode) {
        recordedFailure(errorCode);
        remainsHeld();
    }

    @ParameterizedTest
    @ValueSource(strings={"correlationId","jobId","jobStepId","robotId","operationKey"})
    void receiptFromAnotherOperationCannotRelease(String field) {
        recordedFailure("CARGO_ESCAPE_SCAN_NOT_READY");
        ((ObjectNode)record.getResultEnvelopeJson()).put(field,UUID.randomUUID().toString());
        remainsHeld();
    }

    @Test void mismatchedStepAndEnvelopeCannotRelease() {
        recordedFailure("FINAL_ALIGNMENT_BLOCKED");
        ((ObjectNode)record.getResultEnvelopeJson().path("payload")).put("errorCode","PATH_UNAVAILABLE");
        remainsHeld();
    }

    @Test void missingOrMismatchedProofCannotReleaseTheRobot() {
        when(commands.findByJobIdOrderByCreatedAt(job.getJobId())).thenReturn(List.of());
        assertFalse(f.control.confirmedStandaloneStop(job,step));
        when(commands.findByJobIdOrderByCreatedAt(job.getJobId())).thenReturn(List.of(record));
        record.setOperationKey("different");
        assertFalse(f.control.confirmedStandaloneStop(job,step));
        record.setOperationKey(step.getOperationKey());
        record.setPhysicalStopConfirmed(false);
        remainsHeld();
    }

    @Test void anotherOutstandingCommandKeepsRecovery() {
        when(commands.findByJobIdOrderByCreatedAt(job.getJobId())).thenReturn(List.of(record,
                RobotCommandOutbox.builder().state("STARTED").build()));
        remainsHeld();
    }

    @Test void openMappingKeepsRecovery() {
        var mapping=mock(MappingLifecycleService.class);
        ReflectionTestUtils.setField(f.orchestrator,"mapping",mapping);
        when(mapping.open(job.getJobId())).thenReturn(true);
        remainsHeld();
    }

    @Test void rejectsTimeoutOtherErrorsGroupsAndMultiStepWorkflows() {
        route.setOutcome(TransitionOutcome.TIMEOUT);
        assertFalse(StandaloneMoveFailure.automaticPathFailure(job,step,route,f.visits));
        route.setOutcome(TransitionOutcome.FAILURE);
        step.setErrorCode("NAV_RECOVERY_NO_CLEAR_MANEUVER");
        assertFalse(StandaloneMoveFailure.automaticPathFailure(job,step,route,f.visits));
        step.setErrorCode("PATH_UNAVAILABLE");
        var input=(ObjectNode)step.getResolvedInputsJson();
        input.put("endpoint_group_id","group");
        assertFalse(StandaloneMoveFailure.automaticPathFailure(job,step,route,f.visits));
        input.remove("endpoint_group_id");
        ((ObjectNode)f.wf.getCompiledDefinitionJson()).withArray("steps").addObject().put("stepType","CONTROL_HARDWARE");
        remainsHeld();
    }

    @Test void deliveryAndPatrolCannotUseStandalonePolicy() {
        f.wf.setServiceType("DELIVERY");
        assertFalse(StandaloneMoveFailure.automaticPathFailure(job,step,route,f.visits));
        f.wf.setServiceType("PATROL");
        remainsHeld();
    }
}
