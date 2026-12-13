package com.mediassistrover.backend.service;

import com.mediassistrover.backend.entity.Job;
import com.mediassistrover.backend.entity.JobStep;
import com.mediassistrover.backend.enums.JobStatus;
import com.mediassistrover.backend.enums.JobStepStatus;
import com.mediassistrover.backend.enums.RobotStatus;

import java.util.List;
import java.util.regex.Pattern;

/** V6 only. The graph controls sequencing. Receipts and immutable visits control eligibility. */
final class PatrolDeferredCheckpoint {
    private static final Pattern DIRECT = Pattern.compile("MOVE_([1-9]|10)");

    private PatrolDeferredCheckpoint() { }

    static boolean enabled(Job job) {
        return job.getWorkflow() != null && PatrolTemplateDefinition.V6_CODE.equals(job.getWorkflow().getWorkflowCode())
                && PatrolWorkflowService.isTemplate(job.getWorkflow())
                && job.getWorkflow().getInputUiJson().at("/patrol_template/version").asInt() == PatrolTemplateDefinition.DEFERRED_VERSION;
    }

    static boolean blocked(JobStep step) {
        return step.getStatus() == JobStepStatus.FAILED && "MOVE".equals(step.getStepTypeSnapshot())
                && "PATH_UNAVAILABLE".equals(step.getErrorCode()) && step.getStepCodeSnapshot() != null
                && DIRECT.matcher(step.getStepCodeSnapshot()).matches();
    }

    static boolean canDefer(Job job, JobStep step, String target) {
        if (!enabled(job) || !blocked(step) || job.getStatus() != JobStatus.RUNNING || !job.isBeOrchestrated()
                || job.getSchemaVersion() != 3 || job.getRobot() == null || job.getRobot().getStatus() != RobotStatus.BUSY
                || job.getCancelRequestedAt() != null || job.stopOutstanding() || step.getInterruptionReason() != null
                || job.getWorkflowHash() == null || !job.getWorkflowHash().equals(job.getWorkflow().getDefinitionHash())
                || job.getPatrolRound() != step.getPatrolRound() || step.getStartedAt() == null || step.getEndedAt() == null)
            return false;
        int slot = Integer.parseInt(step.getStepCodeSnapshot().substring("MOVE_".length()));
        var receipt = step.getErrorDetailsJson();
        var input = step.getResolvedInputsJson();
        var checkpoint = job.getInputJson().path("checkpoints").path(slot - 1);
        return ("DEFER_" + slot).equals(target) && receipt != null && "FAILED".equals(receipt.path("status").asText())
                && "PATH_UNAVAILABLE".equals(receipt.path("errorCode").asText())
                && receipt.path("physicalStopConfirmed").booleanValue()
                && input != null && "PATROL".equals(input.path("mode").asText())
                && checkpoint.path("endpoint_id").isTextual() && !checkpoint.hasNonNull("endpoint_group_id")
                && checkpoint.path("endpoint_id").equals(input.path("endpoint_id"))
                && job.getInputJson().path("map_id").equals(input.path("map_id"));
    }

    /** A successful retry is scoped to the same round, slot, map and actual reached endpoint. */
    static boolean allRevisited(Job job, List<JobStep> visits) {
        var round = visits.stream().filter(s -> s.getPatrolRound() == job.getPatrolRound()).toList();
        for (var failed : round) {
            if (!blocked(failed)) continue;
            var input = failed.getResolvedInputsJson();
            boolean reached = round.stream().anyMatch(s -> s.getStatus() == JobStepStatus.SUCCEEDED
                    && (failed.getStepCodeSnapshot() + "_RETRY").equals(s.getStepCodeSnapshot())
                    && s.getExecutionSequenceNo() > failed.getExecutionSequenceNo()
                    && input.equals(s.getResolvedInputsJson()) && s.getResultJson() != null
                    && s.getResultJson().path("reached").booleanValue()
                    && input.path("endpoint_id").equals(s.getResultJson().path("endpoint_id")));
            if (!reached) return false;
        }
        return true;
    }
}
