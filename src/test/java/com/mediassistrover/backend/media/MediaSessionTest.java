package com.mediassistrover.backend.media;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.*;
import com.mediassistrover.backend.service.OrchestrationWorkService;
import com.mediassistrover.backend.service.RuntimeSettingService;
import com.mediassistrover.backend.service.SosResponderRouting;
import com.mediassistrover.backend.service.AuditService;
import com.mediassistrover.backend.service.RuntimeStepCompletionService;
import com.mediassistrover.backend.service.WorkflowEventService;
import com.mediassistrover.backend.service.impl.AlertServiceImpl;
import jakarta.persistence.EntityManager;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.data.domain.PageRequest;
import com.mediassistrover.backend.validation.*;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.security.access.AccessDeniedException;
import javax.crypto.spec.SecretKeySpec;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MediaSessionTest {
    @Test void mediaControllerDoesNotConflictWithExistingFileUploadController() {
        try(var context=new AnnotationConfigApplicationContext()) {
            context.scan("com.mediassistrover.backend.media", "com.mediassistrover.backend.controller.media");
            assertTrue(context.containsBeanDefinition("robotMediaSessionController"));
            assertTrue(context.containsBeanDefinition("mediaController"));
        }
    }

    final Instant instant=Instant.now();
    final Clock clock=Clock.fixed(instant,ZoneOffset.UTC);
    final MediaProperties properties=new MediaProperties();
    final LiveKitGateway gateway=mock(LiveKitGateway.class);
    final MediaSessionRepository sessions=mock(MediaSessionRepository.class);
    final RobotRepository robots=mock(RobotRepository.class);
    final EmergencyIncidentRepository incidents=mock(EmergencyIncidentRepository.class);
    final StaffOperationalScopePolicy staff=mock(StaffOperationalScopePolicy.class);
    final DeviceResourceScopePolicy device=mock(DeviceResourceScopePolicy.class);
    final JobRepository jobs=mock(JobRepository.class);
    final OrchestrationWorkService wakeups=mock(OrchestrationWorkService.class);
    final MediaEvents events=mock(MediaEvents.class);
    final com.mediassistrover.backend.service.PatrolInterruptionEvents interruptions=mock(com.mediassistrover.backend.service.PatrolInterruptionEvents.class);
    final MediaSessionService service=new MediaSessionService(properties,gateway,sessions,robots,incidents,staff,device,jobs,wakeups,events,clock,interruptions);

    MediaSession session() {
        var s=new MediaSession();s.setSessionId(UUID.randomUUID());
        s.setRobot(Robot.builder().robotId(UUID.randomUUID()).build());s.setActiveRobotId(s.getRobot().getRobotId());
        s.setStaff(Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).build());
        s.setState(MediaSession.State.ACTIVE);s.setMode(MediaSession.Mode.ASSIST);s.setCreatedAt(instant);
        s.setAcceptedAt(instant);s.setExpiresAt(instant.plusSeconds(300));
        when(sessions.lockById(s.getSessionId())).thenReturn(Optional.of(s));return s;
    }
    AccountPrincipal actor(Account account) {
        var p=AccountPrincipal.fromAccount(account);
        when(staff.requireCurrentStaffOrAdmin(p)).thenReturn(account);return p;
    }
    DevicePrincipal device(Robot robot) {
        var p=new DevicePrincipal(robot.getRobotId(),"MAR",1,"device",instant.plusSeconds(600));
        when(device.requireCurrentDevice(p)).thenReturn(robot);return p;
    }
    @Test void staffCanStartMonitorWithoutIncidentAndJoinCamera() {
        var robot = Robot.builder().robotId(UUID.randomUUID()).build();
        var account = Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).build();
        var principal = actor(account);
        when(robots.findByIdForUpdate(robot.getRobotId())).thenReturn(Optional.of(robot));
        when(events.isListening(robot.getRobotId())).thenReturn(true);
        doAnswer(call -> {
            MediaSession created = call.getArgument(0);
            created.setSessionId(UUID.randomUUID());
            when(sessions.lockById(created.getSessionId())).thenReturn(Optional.of(created));
            return created;
        }).when(sessions).saveAndFlush(any());
        var created = service.create(robot.getRobotId(), null, MediaSession.Mode.MONITOR, principal);
        assertEquals(account.getAccountId(), created.staffAccountId());
        assertNull(created.incidentId());
        service.staffToken(created.sessionId(), principal);
        verify(gateway).join(any(), eq("staff-" + account.getAccountId()), eq(false));
    }

    @Test void staffAssistStillRequiresIncident() {
        var robot = Robot.builder().robotId(UUID.randomUUID()).build();
        var principal = actor(Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).build());
        when(robots.findByIdForUpdate(robot.getRobotId())).thenReturn(Optional.of(robot));
        assertThrows(AccessDeniedException.class,
                () -> service.create(robot.getRobotId(), null, MediaSession.Mode.ASSIST, principal));
        verify(sessions, never()).saveAndFlush(any());
    }

    @Test void manualMonitorSharesOnePublicationWithoutReassigningOwner() {
        var s=session();s.setMode(MediaSession.Mode.MONITOR);s.setDeviceSeenAt(instant);
        var owner=s.getStaff();
        var second=actor(Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).build());
        var browser=UUID.randomUUID();
        var result=service.observerToken(s.getSessionId(),browser,second);
        assertEquals("viewer-"+second.accountId()+"-"+browser,result.identity());
        assertEquals(owner,s.getStaff());
        assertEquals(s.getSessionId(),result.session().sessionId());
        verify(gateway).join(s,result.identity(),false);
        verify(interruptions,never()).hold(any(),any(),any());
    }

    @Test void monitorBrowsersHaveIndependentIdentitiesAndAssistRemainsExclusive() {
        var s=session();s.setMode(MediaSession.Mode.MONITOR);s.setDeviceSeenAt(instant);var principal=actor(s.getStaff());
        var first=service.observerToken(s.getSessionId(),UUID.randomUUID(),principal);
        var second=service.observerToken(s.getSessionId(),UUID.randomUUID(),principal);
        assertNotEquals(first.identity(),second.identity());
        s.setMode(MediaSession.Mode.ASSIST);
        var error=assertThrows(BusinessRuleException.class,
                ()->service.observerToken(s.getSessionId(),UUID.randomUUID(),principal));
        assertEquals("MEDIA_OBSERVERS_REQUIRE_MONITOR",error.getMessage());
    }

    @Test void monitorObserversKeepDesignatedSosScope() {
        var s=session();s.setMode(MediaSession.Mode.MONITOR);s.setDeviceSeenAt(instant);
        var incident=EmergencyIncident.builder().incidentType("AI_SUSPECTED_FALL")
                .status(EmergencyIncidentStatus.OPEN).sosResponder(s.getStaff())
                .sosRoutingStatus(EmergencyIncident.SosRoutingStatus.ASSIGNED).build();
        s.setIncident(incident);
        var other=actor(Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).build());
        assertThrows(AccessDeniedException.class,
                ()->service.observerToken(s.getSessionId(),UUID.randomUUID(),other));
        assertNotNull(service.observerToken(s.getSessionId(),UUID.randomUUID(),actor(s.getStaff())));
    }

    @Test void monitorObserversWaitForFreshActiveRobotBeforeReceivingTokens() {
        var s=session();s.setMode(MediaSession.Mode.MONITOR);var principal=actor(s.getStaff());
        for(var state:List.of(MediaSession.State.CONNECTING,MediaSession.State.RECONNECTING)) {
            s.setState(state);s.setDeviceSeenAt(instant);
            assertEquals("MEDIA_CAMERA_CONNECTING",assertThrows(BusinessRuleException.class,
                    ()->service.observerToken(s.getSessionId(),UUID.randomUUID(),principal)).getMessage());
        }
        s.setState(MediaSession.State.ACTIVE);
        for(var seen:Arrays.asList(null,instant.minusSeconds(properties.getDeviceTimeoutSec()+1L))) {
            s.setDeviceSeenAt(seen);
            assertEquals("MEDIA_CAMERA_CONNECTING",assertThrows(BusinessRuleException.class,
                    ()->service.observerToken(s.getSessionId(),UUID.randomUUID(),principal)).getMessage());
        }
        verify(gateway,never()).join(any(),any(),anyBoolean());
        s.setDeviceSeenAt(instant);
        assertNotNull(service.observerToken(s.getSessionId(),UUID.randomUUID(),principal));
    }

    @Test void anotherDeviceCannotGetRoomCredentials() {
        var s=session();var robot=Robot.builder().robotId(UUID.randomUUID()).build();var principal=device(robot);
        assertThrows(AccessDeniedException.class,()->service.deviceToken(s.getSessionId(),principal));
        verify(gateway,never()).createRoom(any());
    }
    @Test void closedSessionCannotIssueCredentials() {
        var s=session();s.setActiveRobotId(null);s.setState(MediaSession.State.ENDED);
        assertThrows(BusinessRuleException.class,()->service.deviceToken(s.getSessionId(),device(s.getRobot())));
        verify(gateway,never()).createRoom(any());
    }
    @Test void secondStaffCannotStealAcceptedSession() {
        var s=session();var incident=new EmergencyIncident();incident.setStatus(EmergencyIncidentStatus.OPEN);s.setIncident(incident);
        var second=Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).build();var actor=actor(second);
        when(staff.canAccessIncident(incident,actor)).thenReturn(true);
        assertThrows(ConflictException.class,()->service.accept(s.getSessionId(),actor));
        assertNotEquals(second.getAccountId(),s.getStaff().getAccountId());
    }
    @Test void routedSosRingsAndIssuesCredentialsOnlyForDesignatedResponder() {
        var session = session();
        var responder = session.getStaff();
        var target = actor(responder);
        var other = actor(Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).build());
        var admin = actor(Account.builder().accountId(UUID.randomUUID()).role(Role.ADMIN).build());
        var incident = EmergencyIncident.builder().robot(session.getRobot()).status(EmergencyIncidentStatus.OPEN)
                .sosRoutingStatus(EmergencyIncident.SosRoutingStatus.ASSIGNED).sosResponder(responder).build();
        session.setIncident(incident);
        session.setStaff(null);
        session.setAcceptedAt(null);
        session.setState(MediaSession.State.RINGING);
        when(sessions.findTop100ByActiveRobotIdIsNotNullOrderByCreatedAtDesc()).thenReturn(List.of(session));
        when(events.isListening(session.getRobot().getRobotId())).thenReturn(true);
        when(staff.canAccessIncident(incident, other)).thenReturn(true);

        assertTrue(service.list(other).isEmpty());
        assertEquals(session.getSessionId(), service.list(target).getFirst().sessionId());
        assertThrows(AccessDeniedException.class, () -> service.accept(session.getSessionId(), other));
        assertThrows(AccessDeniedException.class, () -> service.accept(session.getSessionId(), admin));
        assertThrows(AccessDeniedException.class, () -> service.staffToken(session.getSessionId(), target));
        assertEquals(MediaSession.State.CONNECTING, service.accept(session.getSessionId(), target).state());
        assertThrows(AccessDeniedException.class, () -> service.staffToken(session.getSessionId(), other));
        assertEquals("staff-" + responder.getAccountId(), service.staffToken(session.getSessionId(), target).identity());
    }

    @Test void ringingSosUsesOriginalRingDeadlineEvenWhenDeviceReconnects() {
        properties.setEnabled(true);
        properties.setRingTimeoutSec(27);
        var call=session();
        var incident=EmergencyIncident.builder().incidentId(UUID.randomUUID()).robot(call.getRobot())
                .incidentType(EmergencyIncident.SOS_TYPE).status(EmergencyIncidentStatus.OPEN)
                .occurredAt(instant.minusSeconds(11)).sosResponder(call.getStaff())
                .sosRoutingStatus(EmergencyIncident.SosRoutingStatus.ASSIGNED).build();
        call.setIncident(incident);
        call.setState(MediaSession.State.RINGING);
        call.setCreatedAt(instant.minusSeconds(8));
        call.setStaff(null);
        call.setAcceptedAt(null);
        when(sessions.findFirstByRobotRobotIdAndIncidentIncidentIdOrderByCreatedAtDesc(
                call.getRobot().getRobotId(),incident.getIncidentId())).thenReturn(Optional.of(call));

        var status=service.sosStatus(incident);
        assertEquals("WAITING",status.phase());
        assertEquals(call.getSessionId(),status.sessionId());
        assertEquals(MediaSession.Mode.ASSIST,status.mode());
        assertEquals(instant.plusSeconds(19),status.ringDeadline());
        assertEquals(status.ringDeadline(),service.sosStatus(incident).ringDeadline());
        assertNull(status.acknowledgedAt());
        incident.setAcknowledgedAt(instant);
        incident.setStatus(EmergencyIncidentStatus.ACKNOWLEDGED);
        var acknowledged=service.sosStatus(incident);
        assertEquals("ACKNOWLEDGED",acknowledged.phase());
        assertEquals(MediaSession.State.RINGING,acknowledged.state());
        assertEquals(status.ringDeadline(),acknowledged.ringDeadline());
        assertEquals(instant,acknowledged.acknowledgedAt());
    }

    @Test void unassignedSosCanReachItsOwnDeviceWithoutAnActiveMediaSession() {
        properties.setEnabled(true);
        var robot=Robot.builder().robotId(UUID.randomUUID()).build();
        var incident=EmergencyIncident.builder().incidentId(UUID.randomUUID()).robot(robot)
                .incidentType(EmergencyIncident.SOS_TYPE).status(EmergencyIncidentStatus.OPEN)
                .occurredAt(instant.minusSeconds(3))
                .sosRoutingStatus(EmergencyIncident.SosRoutingStatus.NO_ACTIVE_SHIFT).build();
        when(incidents.findByRobotRobotIdAndStatusInAndArchivedAtIsNull(eq(robot.getRobotId()),anyCollection()))
                .thenReturn(List.of(incident));

        var current=service.deviceCurrent(device(robot));
        assertNull(current.session());
        assertEquals("NO_RESPONDER",current.sosStatus().phase());
        assertNull(current.sosStatus().sessionId());
        assertNull(service.deviceCurrent(device(Robot.builder().robotId(UUID.randomUUID()).build())).sosStatus());
        verify(sessions,never()).saveAndFlush(any());
        verifyNoInteractions(gateway);
    }

    @Test void deviceCanRecoverAMissedRingButNotReplayAnOldTerminalPrompt() {
        properties.setEnabled(true);
        var call=session();
        var robot=call.getRobot();
        var principal=device(robot);
        var incident=EmergencyIncident.builder().incidentId(UUID.randomUUID()).robot(robot)
                .incidentType(EmergencyIncident.SOS_TYPE).status(EmergencyIncidentStatus.OPEN)
                .occurredAt(instant.minusSeconds(120)).sosResponder(call.getStaff())
                .sosRoutingStatus(EmergencyIncident.SosRoutingStatus.ASSIGNED).build();
        call.setIncident(incident);
        call.setStaff(null);
        call.setAcceptedAt(null);
        call.setActiveRobotId(null);
        call.setCreatedAt(instant.minusSeconds(120));
        call.setState(MediaSession.State.EXPIRED);
        call.setEndReason("STAFF_NOT_ANSWERED");
        call.setEndedAt(instant.minusSeconds(3));
        when(incidents.findByRobotRobotIdAndStatusInAndArchivedAtIsNull(eq(robot.getRobotId()),anyCollection()))
                .thenReturn(List.of(incident));
        when(sessions.findFirstByRobotRobotIdAndIncidentIncidentIdOrderByCreatedAtDesc(
                robot.getRobotId(),incident.getIncidentId())).thenReturn(Optional.of(call));

        var current=service.deviceCurrent(principal);
        assertNull(current.session());
        assertEquals("NO_ANSWER",current.sosStatus().phase());
        assertEquals(call.getSessionId(),current.sosStatus().sessionId());
        call.setEndedAt(instant.minusSeconds(46));
        assertNull(service.deviceCurrent(principal).sosStatus());
        assertEquals(EmergencyIncidentStatus.OPEN,incident.getStatus());
        verify(sessions,never()).saveAndFlush(any());
    }

    @Test void lateIncidentAcknowledgementAfterAnUnansweredCallHasItsOwnNoticeWindow() {
        properties.setEnabled(true);
        var call=session();
        var robot=call.getRobot();
        var principal=device(robot);
        Instant ack=instant.minusSeconds(4);
        var incident=EmergencyIncident.builder().incidentId(UUID.randomUUID()).robot(robot)
                .incidentType(EmergencyIncident.SOS_TYPE).status(EmergencyIncidentStatus.ACKNOWLEDGED)
                .occurredAt(instant.minusSeconds(170)).acknowledgedAt(ack).sosResponder(call.getStaff())
                .sosRoutingStatus(EmergencyIncident.SosRoutingStatus.ASSIGNED).build();
        var other=EmergencyIncident.builder().incidentId(UUID.randomUUID()).robot(robot)
                .incidentType(EmergencyIncident.SUSPECTED_FALL_TYPE).status(EmergencyIncidentStatus.OPEN)
                .occurredAt(instant.minusSeconds(90)).build();
        call.setIncident(incident);
        call.setStaff(null);
        call.setAcceptedAt(null);
        call.setActiveRobotId(null);
        call.setCreatedAt(instant.minusSeconds(170));
        call.setState(MediaSession.State.EXPIRED);
        call.setEndReason("STAFF_NOT_ANSWERED");
        call.setEndedAt(instant.minusSeconds(110));
        when(incidents.findByRobotRobotIdAndStatusInAndArchivedAtIsNull(eq(robot.getRobotId()),anyCollection()))
                .thenReturn(List.of(incident,other));
        when(sessions.findFirstByRobotRobotIdAndIncidentIncidentIdOrderByCreatedAtDesc(
                robot.getRobotId(),incident.getIncidentId())).thenReturn(Optional.of(call));

        var current=service.deviceCurrent(principal);
        assertNull(current.session());
        assertEquals(incident.getIncidentId(),current.sosStatus().incidentId());
        assertEquals(call.getSessionId(),current.sosStatus().sessionId());
        assertEquals("NO_ANSWER",current.sosStatus().phase());
        assertEquals(call.getEndedAt(),current.sosStatus().endedAt());
        assertEquals(ack,current.sosStatus().acknowledgedAt());
        assertNull(current.sosStatus().ringDeadline());
        verify(sessions,never()).saveAndFlush(any());
    }

    @Test void acknowledgementWithoutMediaExpiresAndDoesNotRenewWhenStatusIsRead() {
        var robot=Robot.builder().robotId(UUID.randomUUID()).build();
        var principal=device(robot);
        var incident=EmergencyIncident.builder().incidentId(UUID.randomUUID()).robot(robot)
                .incidentType(EmergencyIncident.SOS_TYPE).status(EmergencyIncidentStatus.ACKNOWLEDGED)
                .occurredAt(instant.minusSeconds(200)).acknowledgedAt(instant.minusSeconds(44))
                .sosRoutingStatus(EmergencyIncident.SosRoutingStatus.NO_ACTIVE_SHIFT).build();
        when(incidents.findByRobotRobotIdAndStatusInAndArchivedAtIsNull(eq(robot.getRobotId()),anyCollection()))
                .thenReturn(List.of(incident));

        var status=service.deviceCurrent(principal).sosStatus();
        assertEquals("ACKNOWLEDGED",status.phase());
        assertNull(status.sessionId());
        assertEquals(incident.getAcknowledgedAt(),status.acknowledgedAt());
        incident.setAcknowledgedAt(instant.minusSeconds(46));
        assertNull(service.deviceCurrent(principal).sosStatus());
        assertEquals(incident.getAcknowledgedAt(),service.sosStatus(incident).acknowledgedAt());
        verifyNoInteractions(gateway);
    }

    @Test void activeFallMonitorCarriesItsOwnAcknowledgementWithoutChangingItsMediaPhase() {
        properties.setEnabled(true);
        var review=session();
        var robot=review.getRobot();
        var principal=device(robot);
        var incident=EmergencyIncident.builder().incidentId(UUID.randomUUID()).robot(robot)
                .incidentType(EmergencyIncident.SUSPECTED_FALL_TYPE).status(EmergencyIncidentStatus.ACKNOWLEDGED)
                .occurredAt(instant.minusSeconds(61)).acknowledgedAt(instant.minusSeconds(3))
                .sosRoutingStatus(EmergencyIncident.SosRoutingStatus.ASSIGNED).sosResponder(review.getStaff()).build();
        review.setIncident(incident);
        review.setMode(MediaSession.Mode.MONITOR);
        when(sessions.findByActiveRobotId(robot.getRobotId())).thenReturn(Optional.of(review));

        var status=service.deviceCurrent(principal).sosStatus();
        assertEquals(incident.getIncidentId(),status.incidentId());
        assertEquals(review.getSessionId(),status.sessionId());
        assertEquals(MediaSession.Mode.MONITOR,status.mode());
        assertEquals("ACTIVE",status.phase());
        assertEquals(incident.getAcknowledgedAt(),status.acknowledgedAt());
        verify(incidents,never()).findByRobotRobotIdAndStatusInAndArchivedAtIsNull(any(),anyCollection());
    }

    @Test void evenAdminCannotDeclineAnUnassignedSosForAnAbsentResponder() {
        properties.setEnabled(true);
        var call=session();
        var admin=actor(Account.builder().accountId(UUID.randomUUID()).role(Role.ADMIN).build());
        var incident=EmergencyIncident.builder().incidentId(UUID.randomUUID()).robot(call.getRobot())
                .incidentType(EmergencyIncident.SOS_TYPE).status(EmergencyIncidentStatus.OPEN)
                .occurredAt(instant).sosRoutingStatus(EmergencyIncident.SosRoutingStatus.NO_ACTIVE_SHIFT).build();
        call.setIncident(incident);
        call.setStaff(null);
        call.setAcceptedAt(null);
        call.setState(MediaSession.State.RINGING);
        assertThrows(AccessDeniedException.class,()->service.decline(call.getSessionId(),admin));
        assertEquals(MediaSession.State.RINGING,call.getState());
        assertNull(call.getEndedAt());
        assertNull(incident.getAcknowledgedAt());
        verifyNoInteractions(interruptions,events);
    }

    @Test void aClientEndReasonCannotTurnAnEndedAssistIntoAMissedRing() {
        properties.setEnabled(true);
        var call=session();
        var incident=EmergencyIncident.builder().incidentId(UUID.randomUUID()).robot(call.getRobot())
                .incidentType(EmergencyIncident.SOS_TYPE).status(EmergencyIncidentStatus.OPEN)
                .occurredAt(instant.minusSeconds(20)).sosResponder(call.getStaff())
                .sosRoutingStatus(EmergencyIncident.SosRoutingStatus.ASSIGNED).build();
        call.setIncident(incident);
        var responder=actor(call.getStaff());
        for(var forged:List.of("STAFF_NOT_ANSWERED","STAFF_DECLINED")) {
            var error=assertThrows(BusinessRuleException.class,()->service.end(call.getSessionId(),forged,responder));
            assertEquals("MEDIA_RESERVED_END_REASON",error.getMessage());
        }
        assertEquals(MediaSession.State.ACTIVE,call.getState());
        // Older rows with a client-supplied reason must still be interpreted by state.
        call.setActiveRobotId(null);
        call.setEndedAt(instant);
        call.setEndReason("STAFF_NOT_ANSWERED");
        when(sessions.findFirstByRobotRobotIdAndIncidentIncidentIdOrderByCreatedAtDesc(
                call.getRobot().getRobotId(),incident.getIncidentId())).thenReturn(Optional.of(call));

        call.setState(MediaSession.State.ENDED);
        assertEquals("ENDED",service.sosStatus(incident).phase());
        call.setState(MediaSession.State.FAILED);
        assertEquals("UNAVAILABLE",service.sosStatus(incident).phase());
    }

    @Test void onlyDesignatedResponderCanDeclineARoutedAssistAndIncidentRemainsOpen() {
        properties.setEnabled(true);
        var call=session();
        var responder=actor(call.getStaff());
        var other=actor(Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).build());
        var incident=EmergencyIncident.builder().incidentId(UUID.randomUUID()).robot(call.getRobot())
                .incidentType(EmergencyIncident.SOS_TYPE).status(EmergencyIncidentStatus.OPEN)
                .occurredAt(instant).sosResponder(call.getStaff())
                .sosRoutingStatus(EmergencyIncident.SosRoutingStatus.ASSIGNED).build();
        call.setIncident(incident);
        call.setState(MediaSession.State.RINGING);
        call.setStaff(null);
        call.setAcceptedAt(null);
        when(sessions.findFirstByRobotRobotIdAndIncidentIncidentIdOrderByCreatedAtDesc(
                call.getRobot().getRobotId(),incident.getIncidentId())).thenReturn(Optional.of(call));

        assertThrows(AccessDeniedException.class,()->service.decline(call.getSessionId(),other));
        var admin=actor(Account.builder().accountId(UUID.randomUUID()).role(Role.ADMIN).build());
        assertThrows(AccessDeniedException.class,()->service.decline(call.getSessionId(),admin));
        assertEquals(MediaSession.State.RINGING,call.getState());
        service.decline(call.getSessionId(),responder);
        service.decline(call.getSessionId(),responder);
        assertEquals(MediaSession.State.ENDED,call.getState());
        assertEquals("STAFF_DECLINED",call.getEndReason());
        assertNull(call.getActiveRobotId());
        assertEquals("DECLINED",service.sosStatus(incident).phase());
        assertEquals(EmergencyIncidentStatus.OPEN,incident.getStatus());
        assertNull(incident.getAcknowledgedAt());
        verify(interruptions,times(1)).release(call.getRobot().getRobotId(),"MEDIA",call.getSessionId());
        verify(interruptions,never()).release(any(),eq("INCIDENT"),any());
    }

    @Test void deviceSeesRingingFallReviewAsMonitorWithoutAnAssistHold() {
        properties.setEnabled(true);
        var review=session();
        var responder=actor(review.getStaff());
        var robot=review.getRobot();
        var incident=EmergencyIncident.builder().incidentId(UUID.randomUUID()).robot(robot)
                .incidentType(EmergencyIncident.SUSPECTED_FALL_TYPE).status(EmergencyIncidentStatus.OPEN)
                .occurredAt(instant).sosResponder(review.getStaff())
                .sosRoutingStatus(EmergencyIncident.SosRoutingStatus.ASSIGNED).build();
        review.setIncident(incident);
        review.setMode(MediaSession.Mode.MONITOR);
        review.setState(MediaSession.State.RINGING);
        review.setStaff(null);
        review.setAcceptedAt(null);
        when(sessions.findByActiveRobotId(robot.getRobotId())).thenReturn(Optional.of(review));
        when(events.isListening(robot.getRobotId())).thenReturn(true);

        var principal=device(robot);
        var status=service.deviceCurrent(principal).sosStatus();
        assertEquals(MediaSession.Mode.MONITOR,status.mode());
        assertEquals(EmergencyIncident.SUSPECTED_FALL_TYPE,status.incidentType());
        assertEquals("WAITING",status.phase());
        service.accept(review.getSessionId(),responder);
        var accepted=service.deviceCurrent(principal).sosStatus();
        assertEquals("CONNECTING",accepted.phase());
        assertEquals(MediaSession.Mode.MONITOR,accepted.mode());
        assertNull(accepted.ringDeadline());
        assertEquals(EmergencyIncidentStatus.OPEN,incident.getStatus());
        verifyNoInteractions(interruptions);
    }

    @Test void cannotAcceptOrDeclineAfterTheRingDeadlineWhileWaitingForMaintenance() {
        properties.setEnabled(true);
        var call=session();
        var responder=actor(call.getStaff());
        var incident=EmergencyIncident.builder().incidentId(UUID.randomUUID()).robot(call.getRobot())
                .incidentType(EmergencyIncident.SOS_TYPE).status(EmergencyIncidentStatus.OPEN)
                .occurredAt(instant.minusSeconds(100)).sosResponder(call.getStaff())
                .sosRoutingStatus(EmergencyIncident.SosRoutingStatus.ASSIGNED).build();
        call.setIncident(incident);
        call.setStaff(null);
        call.setAcceptedAt(null);
        call.setState(MediaSession.State.RINGING);
        call.setCreatedAt(instant.minusSeconds(properties.getRingTimeoutSec()+1));
        when(events.isListening(call.getRobot().getRobotId())).thenReturn(true);
        assertEquals("MEDIA_NOT_RINGING",assertThrows(BusinessRuleException.class,
                ()->service.accept(call.getSessionId(),responder)).getMessage());
        assertEquals("MEDIA_NOT_RINGING",assertThrows(BusinessRuleException.class,
                ()->service.decline(call.getSessionId(),responder)).getMessage());
        assertEquals(MediaSession.State.RINGING,call.getState());
        assertEquals(EmergencyIncidentStatus.OPEN,incident.getStatus());
        verifyNoInteractions(interruptions);
    }

    @Test void noSingleOnDutyStaffKeepsSosUnassigned() {
        var settings = mock(RuntimeSettingService.class);
        var shifts = mock(ShiftRepository.class);
        var rooms = mock(RoomRepository.class);
        var room = Room.builder().roomId(UUID.randomUUID()).active(true).floor(Floor.builder().floorId(UUID.randomUUID()).active(true).build()).build();
        var activeMap=FacilityMap.builder().mapId(UUID.randomUUID()).floor(room.getFloor())
                .status(com.mediassistrover.backend.enums.MapStatus.ACTIVE).build();
        room.getEndpoints().add(Endpoint.builder().map(activeMap).room(room).active(true).build());
        var incident = EmergencyIncident.builder().robot(Robot.builder().robotId(UUID.randomUUID()).build()).build();
        var routing = new SosResponderRouting(settings, rooms, shifts);
        when(settings.getString(SosResponderRouting.MONITORING_ROOM_SETTING, "")).thenReturn(room.getRoomId().toString());
        when(rooms.findById(room.getRoomId())).thenReturn(Optional.of(room));
        var responder = Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).build();
        when(shifts.findOnDutySosResponders(room.getRoomId(), instant, PageRequest.of(0, 2)))
                .thenReturn(List.of(), List.of(responder, Account.builder().accountId(UUID.randomUUID()).build()), List.of(responder));

        routing.assign(incident, instant);
        assertEquals(EmergencyIncident.SosRoutingStatus.NO_ACTIVE_SHIFT, incident.getSosRoutingStatus());
        assertNull(incident.getSosResponder());
        routing.assign(incident, instant);
        assertEquals(EmergencyIncident.SosRoutingStatus.AMBIGUOUS_SHIFT, incident.getSosRoutingStatus());
        assertNull(incident.getSosResponder());
        properties.setEnabled(true);
        when(events.isListening(incident.getRobot().getRobotId())).thenReturn(true);
        assertNull(service.openSos(incident));

        routing.assign(incident, instant);
        assertEquals(EmergencyIncident.SosRoutingStatus.ASSIGNED, incident.getSosRoutingStatus());
        assertEquals(responder, incident.getSosResponder());
    }

    @Test void sosNotifyOverridesBroadWorkflowRecipientsAndSupportsManualTriageWithoutBroadcast() {
        var alerts = mock(AlertRepository.class);
        var recipients = mock(AlertRecipientRepository.class);
        var accounts = mock(AccountRepository.class);
        var json = new ObjectMapper();
        var service = new AlertServiceImpl(alerts, recipients, accounts, mock(AuditService.class), json, clock,
                mock(RuntimeStepCompletionService.class), jobs, mock(WorkflowEventService.class), staff,mock(com.mediassistrover.backend.service.PatrolInterruptionEvents.class));
        ReflectionTestUtils.setField(service, "em", mock(EntityManager.class));
        when(alerts.saveAndFlush(any())).thenAnswer(call -> {
            var alert = call.<Alert>getArgument(0);
            alert.setAlertId(UUID.randomUUID());
            return alert;
        });

        var responder = Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).status(AccountStatus.ACTIVE).build();
        var assigned = EmergencyIncident.builder().sosResponder(responder)
                .sosRoutingStatus(EmergencyIncident.SosRoutingStatus.ASSIGNED).build();
        service.createSystemAlert("assigned", "SOS", AlertSeverity.CRITICAL, "Help", null, assigned,
                null, null, null, true, AlertAckPolicy.ANY, instant.plusSeconds(60),
                json.createArrayNode().add("STAFF").add("ADMIN"));
        var delivered = ArgumentCaptor.forClass(AlertRecipient.class);
        verify(recipients).save(delivered.capture());
        assertEquals(responder, delivered.getValue().getAccount());
        verifyNoInteractions(accounts);

        var unassigned = EmergencyIncident.builder().sosRoutingStatus(EmergencyIncident.SosRoutingStatus.NO_ACTIVE_SHIFT).build();
        var alert = service.createSystemAlert("unassigned", "SOS", AlertSeverity.CRITICAL, "Help", null, unassigned,
                null, null, null, true, AlertAckPolicy.ANY, instant.minusSeconds(1));
        when(alerts.lockById(alert.getAlertId())).thenReturn(Optional.of(alert));
        var supervisor = Account.builder().accountId(UUID.randomUUID()).role(Role.ADMIN).status(AccountStatus.ACTIVE).build();
        when(accounts.findById(supervisor.getAccountId())).thenReturn(Optional.of(supervisor));
        assertEquals(AlertStatus.ACKNOWLEDGED, service.acknowledge(alert.getAlertId(), actor(supervisor), null).status());
        verify(recipients, times(1)).save(any());
        verify(recipients, never()).saveAndFlush(any());
    }

    @Test void endingCallDoesNotResolveEmergencyIncident() {
        var s=session();var incident=new EmergencyIncident();incident.setStatus(EmergencyIncidentStatus.OPEN);s.setIncident(incident);
        var actor=actor(s.getStaff());service.end(s.getSessionId(),"STAFF_ENDED",actor);
        assertEquals(MediaSession.State.ENDED,s.getState());assertNull(s.getActiveRobotId());assertTrue(s.isCleanupPending());
        assertEquals(EmergencyIncidentStatus.OPEN,incident.getStatus());
    }
    @Test void deviceReportingAfterCloseCannotResurrectSession() {
        var s=session();s.setState(MediaSession.State.FAILED);s.setActiveRobotId(null);
        var result=service.deviceState(s.getSessionId(),"CONNECTED",null,device(s.getRobot()));
        assertEquals(MediaSession.State.FAILED,result.state());assertNull(s.getActiveRobotId());
    }
    @Test void disabledMediaDoesNotChangeSosOrStartNetworkWork() {
        var incident=new EmergencyIncident();assertNull(service.openSos(incident));verifyNoInteractions(sessions,gateway);
    }
    @Test void sosFromRobotWithoutMediaListenerDoesNotOpenCall() {
        properties.setEnabled(true);
        var incident=new EmergencyIncident();
        incident.setRobot(Robot.builder().robotId(UUID.randomUUID()).build());
        assertNull(service.openSos(incident));
        verifyNoInteractions(sessions,gateway,jobs,wakeups);
    }
    @Test void reconnectingDeviceOpensOneRecentMissedSosWithoutASecondStaffClaim() {
        properties.setEnabled(true);
        var robot=Robot.builder().robotId(UUID.randomUUID()).build();
        var responder=Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).build();
        var incident=EmergencyIncident.builder().incidentId(UUID.randomUUID()).robot(robot)
                .incidentType("SOS").status(EmergencyIncidentStatus.OPEN).occurredAt(instant.minusSeconds(3))
                .sosRoutingStatus(EmergencyIncident.SosRoutingStatus.ASSIGNED).sosResponder(responder).build();
        when(robots.findByIdForUpdate(robot.getRobotId())).thenReturn(Optional.of(robot));
        when(sessions.findByActiveRobotId(robot.getRobotId())).thenReturn(Optional.empty());
        when(sessions.recentSosForMedia(eq(robot.getRobotId()),eq(instant.minusSeconds(60)),anyList(),eq(PageRequest.of(0,1))))
                .thenReturn(List.of(incident));
        when(events.isListening(robot.getRobotId())).thenReturn(true);

        service.deviceEvents(device(robot));

        var saved=ArgumentCaptor.forClass(MediaSession.class);
        verify(sessions).saveAndFlush(saved.capture());
        assertEquals(incident,saved.getValue().getIncident());
        assertEquals(MediaSession.State.RINGING,saved.getValue().getState());
        assertEquals(MediaSession.Mode.ASSIST,saved.getValue().getMode());
        assertNull(saved.getValue().getStaff());
        verifyNoInteractions(gateway,jobs,wakeups);
    }
    @Test void reconnectingDeviceNeverReopensAnIncidentsEndedCall() {
        properties.setEnabled(true);
        var robot=Robot.builder().robotId(UUID.randomUUID()).build();
        var incident=EmergencyIncident.builder().incidentId(UUID.randomUUID()).robot(robot).build();
        when(robots.findByIdForUpdate(robot.getRobotId())).thenReturn(Optional.of(robot));
        when(sessions.findByActiveRobotId(robot.getRobotId())).thenReturn(Optional.empty());
        when(sessions.recentSosForMedia(eq(robot.getRobotId()),any(),anyList(),any())).thenReturn(List.of(incident));
        when(sessions.existsByIncidentIncidentId(incident.getIncidentId())).thenReturn(true);

        service.deviceEvents(device(robot));

        verify(sessions,never()).saveAndFlush(any());
        verifyNoInteractions(gateway,jobs,wakeups);
    }
    @Test void reconnectingDeviceWithAnOpenCallDoesNotSearchOldSosIncidents() {
        properties.setEnabled(true);
        var session=session();
        var robot=session.getRobot();
        var robotId=robot.getRobotId();
        when(robots.findByIdForUpdate(robotId)).thenReturn(Optional.of(robot));
        when(sessions.findByActiveRobotId(robotId)).thenReturn(Optional.of(session));
        var principal=device(robot);
        service.deviceEvents(principal);
        var order=inOrder(robots,sessions,events);
        order.verify(robots).findByIdForUpdate(robotId);
        order.verify(sessions).findByActiveRobotId(robotId);
        order.verify(events).subscribe(eq(robotId),anyLong(),any());
        verify(sessions,never()).recentSosForMedia(any(),any(),anyList(),any());
        verifyNoInteractions(gateway,jobs,wakeups);
    }
    @Test void monitorDoesNotCancelMovementJobs() {
        var s=session();s.setMode(MediaSession.Mode.MONITOR);
        service.deviceToken(s.getSessionId(),device(s.getRobot()));verifyNoInteractions(jobs,wakeups);
    }

    @Test void suspectedFallRingsCameraOnlyAndRequiresMatchingLiveReview() {
        properties.setEnabled(true);
        var robot = Robot.builder().robotId(UUID.randomUUID()).build();
        var account = Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).build();
        var actor = actor(account);
        var incident = EmergencyIncident.builder().incidentId(UUID.randomUUID()).robot(robot)
                .incidentType(EmergencyIncident.SUSPECTED_FALL_TYPE).status(EmergencyIncidentStatus.OPEN)
                .sosRoutingStatus(EmergencyIncident.SosRoutingStatus.ASSIGNED).sosResponder(account).build();
        when(events.isListening(robot.getRobotId())).thenReturn(true);
        when(robots.findByIdForUpdate(robot.getRobotId())).thenReturn(Optional.of(robot));
        when(incidents.findById(incident.getIncidentId())).thenReturn(Optional.of(incident));
        assertThrows(BusinessRuleException.class,
                () -> service.create(robot.getRobotId(), incident.getIncidentId(), MediaSession.Mode.ASSIST, actor));
        service.openSos(incident);
        var created = ArgumentCaptor.forClass(MediaSession.class);
        verify(sessions).saveAndFlush(created.capture());
        var review = created.getValue();
        assertEquals(MediaSession.Mode.MONITOR, review.getMode());
        assertEquals(MediaSession.State.RINGING, review.getState());
        when(sessions.findByActiveRobotId(robot.getRobotId())).thenReturn(Optional.of(review));
        assertThrows(BusinessRuleException.class, () -> service.requireActiveFallReview(incident, actor));
        review.setState(MediaSession.State.ACTIVE);
        review.setDeviceSeenAt(instant);
        review.setStaff(account);
        review.setStaffTokenVersion(actor.tokenVersion());
        assertDoesNotThrow(() -> service.requireActiveFallReview(incident, actor));
        review.setDeviceSeenAt(instant.minusSeconds(properties.getDeviceTimeoutSec() + 1));
        assertThrows(BusinessRuleException.class, () -> service.requireActiveFallReview(incident, actor));
        verifyNoInteractions(jobs, wakeups);
    }
    @Test void assignedFallPreemptsManualMonitorAndKeepsOldRoomQueuedForCleanup() {
        properties.setEnabled(true);
        var monitor = session();monitor.setMode(MediaSession.Mode.MONITOR);
        var robot = monitor.getRobot();
        var reviewer = Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).build();
        var incident = EmergencyIncident.builder().incidentId(UUID.randomUUID()).robot(robot)
                .incidentType(EmergencyIncident.SUSPECTED_FALL_TYPE).status(EmergencyIncidentStatus.OPEN)
                .sosRoutingStatus(EmergencyIncident.SosRoutingStatus.ASSIGNED).sosResponder(reviewer).build();
        when(events.isListening(robot.getRobotId())).thenReturn(true);
        when(sessions.findByActiveRobotId(robot.getRobotId())).thenReturn(Optional.of(monitor));
        when(sessions.saveAndFlush(any())).thenAnswer(call -> {
            MediaSession review = call.getArgument(0);
            review.setSessionId(UUID.randomUUID());
            return review;
        });

        var reviewId = service.openSos(incident);

        assertEquals(MediaSession.State.ENDED, monitor.getState());
        assertEquals("FALL_REVIEW_PREEMPTED_MONITOR", monitor.getEndReason());
        assertTrue(monitor.isCleanupPending());
        var order = inOrder(sessions);
        order.verify(sessions).flush();
        order.verify(sessions).saveAndFlush(argThat(review -> reviewId.equals(review.getSessionId())
                && review.getState() == MediaSession.State.RINGING && review.getMode() == MediaSession.Mode.MONITOR
                && review.getIncident().equals(incident)));
        verifyNoInteractions(jobs, wakeups, interruptions, gateway);
    }

    @Test void fallReviewPreservesAnExistingIncidentMonitorOrAssistCall() {
        properties.setEnabled(true);
        var call = session();
        var robot = call.getRobot();
        var incident = EmergencyIncident.builder().incidentId(UUID.randomUUID()).robot(robot)
                .incidentType(EmergencyIncident.SUSPECTED_FALL_TYPE).status(EmergencyIncidentStatus.OPEN)
                .sosRoutingStatus(EmergencyIncident.SosRoutingStatus.ASSIGNED).sosResponder(call.getStaff()).build();
        when(events.isListening(robot.getRobotId())).thenReturn(true);
        when(sessions.findByActiveRobotId(robot.getRobotId())).thenReturn(Optional.of(call));

        assertNull(service.openSos(incident));
        call.setMode(MediaSession.Mode.MONITOR);
        call.setIncident(EmergencyIncident.builder().incidentId(UUID.randomUUID()).build());
        assertNull(service.openSos(incident));
        assertEquals(MediaSession.State.ACTIVE, call.getState());
        verify(sessions, never()).saveAndFlush(any());
        verify(sessions, never()).flush();
    }

    @Test void reconnectDeadlineIsNotExtendedByRepeatedReports() {
        var s=session();var started=instant.minusSeconds(20);s.setReconnectStartedAt(started);
        service.deviceState(s.getSessionId(),"RECONNECTING",null,device(s.getRobot()));assertEquals(started,s.getReconnectStartedAt());
    }
    @Test void acceptingAssistAddsScopedMediaHoldWithoutCancellingForegroundJob() {
        var s=session();s.setAcceptedAt(null);s.setState(MediaSession.State.RINGING);
        when(events.isListening(s.getRobot().getRobotId())).thenReturn(true);
        service.accept(s.getSessionId(),actor(s.getStaff()));
        verify(interruptions).hold(s.getRobot().getRobotId(),"MEDIA",s.getSessionId());
        verifyNoInteractions(jobs,wakeups);
        assertEquals(MediaSession.State.CONNECTING,s.getState());
    }
    @Test void assistCredentialsWaitForConfirmedPatrolStop() {
        var s=session();
        var patrol=Job.builder().jobId(UUID.randomUUID()).status(JobStatus.SUSPENDING).build();
        when(jobs.findByRobotRobotIdAndStatusIn(eq(s.getRobot().getRobotId()),anyCollection())).thenReturn(List.of(patrol));
        var error=assertThrows(BusinessRuleException.class,()->service.staffToken(s.getSessionId(),actor(s.getStaff())));
        assertEquals("MEDIA_ROBOT_STOP_PENDING",error.getMessage());
        verify(gateway,never()).createRoom(any());verify(gateway,never()).join(any(),any(),anyBoolean());
    }
    @Test void endingCallReleasesOnlyMediaHoldAndLeavesOpenIncidentUnresolved() {
        var s=session();
        var incident=EmergencyIncident.builder().incidentId(UUID.randomUUID()).status(EmergencyIncidentStatus.OPEN).build();
        s.setIncident(incident);
        service.end(s.getSessionId(),"STAFF_ENDED",actor(s.getStaff()));
        verify(interruptions).release(s.getRobot().getRobotId(),"MEDIA",s.getSessionId());
        verify(interruptions,never()).release(any(),eq("INCIDENT"),any());
        assertEquals(EmergencyIncidentStatus.OPEN,incident.getStatus());
    }
    LiveKitGateway signer() {
        properties.setEnabled(true);properties.setUrl("wss://media.example.org");properties.setApiKey("TEST_API");
        properties.setApiSecret("0123456789abcdef".repeat(4));return new LiveKitGateway(properties,new ObjectMapper(),clock);
    }
    Map<?,?> grant(String token) {
        return (Map<?,?>)Jwts.parser().verifyWith(new SecretKeySpec(properties.getApiSecret().getBytes(java.nio.charset.StandardCharsets.UTF_8),"HmacSHA256"))
                .build().parseSignedClaims(token).getPayload().get("video");
    }
    @Test void monitoringNeverGrantsStaffPublishingOrRobotMicrophone() {
        var g=signer();var s=session();s.setMode(MediaSession.Mode.MONITOR);
        var robot=grant(g.join(s,"robot",true));assertEquals(List.of("camera"),robot.get("canPublishSources"));
        assertEquals(true,robot.get("canPublishData"));
        var staff=grant(g.join(s,"staff",false));assertEquals(false,staff.get("canPublish"));assertEquals(false,staff.get("canPublishData"));
    }
    @Test void monitoringCapacityCountsRobotAndKeepsAssistAtTwoParticipants() {
        var g=signer();var s=session();s.setMode(MediaSession.Mode.MONITOR);
        assertEquals(5,g.roomOptions(s).get("max_participants"));
        properties.setMonitorMaxViewers(3);
        assertEquals(4,g.roomOptions(s).get("max_participants"));
        s.setMode(MediaSession.Mode.ASSIST);
        assertEquals(2,g.roomOptions(s).get("max_participants"));
        properties.setMonitorMaxViewers(0);
        assertThrows(BusinessRuleException.class,g::ready);
    }
    @Test void assistOnlyGrantsStaffMicrophoneAndScopedRoom() {
        var g=signer();var s=session();var staff=grant(g.join(s,"staff",false));
        assertEquals(List.of("microphone"),staff.get("canPublishSources"));assertEquals(s.room(),staff.get("room"));
        assertEquals(false,staff.get("canPublishData"));
        assertEquals(true,grant(g.join(s,"robot",true)).get("canPublishData"));
        assertNull(staff.get("roomCreate"));assertNull(staff.get("roomAdmin"));assertNull(staff.get("roomRecord"));
    }
    @Test void plainHttpControlIsRestrictedToPrivateAddresses() {
        var g=signer();properties.setInternalUrl("http://172.31.42.25:7880");assertDoesNotThrow(g::ready);
        properties.setInternalUrl("http://8.8.8.8:7880");assertThrows(BusinessRuleException.class,g::ready);
        properties.setInternalUrl("http://172.31.42.25:7880/redirect");assertThrows(BusinessRuleException.class,g::ready);
    }
}
