package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

@Service @RequiredArgsConstructor
public class DeliveryReceiverDecision {
    public static final String DECLINED = "RECEIVER_DECLINED";
    private final JobRepository jobs;
    private final JobStepRepository steps;
    private final DeliveryRequestRepository deliveries;
    private final StaffOperationalScopePolicy scope;
    private final JobEventRepository events;
    private final OrchestrationWorkService work;
    private final ObjectMapper json;
    private final Clock clock;

    static boolean isDeclined(JobStep step) {
        return step.getStatus() == JobStepStatus.FAILED && DECLINED.equals(step.getErrorCode());
    }

    static boolean available(Job job, JobStep step, Instant now) {
        return job.isBeOrchestrated() && job.getStatus() == JobStatus.RUNNING && job.getCancelRequestedAt() == null
                && !job.stopOutstanding() && job.getWorkflow().getInputUiJson() != null
                && job.getWorkflow().getInputUiJson().path("deliverySosHandover").asBoolean()
                && job.getWorkflow().getInputUiJson().path("receiverMayDecline").asBoolean()
                && step != null && "AUTH_RECEIVER".equals(step.getStepCodeSnapshot())
                && step.getStep().getStepType() == StepType.AUTHENTICATE && step.getStatus() == JobStepStatus.RUNNING
                && step.getStep().getParamsJson() != null && "DELIVERY_RECEIVER".equals(step.getStep().getParamsJson().path("purpose").asText())
                && job.getStartedAt() != null && step.getStartedAt() != null && step.getStartedAt().plusSeconds(step.getTimeoutSecSnapshot()).isAfter(now)
                && job.getStartedAt().plusSeconds(job.getWorkflow().getMaxDurationSec()).isAfter(now);
    }

    /** Serializes with QR/face grant issuance and the scheduler. A replay addresses the original visit. */
    @Transactional
    public void decline(UUID jobId, UUID stepId, String reason, AccountPrincipal principal) {
        var job = jobs.lockById(jobId).orElseThrow(() -> new ResourceNotFoundException("Job not found"));
        var actor = scope.requireCurrentStaffOrAdmin(principal);
        if (job.getServiceRequest() == null || job.getServiceRequest().getRequestType() != ServiceRequestType.DELIVERY)
            throw new BusinessRuleException("Expected a delivery job");
        var delivery = deliveries.lockById(job.getServiceRequest().getServiceRequestId()).orElseThrow();
        if (actor.getRole() != Role.STAFF || delivery.getExpectedReceiverAccount() == null
                || !actor.getAccountId().equals(delivery.getExpectedReceiverAccount().getAccountId()))
            throw new AccessDeniedException("Only the expected receiver may decline");
        var step = steps.lockById(stepId).orElseThrow(() -> new ResourceNotFoundException("Job step not found"));
        if (!jobId.equals(step.getJobTask().getJob().getJobId())) throw new ConflictException("Wrong delivery visit");
        reason = reason.strip();
        if (isDeclined(step) && step.getErrorDetailsJson() != null && step.getErrorDetailsJson().path("reason").asText().equals(reason)
                && actor.getAccountId().toString().equals(step.getErrorDetailsJson().path("actorId").asText())) return;
        var now = clock.instant();
        if (!available(job, step, now) || job.getSelectedJobStep() == null
                || !stepId.equals(job.getSelectedJobStep().getJobStepId()) || delivery.getPickedUpAt() == null
                || delivery.getPickupCompartmentConfirmedAt() == null || delivery.getDeliveredAt() != null)
            throw new ConflictException("Đã qua thời điểm có thể từ chối. Hãy cập nhật trạng thái đơn.");
        var details = json.createObjectNode().put("errorCode", DECLINED).put("reason", reason)
                .put("actorId", actor.getAccountId().toString()).put("actorName", actor.getFullName());
        step.setStatus(JobStepStatus.FAILED);
        step.setErrorCode(DECLINED);
        step.setErrorDetailsJson(details);
        step.setEndedAt(now);
        events.save(JobEvent.builder().jobEventId(UUID.randomUUID()).job(job).robot(job.getRobot()).jobTask(step.getJobTask())
                .jobStep(step).actorAccount(actor).producerType(JobEventProducerType.STAFF).producerSessionId(UUID.randomUUID())
                .sequenceNo(1).eventType(DECLINED).previousStatus("RUNNING").newStatus("FAILED").statusScope("JOB_STEP")
                .eventDataJson(details).occurredAt(now).receivedAt(now).persistedAt(now).build());
        work.request(job);
    }
}
