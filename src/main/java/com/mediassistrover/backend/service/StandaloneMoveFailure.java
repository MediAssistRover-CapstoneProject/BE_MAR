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

    static boolean automaticPathFailure(Job job, JobStep step, StepTransition route, List<JobStep> visits) {
        if (route.getTerminalStatus()!=TerminalStatus.RECOVERY_REQUIRED || route.getToStep()!=null
                || route.getOutcome()!=TransitionOutcome.FAILURE || !route.isDefaultTransition()
                || route.getPriority()!=1 || route.getConditionJson()!=null && !route.getConditionJson().isNull()
                || step.getStatus()!=JobStepStatus.FAILED || !"MOVE".equals(step.getStepTypeSnapshot())
                || !"PATH_UNAVAILABLE".equals(step.getErrorCode()) || step.getInterruptionReason()!=null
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
                || receipt==null || !"FAILED".equals(receipt.path("status").asText())
                || !"PATH_UNAVAILABLE".equals(receipt.path("errorCode").asText())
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
            if (code.equals(edge.path("fromStepCode").asText()) && "FAILURE".equals(edge.path("outcome").asText())
                    && "RECOVERY_REQUIRED".equals(edge.path("terminalStatus").asText())) return true;
        }
        return false;
    }
}
