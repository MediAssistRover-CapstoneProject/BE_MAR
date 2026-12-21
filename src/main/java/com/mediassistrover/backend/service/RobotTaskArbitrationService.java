package com.mediassistrover.backend.service;

import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.media.*;
import com.mediassistrover.backend.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;

/** Durable task admission: a queued foreground job may request a patrol's confirmed handoff. */
@Service @RequiredArgsConstructor
public class RobotTaskArbitrationService {
    private static final Set<EmergencyIncidentStatus> OPEN_INCIDENTS = Set.of(EmergencyIncidentStatus.OPEN,
            EmergencyIncidentStatus.ACKNOWLEDGED, EmergencyIncidentStatus.IN_PROGRESS);
    private final JobRepository jobs;
    private final JobSuspensionHoldRepository holds;
    private final JobSuspensionService suspension;
    private final VoiceInteractionRepository voices;
    private final EmergencyIncidentRepository incidents;
    private final MediaSessionRepository media;
    private final OrchestrationWorkService wakeups;
    private final RobotRepository robots;
    private final NavigationSessionService navigation;
    private final AlertRepository alerts;
    private final PatrolWorkflowService patrol;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<RobotBatteryPolicyService> batteryPolicy;

    /** Caller owns the Job row; a scheduled template pins its verified live session on admission. */
    public boolean canStart(Job candidate) {
        if (candidate.getRobot() == null || candidate.getStatus() != JobStatus.QUEUED) return false;
        UUID robotId = candidate.getRobot().getRobotId();
        // Caller owns the Job row; serialize admission on the Robot before checking all owners.
        Robot robot=robots.findByIdForUpdate(robotId).orElse(null);
        if(robot==null || robot.getStatus()!=RobotStatus.IDLE)return false;
        if(!RobotBatteryPolicyService.isReturn(candidate) && batteryPolicy!=null && batteryPolicy.getObject().foregroundBlocked(robotId))return false;
        if(candidate.getInputJson()!=null && candidate.getInputJson().hasNonNull("navigation_session_id")) {
            if(candidate.getMap()==null)return false;
            try {
                navigation.requireReadyContext(robotId,UUID.fromString(candidate.getInputJson().path("navigation_session_id").asText()),candidate.getMap().getMapId());
            } catch(com.mediassistrover.backend.exception.BusinessRuleException | IllegalArgumentException unavailable) {return false;}
        }
        var owners = jobs.findByRobotRobotIdAndStatusIn(robotId, JobOccupancyPolicy.NON_TERMINAL);
        if (owners.stream().anyMatch(j -> !j.getJobId().equals(candidate.getJobId())
                && (JobOccupancyPolicy.EXECUTING.contains(j.getStatus()) || j.stopOutstanding()))) return false;
        if (owners.stream().anyMatch(j -> j.getStatus() == JobStatus.SUSPENDED
                && NormalMoveFallPolicy.eligible(j, j.getSelectedJobStep()) && suspension.hasHolds(j))) return false;
        boolean suspendedPatrol = owners.stream().anyMatch(j -> JobOccupancyPolicy.patrol(j)
                && j.getStatus() == JobStatus.SUSPENDED);
        if (suspendedPatrol && JobOccupancyPolicy.patrol(candidate)) return false;
        if (owners.stream().filter(j -> j.getStatus() == JobStatus.QUEUED && j.getCancelRequestedAt() == null)
                .filter(j -> !suspendedPatrol || !JobOccupancyPolicy.unstartedPatrolIntent(j))
                .min(priorityOrder()).filter(j -> !j.getJobId().equals(candidate.getJobId())).isPresent()) return false;
        if (media.findByActiveRobotId(robotId).filter(s -> s.getMode() == MediaSession.Mode.ASSIST).isPresent()) return false;
        boolean emergency = emergency(candidate);
        if (!emergency && !voices.findByRobotRobotIdAndStatus(robotId, VoiceInteractionStatus.ACTIVE).isEmpty()) return false;
        if (!emergency && !incidents.findByRobotRobotIdAndStatusInAndArchivedAtIsNull(robotId, OPEN_INCIDENTS).isEmpty()) return false;
        if (!emergency && alerts.existsActiveRestrictedByRobotId(robotId)) return false;
        if (!JobOccupancyPolicy.patrol(candidate)) return true;
        if (suspension.hasHolds(candidate)) return false;
        try {
            var map = PatrolWorkflowService.isTemplate(candidate.getWorkflow())
                    ? patrol.readyMap(candidate.getWorkflow(), robot, candidate.getPriority(), candidate.getJobId(), patrol.templateJobInputs(candidate))
                    : patrol.readyMap(candidate.getWorkflow(), robot, candidate.getPriority(), candidate.getJobId());
            if (map == null || candidate.getMap() == null || !map.getMapId().equals(candidate.getMap().getMapId())) return false;
            var context = candidate.getContextJson();
            boolean mapUnchanged = context == null || !context.hasNonNull("patrol_map_asset_hash")
                    || map.getAssetHash().equalsIgnoreCase(context.path("patrol_map_asset_hash").asText())
                    && map.getFrameId().equals(context.path("patrol_map_frame_id").asText());
            if (!mapUnchanged) return false;
            if (PatrolWorkflowService.isTemplate(candidate.getWorkflow())
                    && !candidate.getInputJson().hasNonNull("navigation_session_id")) {
                // Schedules choose destinations ahead of time; pin their current, verified session only at admission.
                var session = navigation.current(robotId);
                if (session == null) return false;
                navigation.requireReadyContext(robotId, session.getSessionId(), map.getMapId());
                ((com.fasterxml.jackson.databind.node.ObjectNode) candidate.getInputJson())
                        .put("navigation_session_id", session.getSessionId().toString());
            }
            return true;
        } catch (com.mediassistrover.backend.exception.BusinessRuleException
                 | com.mediassistrover.backend.exception.ResourceNotFoundException unavailable) {
            return false;
        }
    }

    public boolean yieldingPatrol(Robot robot, int priority) {
        if (robot == null || !Set.of(RobotStatus.IDLE, RobotStatus.BUSY).contains(robot.getStatus())) return false;
        var owners = jobs.findByRobotRobotIdAndStatusIn(robot.getRobotId(), JobOccupancyPolicy.NON_TERMINAL);
        boolean patrol=owners.stream().anyMatch(j -> JobOccupancyPolicy.yieldable(j, priority));
        return patrol && owners.stream().allMatch(j -> JobOccupancyPolicy.yieldable(j, priority)
                || !JobOccupancyPolicy.patrol(j) && j.getStatus()==JobStatus.QUEUED);
    }

    @Transactional
    public void reconcileRobot(UUID robotId) {
        // Lock all relevant primary rows in the repository's stable order before the robot is locked.
        var all = jobs.lockRobotJobs(robotId, JobOccupancyPolicy.NON_TERMINAL);
        var patrols = all.stream().filter(JobOccupancyPolicy::patrol).toList();
        if (patrols.isEmpty()) return;
        for (Job patrol : patrols) {
            if (patrol.getCancelRequestedAt() != null || patrol.getStatus() == JobStatus.RECOVERY_REQUIRED) continue;
            for (Job foreground : all) {
                if (foreground.getJobId().equals(patrol.getJobId()) || JobOccupancyPolicy.patrol(foreground)) continue;
                if (foreground.getPriority() > patrol.getPriority() && foreground.getCancelRequestedAt() == null)
                    suspension.request(patrol, "JOB", foreground.getJobId());
            }
            for (var hold : holds.findByJobJobIdOrderByCreatedAt(patrol.getJobId())) {
                if (hold.getReleasedAt() != null) continue;
                boolean released = switch (hold.getSource()) {
                    case "JOB" -> jobs.findById(hold.getSourceId()).map(j -> !JobOccupancyPolicy.NON_TERMINAL.contains(j.getStatus())).orElse(true);
                    default -> false; // Event-source reconciliation and authorized requests own other reasons.
                };
                if (released) suspension.release(patrol, hold.getSource(), hold.getSourceId());
            }
            // Event facts are checked here as well as via durable source holds; an event callback may still be pending.
            if (patrol.getStatus() == JobStatus.SUSPENDED && !robotEventHeld(robotId)) suspension.tryResume(patrol);
        }
        all.stream().filter(j -> j.getStatus() == JobStatus.QUEUED).sorted(priorityOrder()).forEach(wakeups::request);
    }

    public boolean robotEventHeld(UUID robotId) {
        return robotSafetyHeld(robotId) || !voices.findByRobotRobotIdAndStatus(robotId, VoiceInteractionStatus.ACTIVE).isEmpty();
    }

    /** Voice is cancellable by the battery policy; these independent safety sources are not. */
    public boolean robotSafetyHeld(UUID robotId) {
        return media.findByActiveRobotId(robotId).filter(s -> s.getMode() == MediaSession.Mode.ASSIST).isPresent()
                || !incidents.findByRobotRobotIdAndStatusInAndArchivedAtIsNull(robotId, OPEN_INCIDENTS).isEmpty()
                || alerts.existsActiveRestrictedByRobotId(robotId);
    }

    /** Recheck at publication, including source commits whose after-commit listener is waiting on this Job. */
    public boolean patrolPublicationBlocked(Job job) {
        if (job != null && job.getRobot() != null && job.getSuspendedMapAssetHash() != null
                && NormalMoveFallPolicy.eligible(job, job.getSelectedJobStep())
                && job.getSelectedJobStep().getResumedFromJobStepId() != null)
            return suspension.hasHolds(job) || robotEventHeld(job.getRobot().getRobotId());
        if(!JobOccupancyPolicy.patrol(job) || job.getRobot()==null)return false;
        UUID robotId=job.getRobot().getRobotId();
        return robotEventHeld(robotId) || jobs.findByRobotRobotIdAndStatusIn(robotId,Set.of(JobStatus.QUEUED)).stream()
                .anyMatch(other->!other.getJobId().equals(job.getJobId()) && other.getCancelRequestedAt()==null
                        && !JobOccupancyPolicy.unstartedPatrolIntent(other) && other.getPriority()>job.getPriority());
    }

    static Comparator<Job> priorityOrder() {
        return Comparator.comparingInt(Job::getPriority).reversed()
                .thenComparing(Job::getQueuedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(Job::getJobId);
    }
    private static boolean emergency(Job job) {
        return job.getWorkflow() != null && Set.of("EMERGENCY", "FALL_DETECTION_RESPONSE")
                .contains(job.getWorkflow().getServiceType().toUpperCase(Locale.ROOT));
    }
}
