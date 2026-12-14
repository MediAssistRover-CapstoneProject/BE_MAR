package com.mediassistrover.backend.media;

import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.*;
import com.mediassistrover.backend.validation.*;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.time.*;
import java.util.*;

import static com.mediassistrover.backend.media.MediaSession.State.*;

@Service @RequiredArgsConstructor @Transactional
public class MediaSessionService {
    private final MediaProperties properties;
    private final LiveKitGateway livekit;
    private final MediaSessionRepository sessions;
    private final RobotRepository robots;
    private final EmergencyIncidentRepository incidents;
    private final StaffOperationalScopePolicy staffScope;
    private final DeviceResourceScopePolicy deviceScope;
    private final JobRepository jobs;
    private final com.mediassistrover.backend.service.OrchestrationWorkService jobWakeups;
    private final MediaEvents events;
    private final Clock clock;
    private final com.mediassistrover.backend.service.PatrolInterruptionEvents patrolInterruptions;
    public record View(UUID sessionId,UUID robotId,UUID incidentId,UUID staffAccountId,
                       MediaSession.Mode mode,MediaSession.State state,Instant createdAt,
                       Instant expiresAt,Instant deviceSeenAt,Instant endedAt,String endReason) { }
    private static final List<EmergencyIncidentStatus> OPEN_INCIDENTS = List.of(
            EmergencyIncidentStatus.OPEN, EmergencyIncidentStatus.ACKNOWLEDGED, EmergencyIncidentStatus.IN_PROGRESS);
    private static final int NOTICE_TTL_SECONDS = 45;
    public record SosStatus(UUID incidentId, String incidentType, UUID sessionId, MediaSession.Mode mode,
                            MediaSession.State state, String phase, Instant ringDeadline, Instant endedAt,
                            Instant acknowledgedAt) { }
    public record Event(boolean enabled, View session, SosStatus sosStatus) {
        public Event(boolean enabled, View session) { this(enabled, session, null); }
    }
    public record Credentials(String url,String room,String identity,String token,Instant expiresAt,
                              View session,int width,int height,int fps,int bitrate) { }

    public Map<String,Object> configuration(AccountPrincipal actor) {
        staffScope.requireCurrentStaffOrAdmin(actor);
        return Map.of("enabled",properties.isEnabled(),"url",properties.getUrl(),"videoWidth",640,
                "videoHeight",480,"videoFps",15,"recordingEnabled",false,"internalTls",false,
                "monitorMaxViewers",properties.getMonitorMaxViewers(),"ringTimeoutSec",properties.getRingTimeoutSec());
    }
    public List<View> list(AccountPrincipal actor) {
        staffScope.requireCurrentStaffOrAdmin(actor);
        return sessions.findTop100ByActiveRobotIdIsNotNullOrderByCreatedAtDesc().stream()
                .filter(s->canRead(s,actor)).map(this::view).toList();
    }
    public View get(UUID id,AccountPrincipal actor) {var s=require(id);requireRead(s,actor);return view(s);}

    public void requireActiveFallReview(EmergencyIncident incident, AccountPrincipal actor) {
        if (incident.getRobot() == null) throw new BusinessRuleException("MEDIA_FALL_REVIEW_NOT_ACTIVE");
        Instant now = now();
        var review = sessions.findByActiveRobotId(incident.getRobot().getRobotId())
                .orElseThrow(() -> new BusinessRuleException("MEDIA_FALL_REVIEW_NOT_ACTIVE"));
        if (review.getMode() != MediaSession.Mode.MONITOR || review.getState() != ACTIVE
                || review.getIncident() == null || !incident.getIncidentId().equals(review.getIncident().getIncidentId())
                || review.getStaff() == null || !actor.accountId().equals(review.getStaff().getAccountId())
                || !Objects.equals(review.getStaffTokenVersion(), actor.tokenVersion())
                || !review.getExpiresAt().isAfter(now) || review.getDeviceSeenAt() == null
                || review.getDeviceSeenAt().plusSeconds(properties.getDeviceTimeoutSec()).isBefore(now))
            throw new BusinessRuleException("MEDIA_FALL_REVIEW_NOT_ACTIVE");
    }

    public View create(UUID robotId,UUID incidentId,MediaSession.Mode mode,AccountPrincipal actor) {
        livekit.ready();var staff=staffScope.requireCurrentStaffOrAdmin(actor);
        var robot=robots.findByIdForUpdate(robotId).orElseThrow(()->new ResourceNotFoundException("Robot not found"));
        EmergencyIncident incident=null;
        if(incidentId!=null) {
            incident=incidents.findById(incidentId).orElseThrow(()->new ResourceNotFoundException("Incident not found"));
            staffScope.requireIncidentAccess(incident,actor);incidentOpen(incident);
            requireSosResponder(incident, actor);
            if(incident.getRobot()==null||!robotId.equals(incident.getRobot().getRobotId()))
                throw new BusinessRuleException("MEDIA_INCIDENT_ROBOT_MISMATCH");
            if(incident.isSuspectedFall() && mode!=MediaSession.Mode.MONITOR)
                throw new BusinessRuleException("MEDIA_FALL_REVIEW_REQUIRES_MONITOR");
        } else if(actor.role()!=Role.ADMIN && mode!=MediaSession.Mode.MONITOR)
            throw new AccessDeniedException("Staff assist sessions require an accessible incident");
        var old=sessions.findByActiveRobotId(robotId);
        if(old.isPresent()) {
            var s=old.get();
            if(incidentId==null && mode==MediaSession.Mode.MONITOR && s.getMode()==MediaSession.Mode.MONITOR
                    && s.getIncident()==null)return view(s);
            if(s.getStaff()!=null && s.getStaff().getAccountId().equals(staff.getAccountId()) && s.getMode()==mode
                    && Objects.equals(incidentId,s.getIncident()==null?null:s.getIncident().getIncidentId()))return view(s);
            if(!canPreemptManualMonitorForFall(incident,s))
                throw new ConflictException("ROBOT_MEDIA_SESSION_ALREADY_OPEN");
        }
        requireDeviceListener(robotId);
        old.ifPresent(s -> endPreemptedMonitor(s,"FALL_REVIEW_PREEMPTED_MONITOR"));
        var s=newSession(robot,incident,mode);s.setStaff(staff);s.setStaffTokenVersion(staff.getTokenVersion());s.setAcceptedAt(now());s.setState(CONNECTING);
        sessions.saveAndFlush(s);stopForAssist(s);notifyAfterCommit(s);return view(s);
    }
    /** Shares the existing SOS transaction; never contacts the media server here. */
    public UUID openSos(EmergencyIncident incident) {
        if(incident.getRobot()==null)return null;
        if(!properties.isEnabled() || (incident.isRoutedSos() && incident.getSosResponder()==null)) {
            incidentChanged(incident);
            return null;
        }
        var robot=incident.getRobot();
        if(!events.isListening(robot.getRobotId()))return null;
        var mode=incident.isSuspectedFall()?MediaSession.Mode.MONITOR:MediaSession.Mode.ASSIST;
        var current=sessions.findByActiveRobotId(robot.getRobotId());
        if(current.isPresent()) {
            var existing=current.get();
            if(existing.getMode()==mode && existing.getIncident()!=null
                    && Objects.equals(existing.getIncident().getIncidentId(),incident.getIncidentId()))
                return existing.getSessionId();
            if(mode==MediaSession.Mode.MONITOR) {
                if(!canPreemptManualMonitorForFall(incident,existing))return null;
                endPreemptedMonitor(existing,"FALL_REVIEW_PREEMPTED_MONITOR");
            } else {
                if(existing.getMode()==MediaSession.Mode.ASSIST)return null;
                endPreemptedMonitor(existing,"SOS_PREEMPTED_MONITOR");
            }
        }
        var s=newSession(robot,incident,mode);
        sessions.saveAndFlush(s);stopForAssist(s);notifyAfterCommit(s);return s.getSessionId();
    }
    private boolean canPreemptManualMonitorForFall(EmergencyIncident incident, MediaSession existing) {
        return incident!=null && incident.isSuspectedFall() && incident.getSosResponder()!=null
                && existing.getMode()==MediaSession.Mode.MONITOR && existing.getIncident()==null;
    }
    private void endPreemptedMonitor(MediaSession existing,String reason) {
        finish(existing,ENDED,reason);
        sessions.flush();
    }
    public View accept(UUID id,AccountPrincipal actor) {
        livekit.ready();var staff=staffScope.requireCurrentStaffOrAdmin(actor);
        var s=locked(id);requireRead(s,actor);requireOpen(s);
        requireSosResponder(s.getIncident(),actor);
        if(s.getStaff()!=null&&!s.getStaff().getAccountId().equals(staff.getAccountId()))
            throw new ConflictException("MEDIA_ALREADY_ACCEPTED_BY_ANOTHER_STAFF");
        if(s.getState()==RINGING) {
            requireRingingWindow(s);
            requireDeviceListener(s.getRobot().getRobotId());
            s.setStaff(staff);s.setStaffTokenVersion(staff.getTokenVersion());s.setAcceptedAt(now());s.setState(CONNECTING);stopForAssist(s);notifyAfterCommit(s);
        }
        return view(s);
    }
    // RINGING has no media owner yet. Only the designated responder may decline.
    public View decline(UUID id, AccountPrincipal actor) {
        var s = locked(id);
        requireRead(s, actor);
        var incident = s.getIncident();
        if (incident == null || !incident.supportsResponderConfirmation()
                || !incident.isSosResponder(actor.accountId()))
            throw new AccessDeniedException("Only the designated SOS responder can decline");
        if (s.getState() == ENDED && "STAFF_DECLINED".equals(s.getEndReason())) return view(s);
        requireOpen(s);
        requireRingingWindow(s);
        finish(s, ENDED, "STAFF_DECLINED");
        return view(s);
    }
    private void requireRingingWindow(MediaSession s) {
        if (s.getState() != RINGING || s.getAcceptedAt() != null
                || !s.getCreatedAt().plusSeconds(properties.getRingTimeoutSec()).isAfter(now()))
            throw new BusinessRuleException("MEDIA_NOT_RINGING");
    }
    public Credentials staffToken(UUID id,AccountPrincipal actor) {
        var s=locked(id);requireRead(s,actor);requireOpen(s);
        requireSosResponder(s.getIncident(),actor);
        if(s.getStaff()==null||!s.getStaff().getAccountId().equals(actor.accountId()))
            throw new AccessDeniedException("Accept this session before joining");
        requireAssistStopped(s);
        return credentials(s,"staff-"+actor.accountId(),false);
    }
    public Credentials observerToken(UUID id,UUID viewerId,AccountPrincipal actor) {
        var s=locked(id);requireRead(s,actor);requireOpen(s);
        if(s.getMode()!=MediaSession.Mode.MONITOR)
            throw new BusinessRuleException("MEDIA_OBSERVERS_REQUIRE_MONITOR");
        requireSosResponder(s.getIncident(),actor);
        if(s.getStaff()==null)throw new BusinessRuleException("MEDIA_WAITING_FOR_STAFF");
        if(s.getState()!=ACTIVE || s.getDeviceSeenAt()==null
                || s.getDeviceSeenAt().plusSeconds(properties.getDeviceTimeoutSec()).isBefore(now()))
            throw new BusinessRuleException("MEDIA_CAMERA_CONNECTING");
        // Each browser joins the existing camera publication independently.
        // Ownership and incident review remain with the assigned responder.
        return credentials(s,"viewer-"+actor.accountId()+"-"+Objects.requireNonNull(viewerId),false);
    }
    public Credentials deviceToken(UUID id,DevicePrincipal actor) {
        var robot=deviceScope.requireCurrentDevice(actor);var s=locked(id);
        requireOwner(s,robot.getRobotId());requireOpen(s);
        if(s.getStaff()==null)throw new BusinessRuleException("MEDIA_WAITING_FOR_STAFF");
        requireAssistStopped(s);
        s.setDeviceSeenAt(now());return credentials(s,"robot-"+robot.getRobotId(),true);
    }
    public View deviceState(UUID id,String state,String reason,DevicePrincipal actor) {
        var robot=deviceScope.requireCurrentDevice(actor);var s=locked(id);requireOwner(s,robot.getRobotId());
        if(!s.open())return view(s);
        if(!s.getExpiresAt().isAfter(now())){finish(s,EXPIRED,"SESSION_EXPIRED");return view(s);}
        if(s.getStaff()==null)throw new BusinessRuleException("MEDIA_WAITING_FOR_STAFF");
        s.setDeviceSeenAt(now());
        switch(state) {
            case "CONNECTED" -> {s.setState(ACTIVE);s.setReconnectStartedAt(null);}
            case "RECONNECTING" -> {if(s.getReconnectStartedAt()==null)s.setReconnectStartedAt(now());s.setState(RECONNECTING);}
            case "FAILED" -> finish(s,FAILED,reason==null?"DEVICE_MEDIA_FAILED":reason);
            default -> throw new BusinessRuleException("INVALID_MEDIA_DEVICE_STATE");
        }
        return view(s);
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public SseEmitter deviceEvents(DevicePrincipal actor) {
        UUID robotId=deviceScope.requireCurrentDevice(actor).getRobotId();
        boolean enabled=properties.isEnabled();
        // SOS creation takes the same lock. Register the listener before
        // releasing it so the initial snapshot cannot miss a new call.
        if(enabled)robots.findByIdForUpdate(robotId).orElseThrow(()->new ResourceNotFoundException("Robot not found"));
        var active=sessions.findByActiveRobotId(robotId);
        View current=active.filter(s->s.getExpiresAt().isAfter(now())).map(this::view).orElse(null);
        var emitter=events.subscribe(robotId,Duration.between(now(),actor.expiresAt()).toMillis(),new Event(enabled,current));
        if(TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCompletion(int status) {
                    if(status!=STATUS_COMMITTED)events.unsubscribe(robotId,emitter);
                }
            });
        }
        if(enabled&&active.isEmpty())retryMissedSos(robotId);
        return emitter;
    }

    private void retryMissedSos(UUID robotId) {
        // The caller holds the robot lock and has registered the listener.
        // Never reopen an incident's previous call.
        var recent=sessions.recentSosForMedia(robotId,now().minusSeconds(properties.getRingTimeoutSec()),
                List.of(EmergencyIncidentStatus.OPEN,EmergencyIncidentStatus.ACKNOWLEDGED,EmergencyIncidentStatus.IN_PROGRESS),
                PageRequest.of(0,1));
        if(recent.isEmpty())return;
        var incident=recent.getFirst();
        if(!sessions.existsByIncidentIncidentId(incident.getIncidentId()))openSos(incident);
    }
    public Event deviceCurrent(DevicePrincipal actor) {
        UUID robotId = deviceScope.requireCurrentDevice(actor).getRobotId();
        var active = sessions.findByActiveRobotId(robotId).filter(s -> s.getExpiresAt().isAfter(now()))
                .filter(s -> s.getIncident() == null || (s.getIncident().getArchivedAt() == null
                        && OPEN_INCIDENTS.contains(s.getIncident().getStatus())));
        var current = active.map(MediaSession::getIncident).filter(EmergencyIncident::supportsResponderConfirmation);
        // SSE is just a wake-up. Even after the active slot is cleared, a fresh GET
        // must explain an unanswered call. Never replay a closed or stale incident.
        SosStatus status = current.map(i -> describeSos(i, active.orElseThrow())).orElseGet(() ->
                incidents.findByRobotRobotIdAndStatusInAndArchivedAtIsNull(robotId, OPEN_INCIDENTS).stream()
                        .filter(EmergencyIncident::supportsResponderConfirmation)
                        .filter(i -> i.getOccurredAt() != null)
                        // A responder can acknowledge an older incident after another SOS was raised.
                        // Keep the active session authoritative and only load media for the selected incident.
                        .max(Comparator.comparing(MediaSessionService::latestIncidentChange)
                                .thenComparing(EmergencyIncident::getOccurredAt))
                        .map(i -> recentNotice(i, sosStatus(i))).orElse(null));
        return new Event(properties.isEnabled(), active.map(this::view).orElse(null), status);
    }
    private static Instant latestIncidentChange(EmergencyIncident i) {
        Instant ack = i.getAcknowledgedAt();
        return ack != null && ack.isAfter(i.getOccurredAt()) ? ack : i.getOccurredAt();
    }
    private SosStatus recentNotice(EmergencyIncident i, SosStatus status) {
        if (status == null || "CLOSED".equals(status.phase())) return null;
        Instant stamp = latestIncidentChange(i);
        if (status.endedAt() != null && status.endedAt().isAfter(stamp)) stamp = status.endedAt();
        return stamp.isAfter(now().minusSeconds(NOTICE_TTL_SECONDS)) ? status : null;
    }
    /** Caller has checked device ownership. No staff identity or media credentials are exposed. */
    public SosStatus sosStatus(EmergencyIncident i) {
        if (!i.supportsResponderConfirmation() || i.getRobot() == null) return null;
        var session = sessions.findFirstByRobotRobotIdAndIncidentIncidentIdOrderByCreatedAtDesc(
                i.getRobot().getRobotId(), i.getIncidentId()).orElse(null);
        return describeSos(i, session);
    }
    private SosStatus describeSos(EmergencyIncident i, MediaSession s) {
        String phase;
        if (i.getArchivedAt() != null || !OPEN_INCIDENTS.contains(i.getStatus())) phase = "CLOSED";
        else if (s == null) {
            if (i.getAcknowledgedAt() != null) phase = "ACKNOWLEDGED";
            else if (i.isRoutedSos() && i.getSosResponder() == null) phase = "NO_RESPONDER";
            else phase = "UNAVAILABLE";
        } else phase = switch (s.getState()) {
            case RINGING -> i.getAcknowledgedAt() == null ? "WAITING" : "ACKNOWLEDGED";
            case EXPIRED -> s.getAcceptedAt() == null && "STAFF_NOT_ANSWERED".equals(s.getEndReason())
                    ? "NO_ANSWER" : "ENDED";
            case FAILED -> "UNAVAILABLE";
            case ENDED -> s.getAcceptedAt() == null && "STAFF_DECLINED".equals(s.getEndReason())
                    ? "DECLINED" : "ENDED";
            default -> s.getState().name();
        };
        Instant deadline = s != null && s.getState() == RINGING
                ? s.getCreatedAt().plusSeconds(properties.getRingTimeoutSec()) : null;
        return new SosStatus(i.getIncidentId(), i.getIncidentType(), s == null ? null : s.getSessionId(),
                s == null ? null : s.getMode(), s == null ? null : s.getState(), phase, deadline,
                s == null ? null : s.getEndedAt(), i.getAcknowledgedAt());
    }
    public View end(UUID id,String reason,AccountPrincipal actor) {
        var s=locked(id);requireRead(s,actor);
        if ("STAFF_DECLINED".equals(reason) || "STAFF_NOT_ANSWERED".equals(reason))
            throw new BusinessRuleException("MEDIA_RESERVED_END_REASON");
        if(actor.role()!=Role.ADMIN&&(s.getStaff()==null||!s.getStaff().getAccountId().equals(actor.accountId())))
            throw new AccessDeniedException("Only the assigned staff or Admin can end this call");
        if(s.open())finish(s,ENDED,reason);return view(s);
    }
    /** Separate scheduler thread; media cleanup cannot delay job/dispatch schedulers. */
    public void maintain() {
        if(!properties.isEnabled())return;
        for(var s:sessions.findTop100ByActiveRobotIdIsNotNullOrderByCreatedAtDesc()) {
            if(s.getStaff()!=null&&(s.getStaff().getStatus()!=AccountStatus.ACTIVE||s.getStaff().isMustChangePassword()
                    ||!Set.of(Role.STAFF,Role.ADMIN).contains(s.getStaff().getRole())
                    ||!Objects.equals(s.getStaffTokenVersion(),s.getStaff().getTokenVersion())))finish(s,ENDED,"STAFF_ACCESS_REVOKED");
            else if(s.getIncident()!=null&&(s.getIncident().getArchivedAt()!=null||Set.of(EmergencyIncidentStatus.CLOSED,
                    EmergencyIncidentStatus.RESOLVED,EmergencyIncidentStatus.FALSE_ALARM).contains(s.getIncident().getStatus())))
                finish(s,ENDED,"INCIDENT_CLOSED");
            else if(!s.getExpiresAt().isAfter(now()))finish(s,EXPIRED,"SESSION_EXPIRED");
            else if(s.getState()==RINGING && !s.getCreatedAt().plusSeconds(properties.getRingTimeoutSec()).isAfter(now()))
                finish(s,EXPIRED,"STAFF_NOT_ANSWERED");
            else if(s.getAcceptedAt()!=null && Optional.ofNullable(s.getDeviceSeenAt()).orElse(s.getAcceptedAt())
                    .plusSeconds(properties.getDeviceTimeoutSec()).isBefore(now()))finish(s,FAILED,"DEVICE_MEDIA_TIMEOUT");
            else if(s.getReconnectStartedAt()!=null&&s.getReconnectStartedAt().plusSeconds(30).isBefore(now()))
                finish(s,FAILED,"MEDIA_RECONNECT_TIMEOUT");
        }
        for(var s:sessions.findTop20ByCleanupPendingTrueOrderByEndedAtAsc()) {
            try {livekit.deleteRoom(s);s.setCleanupPending(false);}
            catch(RuntimeException ignored) {break;} // Retry on the next pass; no token or patient data in logs.
        }
        events.heartbeat();
    }
    private Credentials credentials(MediaSession s,String identity,boolean device) {
        livekit.createRoom(s); // auto_create=false prevents a closed room being recreated with an old JWT.
        return new Credentials(properties.getUrl(),s.room(),identity,livekit.join(s,identity,device),
                s.getExpiresAt(),view(s),640,480,15,700000);
    }
    private MediaSession newSession(Robot robot,EmergencyIncident incident,MediaSession.Mode mode) {
        var s=new MediaSession();s.setRobot(robot);s.setIncident(incident);s.setActiveRobotId(robot.getRobotId());
        s.setMode(mode);s.setState(RINGING);s.setCreatedAt(now());s.setExpiresAt(now().plusSeconds(properties.getSessionMaxSec()));return s;
    }
    private void stopForAssist(MediaSession s) {
        if(s.getMode()!=MediaSession.Mode.ASSIST)return;
        // Conversation ownership is independent of the incident. Suspend an
        // interruptible patrol, never cancel a foreground task merely because
        // a staff member accepted the call.
        patrolInterruptions.hold(s.getRobot().getRobotId(), "MEDIA", s.getSessionId());
    }
    private void requireAssistStopped(MediaSession s) {
        if(s.getMode()!=MediaSession.Mode.ASSIST)return;
        for(var job:jobs.findByRobotRobotIdAndStatusIn(s.getRobot().getRobotId(),
                List.of(JobStatus.ACCEPTED,JobStatus.RUNNING,JobStatus.SUSPENDING,JobStatus.RECOVERY_REQUIRED))) {
            if(job.getStatus()==JobStatus.RECOVERY_REQUIRED || job.getStatus()==JobStatus.SUSPENDING
                    || com.mediassistrover.backend.service.PatrolWorkflowService.isPatrol(job.getWorkflow()))
                throw new BusinessRuleException("MEDIA_ROBOT_STOP_PENDING");
            var step=job.getSelectedJobStep();
            if(step!=null && Set.of(JobStepStatus.PENDING,JobStepStatus.RUNNING,JobStepStatus.RETRYING).contains(step.getStatus())
                    && Set.of("MOVE","CONTROL_HARDWARE").contains(step.getStepTypeSnapshot()))
                throw new BusinessRuleException("MEDIA_ROBOT_STOP_PENDING");
        }
    }
    private void requireDeviceListener(UUID robotId) {
        if(!events.isListening(robotId))throw new BusinessRuleException("MEDIA_DEVICE_NOT_CONNECTED");
    }
    private void incidentOpen(EmergencyIncident i) {
        if(i.getArchivedAt()!=null||Set.of(EmergencyIncidentStatus.RESOLVED,EmergencyIncidentStatus.CLOSED,EmergencyIncidentStatus.FALSE_ALARM).contains(i.getStatus()))
            throw new BusinessRuleException("MEDIA_INCIDENT_ALREADY_CLOSED");
    }
    private void requireOpen(MediaSession s) {
        if(!s.open()||!s.getExpiresAt().isAfter(now()))throw new BusinessRuleException("MEDIA_SESSION_CLOSED");
        if(s.getIncident()!=null) {
            incidentOpen(s.getIncident());
            if(s.getIncident().isSuspectedFall() && s.getMode()!=MediaSession.Mode.MONITOR)
                throw new BusinessRuleException("MEDIA_FALL_REVIEW_REQUIRES_MONITOR");
        }
    }
    private boolean canRead(MediaSession s,AccountPrincipal actor) {
        if(actor.role()==Role.ADMIN)return true;
        if(s.getIncident()!=null&&s.getIncident().isRoutedSos())
            return s.getIncident().isSosResponder(actor.accountId());
        // Current staff may already start a manual monitor on any robot;
        // joining its existing video avoids opening a second publication.
        if(s.getIncident()==null&&s.getMode()==MediaSession.Mode.MONITOR)return true;
        return s.getStaff()!=null&&s.getStaff().getAccountId().equals(actor.accountId())
                || s.getIncident()!=null&&staffScope.canAccessIncident(s.getIncident(),actor);
    }
    private void requireSosResponder(EmergencyIncident incident, AccountPrincipal actor) {
        if (incident == null || !incident.isRoutedSos()) return;
        if (incident.isSuspectedFall() && actor.role() == Role.ADMIN) return;
        boolean allowed = incident.getSosResponder() == null ? actor.role() == Role.ADMIN
                : incident.isSosResponder(actor.accountId());
        if (!allowed) throw new AccessDeniedException("Only the designated SOS responder can take this call");
    }
    private void requireRead(MediaSession s,AccountPrincipal actor) {
        staffScope.requireCurrentStaffOrAdmin(actor);
        if(!canRead(s,actor))throw new AccessDeniedException("Media session is outside this Staff scope");
    }
    private void requireOwner(MediaSession s,UUID robot) {
        if(!s.getRobot().getRobotId().equals(robot))throw new AccessDeniedException("Media session belongs to another robot");
    }
    private MediaSession require(UUID id) {return sessions.findById(id).orElseThrow(()->new ResourceNotFoundException("Media session not found"));}
    private MediaSession locked(UUID id) {return sessions.lockById(id).orElseThrow(()->new ResourceNotFoundException("Media session not found"));}
    private Instant now(){return Instant.now(clock);}
    private View view(MediaSession s) {return new View(s.getSessionId(),s.getRobot().getRobotId(),s.getIncident()==null?null:s.getIncident().getIncidentId(),
            s.getStaff()==null?null:s.getStaff().getAccountId(),s.getMode(),s.getState(),s.getCreatedAt(),s.getExpiresAt(),s.getDeviceSeenAt(),s.getEndedAt(),s.getEndReason());}
    private void finish(MediaSession s,MediaSession.State state,String reason) {
        s.setState(state);s.setActiveRobotId(null);s.setEndedAt(now());s.setEndReason(reason);s.setCleanupPending(true);
        if(s.getMode()==MediaSession.Mode.ASSIST)
            patrolInterruptions.release(s.getRobot().getRobotId(), "MEDIA", s.getSessionId());
        notifyAfterCommit(s);
    }
    private void notifyAfterCommit(MediaSession s) {
        publishAfterCommit(s.getRobot().getRobotId(), new Event(properties.isEnabled(),view(s)));
    }
    public void incidentChanged(EmergencyIncident incident) {
        if (incident.getRobot() != null && incident.supportsResponderConfirmation())
            publishAfterCommit(incident.getRobot().getRobotId(), Map.of("refresh", true));
    }
    private void publishAfterCommit(UUID robot, Object event) {
        if(TransactionSynchronizationManager.isSynchronizationActive())TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
            @Override public void afterCommit(){events.publish(robot,event);}
        });else events.publish(robot,event);
    }
}
