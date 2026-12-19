package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.entity.DeliveryRequest;
import com.mediassistrover.backend.entity.Job;
import com.mediassistrover.backend.entity.JobStep;
import com.mediassistrover.backend.enums.JobStatus;
import com.mediassistrover.backend.enums.JobStepStatus;
import com.mediassistrover.backend.enums.ServiceRequestType;
import com.mediassistrover.backend.enums.StepType;

import java.time.Duration;
import java.time.Instant;

/** Renew only the waiting period for a staff decision while the returned cargo is still sealed. */
public final class DeliverySosWaitWindow {
    private DeliverySosWaitWindow() {}

    public static boolean isDeliverySos(Job job) {
        return job != null && job.isBeOrchestrated() && job.getSchemaVersion() == 3
                && job.getWorkflow() != null && job.getWorkflow().getInputUiJson() != null
                && job.getWorkflow().getInputUiJson().path("deliverySosHandover").asBoolean()
                && job.getServiceRequest() != null
                && job.getServiceRequest().getRequestType() == ServiceRequestType.DELIVERY;
    }

    public static boolean isSosWait(Job job, JobStep step) {
        if (!isDeliverySos(job) || step == null || !DeliverySosHandoverService.AUTH.equals(step.getStepCodeSnapshot())
                || !"AUTHENTICATE".equals(step.getStepTypeSnapshot()) || step.getStep() == null
                || step.getStep().getStepType() != StepType.AUTHENTICATE
                || step.getStep().getParamsJson() == null || step.getResolvedInputsJson() == null) return false;
        var params = step.getStep().getParamsJson();
        var resolved = step.getResolvedInputsJson();
        // The pre-upgrade template and a wait already in progress can still carry QR_CODE.
        // Both versions require the same staff API decision. No QR is issued or accepted for SOS.
        String method = params.path("method").asText();
        return "DELIVERY_SOS".equals(params.path("purpose").asText())
                && "DELIVERY_SOS".equals(resolved.path("purpose").asText())
                && job.getServiceRequest().getServiceRequestId() != null
                && job.getServiceRequest().getServiceRequestId().toString().equals(resolved.path("service_request_id").asText())
                && ("STAFF_CONFIRMATION".equals(method) || "QR_CODE".equals(method))
                && ("STAFF_CONFIRMATION".equals(resolved.path("method").asText())
                    || "QR_CODE".equals(method) && "QR_CODE".equals(resolved.path("method").asText()));
    }

    public static boolean eligible(Job job, JobStep step, DeliveryRequest delivery) {
        if (!isSosWait(job, step)
                || job.getStatus() != JobStatus.RUNNING || job.getCancelRequestedAt() != null || job.stopOutstanding()
                || job.getStartedAt() == null || job.getEndedAt() != null || job.getRobot() == null
                || job.getSelectedJobStep() == null || step.getJobStepId() == null
                || !step.getJobStepId().equals(job.getSelectedJobStep().getJobStepId())
                || step.getStatus() != JobStepStatus.RUNNING || step.getStartedAt() == null || step.getSelectedAt() == null
                || step.getJobTask() == null || step.getJobTask().getJob() == null
                || !job.getJobId().equals(step.getJobTask().getJob().getJobId())
                || step.getEndedAt() != null || step.getInterruptionRequestedAt() != null
                || step.getTimeoutSecSnapshot() <= 0 || step.getStep().getTimeoutSec() <= 0
                || delivery == null || delivery.getServiceRequestId() == null
                || !delivery.getServiceRequestId().equals(job.getServiceRequest().getServiceRequestId())
                || delivery.getSosHandoverJobId() == null || !delivery.getSosHandoverJobId().equals(job.getJobId())
                || delivery.getSosArrivedAt() == null || delivery.getSosHandoverEndpoint() == null
                || delivery.getPickedUpAt() == null || delivery.getPickupCompartmentConfirmedAt() == null
                || delivery.getDeliveryPayloadConfirmedAt() != null || delivery.getDeliveredAt() != null
                || delivery.getSosRecoveredAt() != null || delivery.getSosRecoveredBy() != null) return false;
        return job.getMap() != null && job.getMap().getMapId() != null && delivery.getMap() != null
                && delivery.getSosHandoverEndpoint().getMap() != null
                && job.getMap().getMapId().equals(delivery.getMap().getMapId())
                && job.getMap().getMapId().equals(delivery.getSosHandoverEndpoint().getMap().getMapId());
    }

    /**
     * Requires the Job write lock. Only renew the selected server-side wait.
     * Keep the visit, start time, job deadline and physical operations intact.
     */
    public static boolean extendIfExpired(Job job, JobStep step, DeliveryRequest delivery, Instant now) {
        if (!eligible(job, step, delivery)) return false;
        Instant start = step.getStartedAt();
        if (start.plusSeconds(step.getTimeoutSecSnapshot()).isAfter(now)) return false;
        Instant hardStop = job.getStartedAt().plusSeconds(job.getWorkflow().getMaxDurationSec());
        // If the scheduler was down, resume with one window from now, without replaying missed windows.
        long window = Math.min(300, step.getStep().getTimeoutSec());
        long total = Math.min(Duration.between(start, hardStop).getSeconds(),
                Duration.between(start, now).getSeconds() + window);
        Instant next = start.plusSeconds(total);
        if (!next.isAfter(now)) return false;
        step.setTimeoutSecSnapshot(Math.toIntExact(total));
        if (step.getResultJson() instanceof ObjectNode wait) {
            step.setResultJson(wait.deepCopy().put("expires_at", next.toString()));
        }
        return true;
    }
}
