package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.mediassistrover.backend.entity.Job;
import com.mediassistrover.backend.entity.JobStep;
import com.mediassistrover.backend.entity.RobotCommandOutbox;

/** Only explicitly opted-in direct navigation can yield to a fall outside patrol. */
public final class NormalMoveFallPolicy {
    private NormalMoveFallPolicy() {}
    public static final String REVIEW = "FALL_REVIEW";

    public static boolean eligible(Job job, JobStep step) {
        if (job == null || !job.isBeOrchestrated() || job.getSchemaVersion() != 3 || job.getWorkflow() == null
                || job.getServiceRequest() != null || job.getRecoveryOfJob() != null || step == null
                || step.isMappingCleanup() || !"MOVE".equals(step.getStepTypeSnapshot())) return false;
        String service = job.getWorkflow().getServiceType();
        if (!"CUSTOM".equalsIgnoreCase(service) && !"NAVIGATION".equalsIgnoreCase(service)) return false;
        var params = step.getResolvedInputsJson();
        return params != null && "NORMAL".equals(params.path("mode").asText())
                && params.path("endpoint_id").isTextual() && !params.path("endpoint_id").asText().isBlank();
    }

    public static boolean capable(JsonNode hello) {
        if (hello == null || hello.path("simulation").asBoolean()) return false;
        boolean observation = false, normal = false;
        for (var capability : hello.path("capabilities")) {
            if ("fall-observation-v1".equals(capability.asText())) observation = true;
            if ("normal-fall-observation-v1".equals(capability.asText())) normal = true;
        }
        return observation && normal;
    }

    /** The frozen command, not the robot's current HELLO, authorizes this operation. */
    public static boolean enabled(Job job, JobStep step, RobotCommandOutbox command) {
        return eligible(job, step) && command != null && "EXECUTE_STEP".equals(command.getCommandType())
                && command.getPayloadJson() != null
                && command.getPayloadJson().path("fallObservation").isBoolean()
                && command.getPayloadJson().path("fallObservation").booleanValue()
                && job.getJobId().equals(command.getJobId()) && job.getRobot() != null
                && job.getRobot().getRobotId().equals(command.getRobotId())
                && step.getJobStepId().equals(command.getJobStepId())
                && step.getOperationKey().equals(command.getOperationKey());
    }
}
