package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.scheduler.DeliverySosNoticeScheduler;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.service.impl.AlertServiceImpl;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import org.junit.jupiter.api.*;

import java.time.*;
import java.util.*;

import static com.mediassistrover.backend.entity.EmergencyIncident.SosRoutingStatus.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DeliverySosNoticeTest {
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-19T05:00:00Z"), ZoneOffset.UTC);
    private final JobRepository jobs = mock(JobRepository.class);
    private final DeliveryRequestRepository deliveries = mock(DeliveryRequestRepository.class);
    private final AlertRepository alerts = mock(AlertRepository.class);
    private final AlertRecipientRepository recipients = mock(AlertRecipientRepository.class);
    private final AccountRepository accounts = mock(AccountRepository.class);
    private final SosResponderRouting routing = mock(SosResponderRouting.class);
    private final StaffOperationalScopePolicy scope = new StaffOperationalScopePolicy(accounts, mock(ShiftRepository.class),
            jobs, alerts, recipients, mock(ServiceRequestRepository.class), mock(NavigationRequestRepository.class),
            mock(EscortRequestRepository.class), deliveries, mock(EndpointRepository.class), routing,
            mock(com.mediassistrover.backend.ai.AiProperties.class), clock);
    private final ObjectMapper json = new ObjectMapper();
    private final AlertService service = new AlertServiceImpl(alerts, recipients, accounts, mock(AuditService.class),
            json, clock, mock(RuntimeStepCompletionService.class), jobs, mock(WorkflowEventService.class),
            scope, mock(PatrolInterruptionEvents.class));
    private final DeliverySosHandoverService handover = new DeliverySosHandoverService(deliveries, jobs,
            mock(JobStepRepository.class), mock(RobotCommandOutboxRepository.class), mock(EndpointRepository.class),
            mock(EndpointGroupMemberRepository.class), routing, service, scope, json, clock);
    private final RobotLocationHistoryRepository locations = mock(RobotLocationHistoryRepository.class);
    private final DeliverySosNoticeService notices = new DeliverySosNoticeService(jobs, deliveries, alerts, recipients, handover, clock, locations);
    private final UUID id = UUID.randomUUID(), requestId = UUID.randomUUID(), roomId = UUID.randomUUID();
    private final Account staff = account(Role.STAFF), next = account(Role.STAFF), admin = account(Role.ADMIN);
    private final FacilityMap map = FacilityMap.builder().mapId(UUID.randomUUID()).build();
    private final DeliveryRequest cargo = DeliveryRequest.builder().serviceRequestId(requestId).map(map)
            .sosHandoverEndpoint(Endpoint.builder().endpointId(UUID.randomUUID()).active(true).accessible(true)
                    .room(Room.builder().roomId(roomId).build()).build())
            .sosHandoverJobId(id).sosArrivedAt(clock.instant().minusSeconds(401)).build();
    private final JobStep auth = JobStep.builder().stepCodeSnapshot("AUTH_SOS").status(JobStepStatus.RUNNING)
            .startedAt(clock.instant().minusSeconds(400)).timeoutSecSnapshot(300).build();
    private final Job job = Job.builder().jobId(id).selectedJobStep(auth).status(JobStatus.RUNNING)
            .startedAt(clock.instant().minusSeconds(600)).workflow(Workflow.builder().maxDurationSec(2400).build())
            .robot(Robot.builder().robotId(UUID.randomUUID()).build())
            .serviceRequest(ServiceRequest.builder().serviceRequestId(requestId).requestType(ServiceRequestType.DELIVERY).build())
            .build();
    private final JobStep arrival = JobStep.builder().stepCodeSnapshot("ARRIVAL_SOS")
            .jobTask(JobTask.builder().job(job).build()).build();
    private final List<Alert> sent = new ArrayList<>();

    private static Account account(Role role) {
        return Account.builder().accountId(UUID.randomUUID()).role(role).status(AccountStatus.ACTIVE).build();
    }
    private void duty(Account active) {
        when(routing.resolve(map, clock.instant(), null)).thenReturn(new SosResponderRouting.Assignment(
                active == null ? AMBIGUOUS_SHIFT : ASSIGNED, active, roomId, "SOS", "test"));
    }
    @BeforeEach void setup() {
        when(jobs.lockById(id)).thenReturn(Optional.of(job));
        when(deliveries.lockById(requestId)).thenReturn(Optional.of(cargo));
        when(accounts.findByStatusAndRoleInOrderByAccountCodeAsc(AccountStatus.ACTIVE, List.of(Role.ADMIN, Role.STAFF)))
                .thenReturn(List.of(admin, staff, next));
        when(alerts.findActiveDeliverySosNotices(requestId, id)).thenAnswer(i -> sent.stream()
                .filter(a -> a.getStatus() == AlertStatus.OPEN || a.getStatus() == AlertStatus.ACKNOWLEDGED)
                .sorted(Comparator.comparing(Alert::getCreatedAt).thenComparing(Alert::getAlertId).reversed())
                .toList());
        when(alerts.saveAndFlush(any(Alert.class))).thenAnswer(i -> {
            Alert alert = i.getArgument(0);
            // With the fixed clock, older UUIDs would sort before newer invitations.
            alert.setAlertId(new UUID(0L, Long.MAX_VALUE - sent.size()));
            sent.add(alert);
            return alert;
        });
        when(recipients.save(any(AlertRecipient.class))).thenAnswer(i -> {
            AlertRecipient recipient = i.getArgument(0);
            when(recipients.findByAlertAlertIdOrderByCreatedAtAsc(recipient.getAlert().getAlertId()))
                    .thenReturn(List.of(recipient));
            return recipient;
        });
    }
    @Test void failedReturnNotifiesOnlyCurrentDutyWithoutUnlockOrFalseArrival() {
        job.setMap(map);
        job.setStatus(JobStatus.FAILED);
        job.setStopStatus(JobStopStatus.RECOVERY_REQUIRED);
        cargo.setPickedUpAt(clock.instant().minusSeconds(30));
        cargo.setSosArrivedAt(null);
        cargo.getSosHandoverEndpoint().setMap(map);
        var move = JobStep.builder().stepCodeSnapshot("MOVE_SOS").stepTypeSnapshot("MOVE")
                .jobTask(arrival.getJobTask()).status(JobStepStatus.FAILED).errorCode("NAV_ABORTED").build();
        job.setSelectedJobStep(move);
        var pose = RobotLocationHistory.builder().frameId("map").capturedAt(clock.instant().minusSeconds(4))
                .xM(java.math.BigDecimal.ONE).yM(java.math.BigDecimal.TEN).build();
        when(locations.findFirstByRobotRobotIdAndMapMapIdAndFreshTrueOrderByCapturedAtDesc(job.getRobot().getRobotId(),
                map.getMapId())).thenReturn(Optional.of(pose));
        duty(null);
        notices.refresh(id);
        duty(staff);
        notices.refresh(id);
        notices.refresh(id);
        assertEquals(2, sent.size());
        assertEquals(AlertStatus.CLOSED, sent.getFirst().getStatus());
        assertEquals("DELIVERY_SOS_RETURN_FAILED", sent.getLast().getNotificationType());
        assertSame(move, sent.getLast().getJobStep());
        assertEquals(staff.getAccountId().toString(), sent.getLast().getRequestedRecipientsJson().get(0).asText());
        assertEquals(10, sent.getLast().getDataJson().path("last_known_position").path("y_m").asInt());
        assertTrue(handover.responder(cargo).isEmpty());
        assertNull(cargo.getSosArrivedAt());
        cargo.setSosHandoverJobId(UUID.randomUUID());
        duty(next);
        notices.refresh(id);
        assertEquals(2, sent.size());
    }
    @Test void lateCheckInAfterFirstQrWindowTransfersAnAdminNoticeExactlyOnce() {
        handover.publishArrival(job, arrival, cargo, Optional.empty(), null);
        duty(staff);
        notices.refresh(id);
        notices.refresh(id);
        assertEquals(2, sent.size());
        assertEquals(AlertStatus.CLOSED, sent.getFirst().getStatus());
        assertEquals(AlertStatus.OPEN, sent.getLast().getStatus());
        assertEquals(json.createArrayNode().add(staff.getAccountId().toString()), sent.getLast().getRequestedRecipientsJson());
        assertEquals(id.toString(), sent.getLast().getDataJson().path("job_id").asText());
        assertSame(arrival, sent.getLast().getJobStep());
        assertNull(job.getAssignedStaffAccount());
        assertEquals(JobStepStatus.RUNNING, auth.getStatus());
    }
    @Test void staffRotationAndAmbiguousDutyEachIssueOneNewInvitation() {
        handover.publishArrival(job, arrival, cargo, Optional.of(staff), null);
        for (var active : Arrays.asList(next, null, staff)) {
            duty(active);
            notices.refresh(id);
            notices.refresh(id);
        }
        assertEquals(4, sent.size());
        assertEquals(4, sent.stream().map(Alert::getOperationKey).distinct().count());
        assertEquals(1, sent.stream().filter(a -> a.getStatus()==AlertStatus.OPEN).count());
        assertEquals(admin.getAccountId().toString(), sent.get(2).getRequestedRecipientsJson().get(0).asText());
        assertEquals(staff.getAccountId().toString(), sent.getLast().getRequestedRecipientsJson().get(0).asText());
    }
    @Test void tiedTimestampsNeverReuseAClosedPredecessor() {
        handover.publishArrival(job, arrival, cargo, Optional.empty(), null);
        duty(staff);
        notices.refresh(id);
        var first = sent.getFirst();
        var current = sent.getLast();
        assertEquals(first.getCreatedAt(), current.getCreatedAt());
        assertTrue(first.getAlertId().compareTo(current.getAlertId()) > 0);
        assertEquals(AlertStatus.CLOSED, first.getStatus());
        assertFalse(current.isRequireAck());
        current.setStatus(AlertStatus.ACKNOWLEDGED);
        duty(next);
        notices.refresh(id);
        notices.refresh(id);
        assertEquals(3, sent.size());
        assertEquals(AlertStatus.CLOSED, current.getStatus());
        assertTrue(sent.getLast().getOperationKey().endsWith(":" + current.getAlertId()));
        assertEquals(next.getAccountId().toString(), sent.getLast().getRequestedRecipientsJson().get(0).asText());
    }
    @Test void noActiveAdminDoesNotRollBackArrivalOrBroadenTheAudience() {
        when(accounts.findByStatusAndRoleInOrderByAccountCodeAsc(AccountStatus.ACTIVE,List.of(Role.ADMIN,Role.STAFF)))
                .thenReturn(List.of(staff));
        handover.publishArrival(job, arrival, cargo, Optional.empty(), null);
        duty(null);
        notices.refresh(id);
        assertTrue(sent.getFirst().getRequestedRecipientsJson().isEmpty());
        assertEquals(1, sent.size());
        verify(recipients, never()).save(any());
        assertThrows(BusinessRuleException.class, () -> service.createSystemAlert("unrelated", "OTHER",
                AlertSeverity.WARNING, "test", null, null, null, arrival, null, false,
                AlertAckPolicy.ANY, null, json.createArrayNode().add("ADMIN")));
        duty(staff);
        notices.refresh(id);
        assertEquals(2, sent.size());
    }
    @Test void staleScanAfterCancellationCompletionOrUnsealingDoesNothing() {
        job.setCancelRequestedAt(clock.instant());
        notices.refresh(id);
        job.setCancelRequestedAt(null);
        job.setStopStatus(JobStopStatus.PENDING);
        notices.refresh(id);
        job.setStopStatus(null);
        auth.setStepCodeSnapshot("UNLOCK_SOS");
        notices.refresh(id);
        auth.setStepCodeSnapshot("AUTH_SOS");
        auth.setStatus(JobStepStatus.SUCCEEDED);
        notices.refresh(id);
        auth.setStatus(JobStepStatus.RUNNING);
        cargo.setSosRecoveredAt(clock.instant());
        notices.refresh(id);
        cargo.setSosRecoveredAt(null);
        cargo.setSosHandoverJobId(UUID.randomUUID());
        notices.refresh(id);
        cargo.setSosHandoverJobId(id);
        job.setStartedAt(clock.instant().minusSeconds(2400));
        notices.refresh(id);
        verifyNoInteractions(alerts, recipients, routing);
    }
    @Test void accessToJobIsNotAccessToTheNewInvitation() {
        job.setAssignedStaffAccount(staff);
        handover.publishArrival(job, arrival, cargo, Optional.of(next), null);
        when(accounts.findById(staff.getAccountId())).thenReturn(Optional.of(staff));
        when(accounts.findById(next.getAccountId())).thenReturn(Optional.of(next));
        var alert = sent.getFirst();
        when(recipients.existsByAlertAlertIdAndAccountAccountId(alert.getAlertId(),next.getAccountId())).thenReturn(true);
        assertFalse(scope.canAccessAlert(alert,AccountPrincipal.fromAccount(staff)));
        assertTrue(scope.canAccessAlert(alert,AccountPrincipal.fromAccount(next)));
        alert.setStatus(AlertStatus.CLOSED);
        assertFalse(scope.canAccessAlert(alert,AccountPrincipal.fromAccount(next)));
    }
    @Test void oneJobFailureDoesNotStopProcessingOtherRobots() {
        var failed = UUID.randomUUID();
        var delegate = mock(DeliverySosNoticeService.class);
        when(deliveries.findAwaitingSosJobIds()).thenReturn(List.of(failed, id));
        doThrow(new IllegalStateException("transient")).when(delegate).refresh(failed);
        new DeliverySosNoticeScheduler(deliveries, delegate).run();
        verify(delegate).refresh(id);
    }
}
