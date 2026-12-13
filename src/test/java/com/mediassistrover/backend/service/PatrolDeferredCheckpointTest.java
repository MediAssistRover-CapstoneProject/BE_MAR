package com.mediassistrover.backend.service;

import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.mqtt.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.service.impl.*;
import com.mediassistrover.backend.validation.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Exercise the actual graph, transition resolver, round context, runtime guard and orchestrator. */
class PatrolDeferredCheckpointTest {
    private final PatrolContinuationTest f = new PatrolContinuationTest();
    private final Map<String, Step> definitions = new LinkedHashMap<>();
    private final RobotTaskArbitrationService arbitration = mock(RobotTaskArbitrationService.class);
    private final StepTransitionRepository routes = mock(StepTransitionRepository.class);
    private final CheckConditionStepHandler conditions;
    private final Job job = f.job;
    private final List<String> moves = new ArrayList<>();

    PatrolDeferredCheckpointTest() {
        var generated = PatrolTemplateDefinition.graph(f.json, 11, PatrolTemplateDefinition.V6_CODE, 6);
        var graph = generated.graph();
        var workflow = f.wf;
        workflow.setWorkflowCode(generated.workflow().workflowCode());
        workflow.setInputUiJson(generated.workflow().inputUiJson());
        workflow.setInputSchemaJson(generated.workflow().inputSchemaJson());
        workflow.setDefaultInputsJson(generated.workflow().defaultInputsJson());
        workflow.setRequiredCapabilitiesJson(generated.workflow().requiredCapabilitiesJson());
        workflow.setSchemaVersion(3);
        workflow.setGraphVersion(3);
        workflow.setMaxTotalVisits(generated.workflow().maxTotalVisits());
        workflow.setMaxDurationSec(generated.workflow().maxDurationSec());
        workflow.setDefinitionHash("frozen");
        job.setWorkflowHash(workflow.getDefinitionHash());
        job.setPatrolRepeatCount(1);
        var input = f.json.createObjectNode().put("map_id", UUID.randomUUID().toString()).put("max_speed_mps", .25);
        var checkpoints = input.putArray("checkpoints");
        for (int n = 0; n < 3; n++) checkpoints.addObject().put("endpoint_id", UUID.randomUUID().toString());
        job.setInputJson(input);
        for (var action : graph.steps()) {
            definitions.put(action.stepCode(), Step.builder().stepId(UUID.randomUUID()).workflow(workflow).task(f.task)
                    .stepType(action.stepType()).stepCode(action.stepCode()).paramsJson(action.paramsJson()).enabled(true)
                    .inputMappingJson(action.inputMappingJson()).timeoutSec(action.timeoutSec()).sequenceNo(action.sequenceNo())
                    .maxAttempts(action.maxAttempts()).maxVisits(action.maxVisits()).retryCodesJson(action.retryCodesJson())
                    .auditLevel(action.auditLevel()).build());
        }
        workflow.setStartStep(definitions.get(graph.startStepCode()));
        List<StepTransition> edges = graph.transitions().stream().map(edge -> StepTransition.builder()
                .transitionId(UUID.randomUUID()).workflow(workflow).fromStep(definitions.get(edge.fromStepCode()))
                .toStep(definitions.get(edge.toStepCode())).outcome(edge.outcome()).priority(edge.priority())
                .conditionJson(edge.conditionJson()).terminalStatus(edge.terminalStatus())
                .defaultTransition(edge.defaultTransition()).build()).toList();
        when(routes.findByWorkflowWorkflowIdOrderByFromStepSequenceNoAscOutcomeAscPriorityAsc(workflow.getWorkflowId()))
                .thenReturn(edges);
        when(routes.findByFromStepStepIdAndOutcomeOrderByPriorityAsc(any(), any())).thenAnswer(i -> edges.stream()
                .filter(e -> e.getFromStep().getStepId().equals(i.getArgument(0)) && e.getOutcome() == i.getArgument(1))
                .sorted(Comparator.comparingInt(StepTransition::getPriority)).toList());
        var transitions = new WorkflowRuntimeTransitionServiceImpl(routes);
        var validator = new StepInputContractValidator(new WorkflowJsonValidator());
        var scope = mock(StepInputScopeValidator.class);
        var resolver = new JobStepInputResolverImpl(f.steps, f.json, validator, scope,
                mock(OperationAuthorizationService.class), mock(NavigationTargetService.class));
        conditions = new CheckConditionStepHandler(new SafeConditionEvaluator(), resolver, f.json);
        ReflectionTestUtils.setField(f.orchestrator, "resolver", resolver);
        ReflectionTestUtils.setField(f.orchestrator, "transitions", transitions);
        ReflectionTestUtils.setField(f.orchestrator, "guard", new JobStepRuntimeGuardImpl(f.steps, transitions));
        ReflectionTestUtils.setField(f.orchestrator, "arbitration", arbitration);
        ReflectionTestUtils.setField(f.orchestrator, "executionPolicy", new StepExecutionPolicy(new MqttProperties()));
        when(f.control.confirmedPatrolStop(eq(job), any())).thenReturn(true);
    }

    @Test void compilesBoundedGraphAndPreservesV5Default() {
        var steps = mock(StepRepository.class);
        var tasks = mock(TaskRepository.class);
        f.task.setConfigJson(f.json.createObjectNode());
        f.task.setTaskCode("PATROL");
        when(steps.findByWorkflowWorkflowIdOrderBySequenceNoAsc(f.wf.getWorkflowId())).thenReturn(List.copyOf(definitions.values()));
        when(tasks.findByWorkflowWorkflowIdOrderBySequenceNoAsc(f.wf.getWorkflowId())).thenReturn(List.of(f.task));
        var json = new WorkflowJsonValidator();
        var validator = new WorkflowStepContractValidator(new StepInputContractValidator(json), mock(StepInputScopeValidator.class));
        var compiler = new WorkflowValidationServiceImpl(tasks, steps, routes, f.json, json, validator);
        assertEquals(definitions.size(), compiler.validateAndCompile(f.wf).stepCount());
        var defaults = PatrolTemplateDefinition.graph(f.json, 11, PatrolTemplateDefinition.CODE);
        assertEquals(5, defaults.workflow().inputUiJson().at("/patrol_template/version").intValue());
        assertTrue(defaults.graph().steps().stream().noneMatch(step -> step.stepCode().endsWith("_RETRY")));
        assertEquals("GROUP_1_NEXT", defaults.graph().transitions().stream()
                .filter(edge -> "GROUP_1_MOVE".equals(edge.fromStepCode()) && edge.outcome()==TransitionOutcome.FAILURE
                        && !edge.defaultTransition()).findFirst().orElseThrow().toStepCode());
    }

    private JobStep advance() {
        f.pending.setRequestedGeneration(f.pending.getRequestedGeneration() + 1);
        f.orchestrator.advance(job.getJobId());
        return job.getSelectedJobStep();
    }

    private void complete(JobStep step, String error) {
        step.setStartedAt(f.now);
        step.setEndedAt(f.now);
        step.setStatus(error == null ? JobStepStatus.SUCCEEDED : JobStepStatus.FAILED);
        if (step.getStep().getStepType() == StepType.CHECK_CONDITION) {
            step.setResultJson(conditions.execute(step, step.getResolvedInputsJson()).result());
            return;
        }
        assertEquals(StepType.MOVE, step.getStep().getStepType());
        verify(f.dispatch).dispatch(step);
        moves.add(step.getStepCodeSnapshot());
        if (error == null) {
            step.setResultJson(f.json.createObjectNode().put("reached", true)
                    .set("endpoint_id", step.getResolvedInputsJson().get("endpoint_id")));
        } else {
            step.setErrorCode(error);
            step.setErrorDetailsJson(f.json.createObjectNode().put("status", "FAILED")
                    .put("physicalStopConfirmed", true).put("errorCode", error));
        }
    }

    private void run(Set<String> blocked) {
        for (int i = 0; i < 120; i++) {
            var step = advance();
            if (job.getStatus() != JobStatus.RUNNING) return;
            assertEquals(JobStepStatus.PENDING, step.getStatus());
            complete(step, job.getPatrolRound() == 1 && blocked.contains(step.getStepCodeSnapshot()) ? "PATH_UNAVAILABLE" : null);
        }
        fail("Unbounded patrol");
    }

    @Test void skipsOnlyUntilTailThenTriesOnceAndDoesNotCarryOverToRoundTwo() {
        job.setPatrolRepeatCount(2);
        run(Set.of("MOVE_1", "MOVE_2"));
        assertEquals(List.of("MOVE_1","MOVE_2","MOVE_3","MOVE_2_RETRY","MOVE_1_RETRY","MOVE_1","MOVE_2","MOVE_3"), moves);
        assertEquals(JobStatus.SUCCEEDED, job.getStatus());
        assertEquals(JobTaskStatus.SUCCEEDED, f.runtimeTask.getStatus());
        assertEquals(2, f.visits.stream().filter(PatrolDeferredCheckpoint::blocked).count());
    }

    @Test void retryFailureEndsJobWithoutClaimingSuccessOrStartingNextRound() {
        job.setPatrolRepeatCount(2);
        run(Set.of("MOVE_2", "MOVE_2_RETRY"));
        assertEquals(List.of("MOVE_1", "MOVE_2", "MOVE_3", "MOVE_2_RETRY"), moves);
        assertEquals(JobStatus.FAILED, job.getStatus());
        assertEquals(JobTaskStatus.FAILED, f.runtimeTask.getStatus());
        assertEquals("PATH_UNAVAILABLE", job.getErrorCode());
    }

    @Test void dynamicLastStopDoesNotImmediatelyRetry() {
        run(Set.of("MOVE_3"));
        assertEquals(List.of("MOVE_1", "MOVE_2", "MOVE_3"), moves);
        assertEquals(JobStatus.FAILED, job.getStatus());
        assertEquals("PATH_UNAVAILABLE", job.getErrorCode());
    }

    @Test void fullTemplateReachesItsTail() {
        var checkpoints = (com.fasterxml.jackson.databind.node.ArrayNode) job.getInputJson().get("checkpoints");
        for (int i=3; i<11; i++) checkpoints.addObject().put("endpoint_id", UUID.randomUUID().toString());
        run(Set.of("MOVE_10"));
        assertEquals(List.of("MOVE_10","MOVE_11","MOVE_10_RETRY"), moves.subList(9, 12));
        assertEquals(JobStatus.SUCCEEDED, job.getStatus());
    }

    private JobStep firstFailure(String error) {
        complete(advance(), null);
        var step = advance();
        complete(step, error);
        return step;
    }

    @Test void stopEvidenceMustExistInOutboxAsWellAsPayload() {
        var failed = firstFailure("PATH_UNAVAILABLE");
        when(f.control.confirmedPatrolStop(job, failed)).thenReturn(false);
        advance();
        assertEquals(JobStatus.RECOVERY_REQUIRED, job.getStatus());
        assertSame(failed, job.getSelectedJobStep());
        verify(f.dispatch, times(1)).dispatch(any());
    }

    @Test void unknownStopInPayloadNeverDefers() {
        var failed = firstFailure("PATH_UNAVAILABLE");
        ((com.fasterxml.jackson.databind.node.ObjectNode)failed.getErrorDetailsJson()).remove("physicalStopConfirmed");
        advance();
        assertEquals(JobStatus.RECOVERY_REQUIRED, job.getStatus());
        verify(f.dispatch, times(1)).dispatch(any());
    }

    @Test void cannotChangeEndpointAcceptAnInterruptedOperationOrUseTheRuleForV5() {
        var blocked = firstFailure("PATH_UNAVAILABLE");
        assertTrue(PatrolDeferredCheckpoint.canDefer(job, blocked, "DEFER_1"));
        assertFalse(PatrolDeferredCheckpoint.canDefer(job, blocked, "DEFER_2"));
        assertFalse(PatrolDeferredCheckpoint.allRevisited(job, f.visits));
        blocked.setInterruptionReason("JOB_SUSPEND");
        assertFalse(PatrolDeferredCheckpoint.canDefer(job, blocked, "DEFER_1"));
        blocked.setInterruptionReason(null);
        f.wf.setWorkflowCode(PatrolTemplateDefinition.CODE);
        assertFalse(PatrolDeferredCheckpoint.canDefer(job, blocked, "DEFER_1"));
        f.wf.setWorkflowCode(PatrolTemplateDefinition.V6_CODE);
        ((com.fasterxml.jackson.databind.node.ObjectNode)blocked.getResolvedInputsJson()).put("endpoint_id", UUID.randomUUID().toString());
        assertFalse(PatrolDeferredCheckpoint.canDefer(job, blocked, "DEFER_1"));
    }

    @Test void heldWaitsAndCancellationWins() {
        var failed = firstFailure("PATH_UNAVAILABLE");
        when(f.suspension.hasHolds(job)).thenReturn(true);
        assertSame(failed, advance());
        when(f.suspension.hasHolds(job)).thenReturn(false);
        when(arbitration.patrolPublicationBlocked(job)).thenReturn(true);
        assertSame(failed, advance());
        job.setCancelRequestedAt(f.now);
        advance();
        assertEquals(JobStatus.CANCELLED, job.getStatus());
        verify(f.dispatch, times(1)).dispatch(any());
    }

    @Test void unrelatedMoveErrorsRemainTerminal() {
        firstFailure("UNSAFE_VELOCITY_GRAPH");
        advance();
        assertEquals(JobStatus.FAILED, job.getStatus());
        verify(f.dispatch, times(1)).dispatch(any());
    }

    @Test void outboxStopMustBelongToSameOperationAndRobotAndBeSettled() {
        var failed = firstFailure("PATH_UNAVAILABLE");
        var repo = mock(RobotCommandOutboxRepository.class);
        var control = mock(MqttOperationControlService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(control, "commands", repo);
        assertFalse(control.confirmedPatrolStop(job, failed));
        var record = RobotCommandOutbox.builder().jobId(job.getJobId()).robotId(f.robot.getRobotId())
                .operationKey(failed.getOperationKey()).sendAttempts(1).state("COMPLETED").physicalStopConfirmed(true).build();
        when(repo.findByJobStepId(failed.getJobStepId())).thenReturn(Optional.of(record));
        assertTrue(control.confirmedPatrolStop(job, failed));
        record.setPhysicalStopConfirmed(false);
        assertFalse(control.confirmedPatrolStop(job, failed));
        record.setPhysicalStopConfirmed(true);
        record.setOperationKey("another");
        assertFalse(control.confirmedPatrolStop(job, failed));
        record.setOperationKey(failed.getOperationKey());
        when(repo.existsUnreconciledByJobId(job.getJobId())).thenReturn(true);
        assertFalse(control.confirmedPatrolStop(job, failed));
    }
}
