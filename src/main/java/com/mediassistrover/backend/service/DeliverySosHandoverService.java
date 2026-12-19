package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.entity.EmergencyIncident.SosRoutingStatus;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.exception.ResourceNotFoundException;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.*;

@Service @RequiredArgsConstructor
public class DeliverySosHandoverService {
    public record CargoChanged(UUID jobId) { }
    public static final String RETURN_FAILED = "DELIVERY_SOS_RETURN_FAILED";
    public static final String KEY = "DELIVERY_SOS_HANDOVER";
    public static final String PREPARE = "PREPARE_SOS";
    public static final String ARRIVAL = "ARRIVAL_SOS";
    public static final String MOVE = "MOVE_SOS";
    public static final String AUTH = "AUTH_SOS";
    public static final String ARRIVAL_TEXT = "Robot đã tới phòng SOS. Mời nhân viên trực kiểm tra robot và xác nhận mở ngăn trên ứng dụng để nhận hàng.";
    private final DeliveryRequestRepository deliveries;
    private final JobRepository jobs;
    private final JobStepRepository steps;
    private final RobotCommandOutboxRepository commands;
    private final EndpointRepository endpoints;
    private final EndpointGroupMemberRepository members;
    private final SosResponderRouting routing;
    private final AlertService alerts;
    private final StaffOperationalScopePolicy scope;
    private final ObjectMapper json;
    private final Clock clock;

    public record View(UUID jobId, UUID deliveryRequestId, UUID robotId, UUID endpointId, String endpointName,
                       String status, String jobStatus, UUID currentJobStepId, String currentStepCode,
                       boolean canRequestQr, boolean canConfirmOpen, Instant currentStepExpiresAt, Instant arrivedAt, Instant recoveredAt,
                       UUID recoveredByAccountId, String errorCode, boolean canDecline,
                       List<Milestone> history) { }

    public record Milestone(String kind, Instant at, String actor, String location, String reason) { }

    private List<Milestone> history(Job job, DeliveryRequest d, boolean bound) {
        var result = new ArrayList<Milestone>();
        if (d.getPickedUpAt() != null)
            result.add(new Milestone("PICKED_UP", d.getPickedUpAt(), name(d.getSenderAccount()),
                    endpointName(d.getPickupEndpoint()), null));
        var auth = steps.findFirstByJobTaskJobJobIdAndStepCodeSnapshotAndSelectedAtIsNotNullOrderByExecutionSequenceNoDesc(
                job.getJobId(), "AUTH_RECEIVER").orElse(null);
        String destination = endpointName(d.getResolvedDeliveryEndpoint() != null ? d.getResolvedDeliveryEndpoint() : d.getDeliveryEndpoint());
        if (auth != null && DeliveryReceiverDecision.isDeclined(auth) && auth.getErrorDetailsJson() != null) {
            var details = auth.getErrorDetailsJson();
            result.add(new Milestone("RECEIVER_DECLINED", auth.getEndedAt(), details.path("actorName").asText(),
                    destination, details.path("reason").asText()));
        } else if (auth != null && auth.getStatus() == JobStepStatus.TIMED_OUT)
            result.add(new Milestone("RECEIVER_TIMEOUT", auth.getEndedAt(), null, destination, null));
        if (d.getDeliveredAt() != null)
            result.add(new Milestone("DELIVERED", d.getDeliveredAt(), name(d.getReceiverAccount()), destination, null));
        if (bound && d.getSosArrivedAt() != null)
            result.add(new Milestone("SOS_ARRIVED", d.getSosArrivedAt(), null, endpointName(d.getSosHandoverEndpoint()), null));
        if (bound && d.getSosRecoveredAt() != null)
            result.add(new Milestone("SOS_RECOVERED", d.getSosRecoveredAt(), name(d.getSosRecoveredBy()),
                    endpointName(d.getSosHandoverEndpoint()), null));
        JobStep last = job.getSelectedJobStep();
        if (last != null && last.getEndedAt() != null && (last.getStatus() == JobStepStatus.FAILED
                || last.getStatus() == JobStepStatus.TIMED_OUT) && !DeliveryReceiverDecision.isDeclined(last)
                && !("AUTH_RECEIVER".equals(last.getStepCodeSnapshot()) && last.getStatus() == JobStepStatus.TIMED_OUT)
                && (job.getStatus() == JobStatus.RECOVERY_REQUIRED || job.getStatus() == JobStatus.FAILED)
                && d.getSosRecoveredAt() == null) {
            String kind = last.getStatus() == JobStepStatus.TIMED_OUT ? "STEP_TIMEOUT" : "STEP_FAILED";
            result.add(new Milestone(kind, last.getEndedAt(), null, null,
                    last.getStepCodeSnapshot() + (last.getErrorCode() == null ? "" : " · " + last.getErrorCode())));
        }
        if (job.getReconciledAt() != null && job.getContextJson() != null
                && job.getContextJson().path("delivery_recovery").path("cargo_removed").asBoolean())
            result.add(new Milestone("MANUALLY_RECOVERED", job.getReconciledAt(), name(job.getReconciledByAccount()), null, null));
        return List.copyOf(result);
    }

    private static String name(Account account) { return account == null ? null : account.getFullName(); }
    private static String endpointName(Endpoint endpoint) { return endpoint == null ? null : endpoint.getEndpointName(); }

    @Transactional(readOnly = true)
    public View view(UUID id, AccountPrincipal principal) {
        Job job = jobs.findById(id).orElseThrow(() -> new ResourceNotFoundException("Job not found"));
        Account actor = scope.requireCurrentStaffOrAdmin(principal);
        DeliveryRequest delivery = delivery(job);
        boolean bound = job.getJobId().equals(delivery.getSosHandoverJobId());
        if (!scope.canAccessJob(job, principal) && (!bound ||
                (delivery.getSosArrivedAt() == null && !recoverable(job, delivery))
                || dutyResponder(delivery).filter(a -> a.getAccountId().equals(actor.getAccountId())).isEmpty()))
            throw new AccessDeniedException("Delivery handover is outside your scope");
        var endpoint = delivery.getSosHandoverEndpoint();
        JobStep current = job.getSelectedJobStep();
        String code = current == null ? null : current.getStepCodeSnapshot();
        boolean preparing = PREPARE.equals(code);
        boolean manual = job.getReconciledAt() != null && job.getContextJson() != null
                && job.getContextJson().path("delivery_recovery").path("cargo_removed").asBoolean();
        String status = manual ? "MANUALLY_RECOVERED" : delivery.getSosRecoveredAt() != null && bound ? "RECOVERED_AT_SOS"
                : job.getStatus() == JobStatus.RECOVERY_REQUIRED || job.stopOutstanding() ? "RECOVERY_REQUIRED"
                : job.getStatus() == JobStatus.CANCELLED ? "CANCELLED"
                : !bound && !preparing ? "NOT_STARTED" : delivery.getSosArrivedAt() != null ? "AWAITING_SOS_HANDOVER"
                : "WAIT_LOCALIZATION".equals(job.getErrorCode()) ? "WAITING_FOR_LOCALIZATION" : "RETURNING_TO_SOS";
        Instant expiry = current != null && current.getStatus() == JobStepStatus.RUNNING && current.getStartedAt() != null
                ? current.getStartedAt().plusSeconds(current.getTimeoutSecSnapshot()) : null;
        if (expiry != null && job.getStartedAt() != null && job.getWorkflow() != null) {
            Instant deadline = job.getStartedAt().plusSeconds(job.getWorkflow().getMaxDurationSec());
            if (deadline.isBefore(expiry)) expiry = deadline;
        }
        boolean canConfirm = actor.getRole() == Role.STAFF && DeliverySosWaitWindow.eligible(job, current, delivery)
                && job.getStartedAt().plusSeconds(job.getWorkflow().getMaxDurationSec()).isAfter(clock.instant())
                && responder(delivery).filter(a -> a.getAccountId().equals(actor.getAccountId())).isPresent();
        return new View(id, delivery.getServiceRequestId(), job.getRobot() == null ? null : job.getRobot().getRobotId(),
                bound && endpoint != null ? endpoint.getEndpointId() : null, bound && endpoint != null ? endpoint.getEndpointName() : null,
                status, job.getStatus().name(), current == null ? null : current.getJobStepId(), code, false, canConfirm, expiry,
                bound ? delivery.getSosArrivedAt() : null, bound ? delivery.getSosRecoveredAt() : null,
                bound && delivery.getSosRecoveredBy() != null ? delivery.getSosRecoveredBy().getAccountId() : null,
                current != null && current.getErrorCode() != null ? current.getErrorCode() : job.getErrorCode(),
                actor.getRole() == Role.STAFF && delivery.getExpectedReceiverAccount() != null
                        && actor.getAccountId().equals(delivery.getExpectedReceiverAccount().getAccountId())
                        && delivery.getPickedUpAt() != null && delivery.getPickupCompartmentConfirmedAt() != null
                        && delivery.getDeliveredAt() == null && DeliveryReceiverDecision.available(job, current, clock.instant()), history(job, delivery, bound));
    }

    public DeliveryRequest delivery(Job job) {
        if (job.getServiceRequest() == null || job.getServiceRequest().getRequestType() != ServiceRequestType.DELIVERY)
            throw new BusinessRuleException("SOS handover requires a delivery Job");
        return deliveries.findById(job.getServiceRequest().getServiceRequestId())
                .orElseThrow(() -> new ResourceNotFoundException("Delivery not found"));
    }

    public Optional<Account> responder(DeliveryRequest delivery) {
        if (delivery.getSosArrivedAt() == null) return Optional.empty();
        return dutyResponder(delivery);
    }

    /** The on-duty staff may retrieve stranded cargo. Only a proven arrival can grant an unlock. */
    @Transactional(readOnly = true)
    public boolean canRecoverCargo(Job job, AccountPrincipal actor) {
        if (actor == null || actor.role() != Role.STAFF || !heldDelivery(job)) return false;
        Account current = scope.requireCurrentStaffOrAdmin(actor);
        return deliveries.findById(job.getServiceRequest().getServiceRequestId())
                .filter(d -> recoverable(job, d))
                .flatMap(this::dutyResponder)
                .filter(a -> current.getAccountId().equals(a.getAccountId())).isPresent();
    }

    static boolean heldDelivery(Job job) {
        return job != null && job.getServiceRequest() != null
                && job.getServiceRequest().getRequestType() == ServiceRequestType.DELIVERY
                && (job.getStatus() == JobStatus.RECOVERY_REQUIRED || job.stopOutstanding()
                    && (job.getStatus() == JobStatus.FAILED || job.getStatus() == JobStatus.CANCELLED));
    }

    static boolean recoverable(Job job, DeliveryRequest d) {
        if (!heldDelivery(job) || job.getRobot() == null || job.getMap() == null || job.getMap().getMapId() == null
                || job.getJobId() == null || !job.getJobId().equals(d.getSosHandoverJobId())
                || !d.getServiceRequestId().equals(job.getServiceRequest().getServiceRequestId())
                || d.getMap() == null || !job.getMap().getMapId().equals(d.getMap().getMapId())
                || d.getPickedUpAt() == null || d.getSosRecoveredAt() != null || d.getDeliveredAt() != null
                || d.getSosHandoverEndpoint() == null || d.getSosHandoverEndpoint().getMap() == null
                || !job.getMap().getMapId().equals(d.getSosHandoverEndpoint().getMap().getMapId())) return false;
        var step = job.getSelectedJobStep();
        return d.getSosArrivedAt() != null || step != null && MOVE.equals(step.getStepCodeSnapshot())
                && "MOVE".equals(step.getStepTypeSnapshot()) && step.getJobTask() != null
                && step.getJobTask().getJob() != null && job.getJobId().equals(step.getJobTask().getJob().getJobId());
    }

    Optional<Account> dutyResponder(DeliveryRequest delivery) {
        var endpoint = delivery.getSosHandoverEndpoint();
        if (endpoint == null || endpoint.getRoom() == null || delivery.getSosRecoveredAt() != null
                || !endpoint.isActive() || !endpoint.isAccessible()) return Optional.empty();
        var current = routing.resolve(delivery.getMap(), clock.instant(), null);
        return endpoint.getRoom().getRoomId().equals(current.roomId()) ? Optional.ofNullable(current.responder()) : Optional.empty();
    }

    public Account requireResponder(Job job, DeliveryRequest delivery) {
        if (!job.getJobId().equals(delivery.getSosHandoverJobId()) || job.getStatus() != JobStatus.RUNNING || job.getCancelRequestedAt() != null)
            throw new BusinessRuleException("DELIVERY_SOS_HANDOVER_NOT_ACTIVE");
        return responder(delivery).orElseThrow(() -> new BusinessRuleException("DELIVERY_SOS_RESPONDER_UNAVAILABLE"));
    }

    @Transactional
    public ObjectNode execute(JobStep step) {
        Job job = step.getJobTask().getJob();
        DeliveryRequest delivery = deliveries.lockById(delivery(job).getServiceRequestId()).orElseThrow();
        if (PREPARE.equals(step.getStepCodeSnapshot())) prepare(job, step, delivery);
        else if (ARRIVAL.equals(step.getStepCodeSnapshot())) arrive(job, step, delivery);
        else throw new BusinessRuleException("Unexpected SOS handover step");
        return json.createObjectNode().put("endpoint_id", delivery.getSosHandoverEndpoint().getEndpointId().toString());
    }

    private void prepare(Job job, JobStep step, DeliveryRequest d) {
        var history = steps.findByJobId(job.getJobId()).stream()
                .filter(p -> p.getSelectedAt() != null && p.getExecutionSequenceNo() < step.getExecutionSequenceNo()).toList();
        boolean receiverUnavailable = history.stream().anyMatch(p -> "AUTH_RECEIVER".equals(p.getStepCodeSnapshot())
                && p.getStep().getStepType() == StepType.AUTHENTICATE
                && (p.getStatus() == JobStepStatus.TIMED_OUT || DeliveryReceiverDecision.isDeclined(p)));
        boolean sealedPickup = history.stream().anyMatch(p -> "VERIFY_SENDER".equals(p.getStepCodeSnapshot())
                && p.getStatus() == JobStepStatus.SUCCEEDED && p.getResultJson() != null && p.getResultJson().path("locked").asBoolean());
        boolean receiverUnlock = commands.findByJobIdOrderByCreatedAt(job.getJobId()).stream()
                .anyMatch(c -> c.getSendAttempts() > 0 && c.getPayloadJson() != null
                        && "UNLOCK_RECEIVER".equals(c.getPayloadJson().path("step").path("stepCode").asText()));
        if (!receiverUnavailable || !sealedPickup || receiverUnlock || job.stopOutstanding() || job.getCancelRequestedAt() != null
                || job.getMap() == null || !d.getMap().getMapId().equals(job.getMap().getMapId())
                || d.getPickedUpAt() == null || d.getPickupCompartmentConfirmedAt() == null
                || d.getDeliveredAt() != null || d.getSosHandoverJobId() != null)
            throw new BusinessRuleException("DELIVERY_SOS_REQUIRES_SEALED_CARGO_AND_EXPIRED_RECEIVER_AUTH");
        var assignment = routing.resolve(job.getMap(), clock.instant(), null);
        if (assignment.roomId() == null || assignment.status() == SosRoutingStatus.ROOM_UNAVAILABLE)
            throw new BusinessRuleException("DELIVERY_SOS_ENDPOINT_UNAVAILABLE");
        var candidates = endpoints.findByRoomRoomIdOrderByEndpointCodeAsc(assignment.roomId()).stream()
                .filter(e -> e.getRoom().isOperationalOn(job.getMap()) && job.getMap().getMapId().equals(e.getMap().getMapId())
                        && e.isActive() && e.isAccessible()).toList();
        if (candidates.isEmpty()) throw new BusinessRuleException("DELIVERY_SOS_ENDPOINT_UNAVAILABLE");
        Endpoint endpoint = candidates.size() == 1 ? candidates.getFirst() : null;
        EndpointGroup group = candidates.getFirst().getRoom().getDefaultEndpointGroup();
        if (endpoint == null && group != null && group.isActive() && job.getMap().getMapId().equals(group.getMap().getMapId()))
            endpoint = members.findByEndpointGroupEndpointGroupIdOrderBySequenceNo(group.getEndpointGroupId()).stream()
                    .filter(m -> m.isActive() && candidates.stream().anyMatch(e -> e.getEndpointId().equals(m.getEndpoint().getEndpointId())))
                    .findFirst().map(EndpointGroupMember::getEndpoint).orElse(null);
        if (endpoint == null) throw new BusinessRuleException("DELIVERY_SOS_ENDPOINT_AMBIGUOUS");
        d.setSosHandoverJobId(job.getJobId());
        d.setSosHandoverEndpoint(endpoint);
    }

    private void arrive(Job job, JobStep step, DeliveryRequest d) {
        if (!job.getJobId().equals(d.getSosHandoverJobId()) || d.getSosHandoverEndpoint() == null)
            throw new BusinessRuleException("DELIVERY_SOS_ROUTE_NOT_PREPARED");
        JobStep move = steps.findByJobId(job.getJobId()).stream()
                .filter(p -> MOVE.equals(p.getStepCodeSnapshot()) && p.getStatus() == JobStepStatus.SUCCEEDED
                        && p.getSelectedAt() != null && p.getExecutionSequenceNo() < step.getExecutionSequenceNo())
                .max(Comparator.comparingLong(JobStep::getExecutionSequenceNo)).orElseThrow(() -> new BusinessRuleException("DELIVERY_SOS_ARRIVAL_UNCONFIRMED"));
        var command = commands.findByJobStepId(move.getJobStepId()).orElseThrow(() -> new BusinessRuleException("DELIVERY_SOS_ARRIVAL_UNCONFIRMED"));
        if (move.getInterruptionReason()!=null || command.getInterruptionReason()!=null
                || !"COMPLETED".equals(command.getState()) || !Boolean.TRUE.equals(command.getPhysicalStopConfirmed())
                || command.getSendAttempts()<1 || !job.getJobId().equals(command.getJobId())
                || !job.getRobot().getRobotId().equals(command.getRobotId())
                || !move.getOperationKey().equals(command.getOperationKey())
                || move.getResultJson() == null || !move.getResultJson().path("reached").asBoolean()
                || !d.getSosHandoverEndpoint().getEndpointId().toString().equals(move.getResolvedInputsJson().path("endpoint_id").asText()))
            throw new BusinessRuleException("DELIVERY_SOS_ARRIVAL_UNCONFIRMED");
        if (d.getSosArrivedAt() != null) return;
        d.setSosArrivedAt(clock.instant());
        publishArrival(job, step, d, responder(d), null);
    }

    public static final String NOTICE = "DELIVERY_SOS_HANDOVER_ARRIVED";

    void publishReturnFailure(Job job, DeliveryRequest d, Optional<Account> assigned, UUID previousAlert,
                              Optional<RobotLocationHistory> lastPose) {
        String key = "DELIVERY:" + job.getJobId() + ":RETURN_FAILED" + (previousAlert == null ? "" : ":" + previousAlert);
        var recipients = json.createArrayNode().add(assigned.map(a -> a.getAccountId().toString()).orElse(Role.ADMIN.name()));
        var move = job.getSelectedJobStep();
        var data = json.createObjectNode().put("job_id", job.getJobId().toString())
                .put("delivery_request_id", d.getServiceRequestId().toString())
                .put("robot_id", job.getRobot().getRobotId().toString())
                .put("map_id", job.getMap().getMapId().toString())
                .put("endpoint_id", d.getSosHandoverEndpoint().getEndpointId().toString())
                .put("error_code", move.getErrorCode());
        lastPose.filter(p -> "map".equals(p.getFrameId()) && p.getCapturedAt() != null
                        && p.getXM() != null && p.getYM() != null && !p.getCapturedAt().isAfter(clock.instant())
                        && job.getStartedAt() != null && !p.getCapturedAt().isBefore(job.getStartedAt()))
                .ifPresent(p -> data.putObject("last_known_position").put("x_m", p.getXM()).put("y_m", p.getYM())
                        .put("captured_at", p.getCapturedAt().toString()));
        alerts.createSystemAlert(key, RETURN_FAILED, AlertSeverity.WARNING,
                "Robot chưa về tới phòng SOS. Cần kiểm tra hàng tại robot sau khi xác nhận robot đã dừng.",
                data, null, job.getServiceRequest(), move, null, false, AlertAckPolicy.ANY, null, recipients);
    }

    void publishArrival(Job job, JobStep arrival, DeliveryRequest d, Optional<Account> assigned, UUID previousAlert) {
        // The predecessor makes a rotation A -> B -> A a new notice. Replaying
        // the same rotation keeps the same unique operation key.
        String key = "DELIVERY:" + job.getJobId() + ":SOS_ARRIVED";
        if (previousAlert != null) key += ":" + previousAlert;
        var recipients = json.createArrayNode();
        assigned.ifPresentOrElse(a -> recipients.add(a.getAccountId().toString()),
                () -> recipients.add(Role.ADMIN.name()));
        var data = json.createObjectNode().put("job_id", job.getJobId().toString())
                .put("delivery_request_id", d.getServiceRequestId().toString()).put("robot_id", job.getRobot().getRobotId().toString())
                .put("endpoint_id", d.getSosHandoverEndpoint().getEndpointId().toString());
        alerts.createSystemAlert(key, NOTICE, AlertSeverity.WARNING,
                assigned.isPresent() ? "Robot đã mang hàng về phòng SOS. Mời nhân viên tiếp nhận."
                        : "Robot đã mang hàng về phòng SOS. Cần phân công nhân viên tiếp nhận.",
                data, null, job.getServiceRequest(), arrival, null, false, AlertAckPolicy.ANY, null, recipients);
    }
}
