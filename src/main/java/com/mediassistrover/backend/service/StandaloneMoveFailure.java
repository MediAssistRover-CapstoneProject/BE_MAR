package com.mediassistrover.backend.service;

import com.mediassistrover.backend.entity.Job;
import com.mediassistrover.backend.entity.JobStep;
import com.mediassistrover.backend.entity.StepTransition;
import com.mediassistrover.backend.enums.*;

import java.util.List;
import java.util.Set;

/** Compatibility for the designer's implicit recovery edge on a single, normal, direct MOVE.
 * This checks the graph only. The caller must independently verify the actual stop on MQTT. */
final class StandaloneMoveFailure {
    private StandaloneMoveFailure() {}

    // Only ordinary navigation failures qualify. Never generalize this to a
    // STEP_ERROR with an unknown fault, missing stop evidence or lost transport.
    private static final Set<String> NAVIGATION_FAILURES=Set.of(
            "PATH_UNAVAILABLE", "NAV_ABORTED", "NAV_GATE_BLOCKED", "NAV_OSCILLATION",
            "NAV_RECOVERY_NO_CLEAR_MANEUVER", "CARGO_ESCAPE_SCAN_NOT_READY",
            "CARGO_REVERSE_BLOCKED", "CARGO_ESCAPE_TURN_BLOCKED",
            "ENDPOINT_POSITION_NOT_CONFIRMED", "ENDPOINT_FINAL_POSE_NOT_CONFIRMED",
            "FINAL_ALIGNMENT_BLOCKED", "FINAL_ALIGNMENT_TIMEOUT");

    static boolean automaticPathFailure(Job job, JobStep step, StepTransition route, List<JobStep> visits) {
        // A Pi-side timeout can have a terminal stop receipt. A server-side timeout
        // or interruption alone never proves that the physical action ended.
        boolean eligible=route.getOutcome()==TransitionOutcome.FAILURE && step.getStatus()==JobStepStatus.FAILED
                && step.getErrorCode()!=null && NAVIGATION_FAILURES.contains(step.getErrorCode())
                || route.getOutcome()==TransitionOutcome.TIMEOUT && step.getStatus()==JobStepStatus.TIMED_OUT
                && "STEP_TIMEOUT".equals(step.getErrorCode());
        if (route.getTerminalStatus()!=TerminalStatus.RECOVERY_REQUIRED || route.getToStep()!=null
                || !eligible || !route.isDefaultTransition()
                || route.getPriority()!=1 || route.getConditionJson()!=null && !route.getConditionJson().isNull()
                || !"MOVE".equals(step.getStepTypeSnapshot()) || step.getInterruptionReason()!=null
                || step.getStartedAt()==null || step.getEndedAt()==null || visits.size()!=1
                || step.getJobStepId()==null || !step.getJobStepId().equals(visits.getFirst().getJobStepId())) return false;

        var workflow=job.getWorkflow();
        if (job.getStatus()!=JobStatus.RUNNING || job.getCancelRequestedAt()!=null || job.stopOutstanding()
                || job.getServiceRequest()!=null || job.getRecoveryOfJob()!=null || job.getSchedule()!=null
                || job.getMap()==null || job.getMap().getMapId()==null || job.getRobot()==null
                || job.getRobot().getStatus()!=RobotStatus.BUSY || job.getSchemaVersion()!=3
                || workflow==null || workflow.getServiceType()==null
                || !Set.of("CUSTOM","NAVIGATION").contains(workflow.getServiceType())
                || job.getWorkflowHash()==null || !job.getWorkflowHash().equals(workflow.getDefinitionHash())) return false;

        var input=step.getResolvedInputsJson();
        var receipt=step.getErrorDetailsJson();
        if (input==null || !"NORMAL".equals(input.path("mode").asText())
                || !job.getMap().getMapId().toString().equals(input.path("map_id").asText())
                || input.path("endpoint_id").asText("").isBlank() || input.has("endpoint_group_id")
                || receipt==null || !step.getStatus().name().equals(receipt.path("status").asText())
                || !step.getErrorCode().equals(receipt.path("errorCode").asText())
                || !receipt.path("physicalStopConfirmed").booleanValue()) return false;

        var graph=workflow.getCompiledDefinitionJson();
        var ui=workflow.getInputUiJson();
        String code=step.getStepCodeSnapshot();
        if (graph==null || ui==null || code==null || graph.path("steps").size()!=1
                || !code.equals(graph.at("/steps/0/stepCode").asText())
                || !"MOVE".equals(graph.at("/steps/0/stepType").asText())
                || graph.path("transitions").size()!=3 || !graph.path("requiredCapabilities").isArray()
                || !graph.path("requiredCapabilities").isEmpty()) return false;

        var designer=ui.path("designer");
        var explicit=designer.path("terminalRoutes");
        if (designer.path("version").asInt()!=1 || !explicit.isObject() || explicit.size()!=1
                || !explicit.hasNonNull(code+":SUCCESS:1") || !designer.path("automaticErrorRoutes").isArray()) return false;
        for (var edge:designer.path("automaticErrorRoutes")) {
            if (code.equals(edge.path("fromStepCode").asText()) && route.getOutcome().name().equals(edge.path("outcome").asText())
                    && "RECOVERY_REQUIRED".equals(edge.path("terminalStatus").asText())) return true;
        }
        return false;
    }
}
