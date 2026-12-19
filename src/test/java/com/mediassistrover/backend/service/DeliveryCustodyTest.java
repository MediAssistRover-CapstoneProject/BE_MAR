package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.repository.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.security.access.AccessDeniedException;

import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Feed simulated Pi command receipts and actual staff responses through the business milestone service. */
class DeliveryCustodyTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Instant now = Instant.parse("2026-12-13T02:00:00Z");
    private final DeliveryRequestRepository deliveries = mock(DeliveryRequestRepository.class);
    private final RobotOperationAuthorizationRepository bindings = mock(RobotOperationAuthorizationRepository.class);
    private final JobStepRepository steps = mock(JobStepRepository.class);
    private final RobotCommandOutboxRepository commands = mock(RobotCommandOutboxRepository.class);
    private final AlertRepository alerts = mock(AlertRepository.class);
    private final DeliveryHandoverService service = new DeliveryHandoverService(deliveries, bindings, steps, commands,
            alerts, Clock.fixed(now, ZoneOffset.UTC));
    private final Account staff = Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).build();
    private final Robot robot = Robot.builder().robotId(UUID.randomUUID()).build();
    private final ServiceRequest request = ServiceRequest.builder().serviceRequestId(UUID.randomUUID())
            .requestType(ServiceRequestType.DELIVERY).build();
    private final DeliveryRequest delivery = DeliveryRequest.builder().serviceRequest(request).build();
    private final Job job = Job.builder().jobId(UUID.randomUUID()).schemaVersion(3).beOrchestrated(true).robot(robot)
            .serviceRequest(request).status(JobStatus.RUNNING).build();
    private final JobTask task = JobTask.builder().job(job).build();
    private final List<JobStep> visits = new ArrayList<>();
    private String stage;

    DeliveryCustodyTest() {
        when(deliveries.lockById(request.getServiceRequestId())).thenReturn(Optional.of(delivery));
        when(steps.findByJobId(job.getJobId())).thenReturn(visits);
    }

    private JobStep visit(StepType type, String code, ObjectNode inputs, ObjectNode result) {
        var step = JobStep.builder().jobStepId(UUID.randomUUID()).jobTask(task).step(Step.builder().stepType(type).build())
                .status(JobStepStatus.SUCCEEDED).selectedAt(now).startedAt(now).executionSequenceNo(visits.size()+1L)
                .stepCodeSnapshot(code + "_" + stage).operationKey(UUID.randomUUID().toString())
                .resolvedInputsJson(inputs).resultJson(result).build();
        visits.add(step);
        return step;
    }

    private RobotCommandOutbox receipt(JobStep step) {
        var payload = json.createObjectNode();
        payload.putObject("step").set("params", step.getResolvedInputsJson().deepCopy());
        var command = RobotCommandOutbox.builder().jobId(job.getJobId()).robotId(robot.getRobotId())
                .jobStepId(step.getJobStepId()).operationKey(step.getOperationKey()).state("COMPLETED")
                .physicalStopConfirmed(true).expiresAt(now.plusSeconds(10)).sendAttempts(1).payloadJson(payload).build();
        when(commands.findByJobStepId(step.getJobStepId())).thenReturn(Optional.of(command));
        return command;
    }

    private ObjectNode params(String action) {
        return json.createObjectNode().put("action", action).put("compartment_id","CART_MAIN");
    }

    private void open(AuthVerificationPurpose purpose) {
        stage = purpose.name().substring("DELIVERY_".length());
        if (!stage.equals("SENDER")) delivery.setPickedUpAt(now.minusSeconds(120));
        if (stage.equals("SOS")) {
            delivery.setSosHandoverJobId(job.getJobId());
            delivery.setSosArrivedAt(now.minusSeconds(45));
        }
        var verification = AuthVerification.builder().purpose(purpose).actorAccount(staff).job(job).build();
        var grant = json.createObjectNode().put("mode","STAFF_VERIFIED").put("purpose",purpose.name())
                .put("valid_until",now.plusSeconds(30).toString());
        var unlock = params("UNLOCK_COMPARTMENT");
        unlock.set("authorization",grant);
        var opened = params("UNLOCK_COMPARTMENT").put("published",true).put("commanded_state","UNLOCK")
                .put("authorization_mode","STAFF_VERIFIED");
        var step = visit(StepType.CONTROL_HARDWARE,"UNLOCK",unlock,opened);
        receipt(step);
        when(bindings.findByVerificationJobJobId(job.getJobId())).thenReturn(List.of(RobotOperationAuthorization.builder()
                .jobStep(step).verification(verification).authorizationJson(grant).robot(robot)
                .operationKey(step.getOperationKey()).build()));
    }

    private JobStep confirmation(String code, String prompt, String field) {
        return visit(StepType.INTERACT,code,json.createObjectNode().put("prompt_key",prompt),
                json.createObjectNode().put(field,true));
    }

    @ParameterizedTest @EnumSource(AuthVerificationPurpose.class)
    void onlyPositiveDoorAndLockProofAfterCargoCanCommitTheCorrectMilestone(AuthVerificationPurpose purpose) {
        open(purpose);
        var invitation = Alert.builder().status(AlertStatus.OPEN).build();
        if (purpose == AuthVerificationPurpose.DELIVERY_SOS) {
            when(alerts.findActiveDeliverySosNotices(request.getServiceRequestId(), job.getJobId()))
                    .thenReturn(List.of(invitation));
        }
        var payload = visit(StepType.HANDLE_PAYLOAD, "PAYLOAD", params(stage.equals("SENDER") ? "LOAD" : "UNLOAD"),
                json.createObjectNode().put("confirmed",true).put("compartment_id","CART_MAIN"));
        service.record(payload,payload.getResultJson(),staff,"PAYLOAD_CONFIRMED");
        var door = confirmation("CLOSE","CONFIRM_COMPARTMENT_CLOSED","closed");
        service.record(door,door.getResultJson(),staff,"DOOR_CLOSED");
        var lock = visit(StepType.CONTROL_HARDWARE,"LOCK",params("LOCK_COMPARTMENT"),
                params("LOCK_COMPARTMENT").put("published",true).put("commanded_state","LOCK")
                        .put("authorization_mode","DEVICE_COMMAND"));
        var receipt = receipt(lock);
        var check = confirmation("VERIFY","VERIFY_COMPARTMENT_LOCKED","locked");
        receipt.setPhysicalStopConfirmed(false);
        assertThrows(BusinessRuleException.class, () -> service.record(check,check.getResultJson(),staff,"LOCK_CHECKED"));
        receipt.setPhysicalStopConfirmed(true);
        service.record(check,json.createObjectNode().put("locked",false),staff,"LOCK_CHECKED");
        assertNull(delivery.getSosRecoveredAt());
        assertNull(delivery.getDeliveredAt());
        assertNull(delivery.getPickupCompartmentConfirmedAt());
        verifyNoInteractions(alerts);
        assertEquals(AlertStatus.OPEN, invitation.getStatus());
        service.record(check,check.getResultJson(),staff,"LOCK_CHECKED");
        assertEquals(stage.equals("SENDER") ? now : null, delivery.getPickupCompartmentConfirmedAt());
        assertEquals(stage.equals("RECEIVER") ? now : null, delivery.getDeliveredAt());
        assertEquals(stage.equals("SOS") ? now : null, delivery.getSosRecoveredAt());
        assertEquals(stage.equals("SOS") ? staff : null, delivery.getSosRecoveredBy());
        if (purpose == AuthVerificationPurpose.DELIVERY_SOS) {
            verify(alerts).findActiveDeliverySosNotices(request.getServiceRequestId(), job.getJobId());
            assertEquals(AlertStatus.CLOSED, invitation.getStatus());
        } else {
            verifyNoInteractions(alerts);
        }
    }

    @Test void otherStaffCannotClaimSosCargo() {
        open(AuthVerificationPurpose.DELIVERY_SOS);
        var other = Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).build();
        var payload = visit(StepType.HANDLE_PAYLOAD,"PAYLOAD",params("UNLOAD"),
                json.createObjectNode().put("confirmed",true).put("compartment_id","CART_MAIN"));
        assertThrows(AccessDeniedException.class, () -> service.record(payload,payload.getResultJson(),other,"PAYLOAD_CONFIRMED"));
        assertNull(delivery.getSosRecoveredAt());
    }
}
