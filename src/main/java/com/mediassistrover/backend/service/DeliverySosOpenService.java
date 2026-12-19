package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mediassistrover.backend.entity.AuthVerification;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.exception.ConflictException;
import com.mediassistrover.backend.exception.ResourceNotFoundException;
import com.mediassistrover.backend.mqtt.MqttStepDispatchService;
import com.mediassistrover.backend.repository.AuthVerificationRepository;
import com.mediassistrover.backend.repository.DeliveryRequestRepository;
import com.mediassistrover.backend.repository.JobRepository;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

/** Staff consent for a single returned delivery. Only the workflow can dispatch UNLOCK_SOS. */
@Service
@RequiredArgsConstructor
public class DeliverySosOpenService {
    private final JobRepository jobs;
    private final DeliveryRequestRepository deliveries;
    private final AuthVerificationRepository verifications;
    private final StaffOperationalScopePolicy scope;
    private final DeliverySosHandoverService handover;
    private final DeliveryAuthenticationPolicy policy;
    private final MqttStepDispatchService mqtt;
    private final RuntimeStepCompletionService completion;
    private final AuditService audit;
    private final ObjectMapper json;
    private final Clock clock;

    public record Receipt(UUID jobId, UUID authJobStepId, Instant acceptedAt) {}

    @Transactional
    public Receipt confirm(UUID jobId, UUID authJobStepId, AccountPrincipal principal, RequestMetadata metadata) {
        var job = jobs.lockById(jobId).orElseThrow(() -> new ResourceNotFoundException("Job not found"));
        var actor = scope.requireCurrentStaffOrAdmin(principal);
        if (actor.getRole() != Role.STAFF) throw new AccessDeniedException("Staff required");
        if (!DeliverySosWaitWindow.isDeliverySos(job)) throw new BusinessRuleException("DELIVERY_SOS_HANDOVER_NOT_ACTIVE");

        // The Job lock and unique auth_job_step_id serialize a double tap and a simultaneous scheduler tick.
        var previous = verifications.findByAuthJobStepJobStepId(authJobStepId).orElse(null);
        if (previous != null) {
            if (!jobId.equals(previous.getJob().getJobId()) || previous.getPurpose() != AuthVerificationPurpose.DELIVERY_SOS
                    || previous.getMethod() != AuthVerificationMethod.STAFF_CONFIRMATION
                    || !actor.getAccountId().equals(previous.getActorAccount().getAccountId()))
                throw new AccessDeniedException("This confirmation belongs to a different handover");
            return new Receipt(jobId, authJobStepId, previous.getIssuedAt());
        }
        var step = job.getSelectedJobStep();
        if (step == null || !authJobStepId.equals(step.getJobStepId()))
            throw new ConflictException("DELIVERY_SOS_STEP_CHANGED");
        var cargo = deliveries.lockById(job.getServiceRequest().getServiceRequestId())
                .orElseThrow(() -> new ResourceNotFoundException("Delivery not found"));
        if (!DeliverySosWaitWindow.eligible(job, step, cargo))
            throw new BusinessRuleException("DELIVERY_SOS_HANDOVER_NOT_ACTIVE");
        if (!actor.getAccountId().equals(handover.requireResponder(job, cargo).getAccountId()))
            throw new AccessDeniedException("Only the current SOS room responder may confirm opening");
        policy.require(cargo);
        if (!mqtt.supportsSosUnlock(job.getRobot().getRobotId()))
            throw new BusinessRuleException("DELIVERY_SOS_ROBOT_NOT_READY");

        var now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        var deadline = job.getStartedAt().plusSeconds(job.getWorkflow().getMaxDurationSec());
        if (!deadline.isAfter(now)) throw new BusinessRuleException("DELIVERY_SOS_HANDOVER_EXPIRED");
        DeliverySosWaitWindow.extendIfExpired(job, step, cargo, now);
        var until = now.plusSeconds(30).isBefore(deadline) ? now.plusSeconds(30) : deadline;
        var purpose = AuthVerificationPurpose.DELIVERY_SOS;
        var verification = verifications.saveAndFlush(AuthVerification.builder().job(job).authJobStep(step)
                .actorAccount(actor).actorTokenVersion(actor.getTokenVersion()).method(AuthVerificationMethod.STAFF_CONFIRMATION)
                .purpose(purpose).requiredPermission(purpose.permission()).issuedAt(now).validUntil(until).build());
        var result = json.createObjectNode().put("verified", true)
                .put("verification_id", verification.getVerificationId().toString())
                .put("actor_account_id", actor.getAccountId().toString()).put("purpose", purpose.name())
                .put("service_request_id", cargo.getServiceRequestId().toString())
                .put("verified_at", now.toString()).put("valid_until", until.toString());
        job.setAssignedStaffAccount(actor);
        if (!completion.complete(step, result, actor, JobEventProducerType.STAFF, "DELIVERY_SOS_OPEN_CONFIRMED", null))
            throw new ConflictException("DELIVERY_SOS_STEP_CHANGED");
        audit.record(actor, "DELIVERY_SOS_OPEN_CONFIRMED", "AuthVerification", verification.getVerificationId(), null,
                Map.of("jobId", jobId, "authJobStepId", authJobStepId, "robotId", job.getRobot().getRobotId()), metadata);
        return new Receipt(jobId, authJobStepId, now);
    }
}
