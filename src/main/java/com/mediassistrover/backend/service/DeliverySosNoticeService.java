package com.mediassistrover.backend.service;

import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;

/** Transfer only the invitation. Confirming the handover and dispatching the unlock each check duty again. */
@Service
@RequiredArgsConstructor
public class DeliverySosNoticeService {
    private final JobRepository jobs;
    private final DeliveryRequestRepository deliveries;
    private final AlertRepository alerts;
    private final AlertRecipientRepository recipients;
    private final DeliverySosHandoverService handover;
    private final Clock clock;

    @Transactional
    public void refresh(UUID jobId) {
        // Serialize against another scheduler, QR acceptance, cancellation and staff responses.
        var job = jobs.lockById(jobId).orElse(null);
        if (job == null || job.getStatus() != JobStatus.RUNNING || job.stopOutstanding()
                || job.getCancelRequestedAt() != null || job.getRobot() == null || job.getServiceRequest() == null
                || job.getServiceRequest().getRequestType() != ServiceRequestType.DELIVERY
                || job.getStartedAt() == null || !job.getStartedAt().plusSeconds(job.getWorkflow().getMaxDurationSec())
                    .isAfter(clock.instant())) return;
        var auth = job.getSelectedJobStep();
        if (auth == null || !DeliverySosHandoverService.AUTH.equals(auth.getStepCodeSnapshot())
                || auth.getStatus() != JobStepStatus.RUNNING || auth.getInterruptionRequestedAt() != null) return;
        var requestId = job.getServiceRequest().getServiceRequestId();
        var cargo = deliveries.lockById(requestId).orElse(null);
        if (cargo == null || !jobId.equals(cargo.getSosHandoverJobId()) || cargo.getSosArrivedAt() == null
                || cargo.getSosHandoverEndpoint() == null || cargo.getSosRecoveredAt() != null
                || cargo.getDeliveredAt() != null) return;

        // Closed predecessors may share a timestamp with the current invitation.
        var active = alerts.findActiveDeliverySosNotices(requestId, jobId);
        if (active.isEmpty()) return;
        var previous = active.getFirst();
        for (int i = 1; i < active.size(); i++) active.get(i).setStatus(AlertStatus.CLOSED);

        var assigned = handover.responder(cargo);
        var prior = recipients.findByAlertAlertIdOrderByCreatedAtAsc(previous.getAlertId());
        if (assigned.isPresent()) {
            var id = assigned.get().getAccountId();
            if (prior.size() == 1 && Role.STAFF.name().equals(prior.getFirst().getResolvedRoleSnapshot())
                    && id.equals(prior.getFirst().getAccount().getAccountId())) return;
        } else if (prior.stream().allMatch(r -> Role.ADMIN.name().equals(r.getResolvedRoleSnapshot()))) {
            return;
        }
        handover.publishArrival(job, previous.getJobStep(), cargo, assigned, previous.getAlertId());
        previous.setStatus(AlertStatus.CLOSED);
    }
}
