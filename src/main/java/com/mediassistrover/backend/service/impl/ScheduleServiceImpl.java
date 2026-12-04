package com.mediassistrover.backend.service.impl;
import com.mediassistrover.backend.dto.schedule.request.ScheduleRequests.ScheduleCreateRequest;
import com.mediassistrover.backend.dto.schedule.response.ScheduleResponse;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.*;
import com.mediassistrover.backend.mapper.RequestJobMapper;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.service.*;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import com.mediassistrover.backend.validation.WorkflowExecutionReadiness;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.*;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;

@Service @RequiredArgsConstructor @Transactional(readOnly=true)
public class ScheduleServiceImpl implements ScheduleService {
    private record DueCursor(Instant fireAt, UUID scheduleId) { }
    private volatile DueCursor dueCursor;
    private static final Set<String> STAFF_SERVICE_TYPES=Set.of("INFORMATION","NAVIGATION","ESCORT","DELIVERY");
    private final ScheduleRepository repository; private final WorkflowRepository workflowRepository;
    private final RobotRepository robotRepository; private final AccountRepository accountRepository;
    private final JobExecutionService jobExecutionService; private final RequestJobMapper mapper;
    private final AuditService auditService; private final Clock clock;
    private final StaffOperationalScopePolicy staffScope; private final WorkflowExecutionReadiness readiness;
    private final ScheduleHardDeleteService scheduleDelete;
    private final PatrolWorkflowService patrol;
    private final PatrolRouteService patrolRoutes;
    @Override @Transactional public ScheduleResponse create(ScheduleCreateRequest r, AccountPrincipal actor, RequestMetadata md) {
        Account owner = staffScope.requireCurrentStaffOrAdmin(actor);
        if (repository.existsByScheduleCodeIgnoreCase(r.scheduleCode())) throw new ConflictException("Schedule code already exists");
        validateShape(r);
        if (!r.inputTemplateJson().isObject()) throw new BusinessRuleException("inputTemplateJson must be a JSON object");
        Workflow workflow = workflowRepository.findById(r.workflowId())
                .orElseThrow(() -> new ResourceNotFoundException("Workflow not found: " + r.workflowId()));
        requireUsableWorkflow(workflow, actor, r.robotId());
        if (actor.role() == Role.STAFF && PatrolWorkflowService.isTemplate(workflow)
                && !patrolRoutes.matchesSavedRoute(workflow.getWorkflowId(), r.inputTemplateJson())) {
            throw new BusinessRuleException("Staff patrols require a route saved by an administrator");
        }
        Robot robot = r.robotId() == null ? null : robotRepository.findById(r.robotId())
                .orElseThrow(() -> new ResourceNotFoundException("Robot not found: " + r.robotId()));
        patrol.validateScheduledRoute(workflow, robot, r.priority(), r.intervalSec(), r.inputTemplateJson());
        Schedule schedule = repository.save(Schedule.builder().workflow(workflow).robot(robot).createdByAccount(owner)
                .scheduleCode(r.scheduleCode()).scheduleName(r.scheduleName()).scheduleType(r.scheduleType())
                .timezone(r.timezone()).startsAt(r.startsAt()).endsAt(r.endsAt()).intervalSec(r.intervalSec())
                .cronExpression(r.cronExpression()).inputTemplateJson(r.inputTemplateJson()).priority(r.priority())
                .misfirePolicy(r.misfirePolicy()).status(ScheduleStatus.PAUSED).build());
        audit(actor, "SCHEDULE_CREATED", schedule, md);
        return mapper.toResponse(schedule);
    }
    @Override public ScheduleResponse get(UUID id,boolean includeDeleted,AccountPrincipal a){Schedule s=schedule(id);scope(s,a);if(!includeDeleted&&s.getStatus()==ScheduleStatus.RETIRED)throw new ResourceNotFoundException("Schedule not found: "+id);return mapper.toResponse(s);}
    @Override public Page<ScheduleResponse> list(ScheduleStatus status,boolean includeDeleted,AccountPrincipal a,Pageable p){staffScope.requireCurrentStaffOrAdmin(a);if(includeDeleted&&a.role()!=Role.ADMIN)throw new AccessDeniedException("includeDeleted requires ADMIN");Page<Schedule> page;if(a.role()==Role.ADMIN)page=status==null?(includeDeleted?repository.findAll(p):repository.findByStatusNot(ScheduleStatus.RETIRED,p)):repository.findByStatus(status,p);else page=status==null?repository.findByCreatedByAccountAccountIdAndStatusNot(a.accountId(),ScheduleStatus.RETIRED,p):repository.findByCreatedByAccountAccountIdAndStatus(a.accountId(),status,p);return page.map(mapper::toResponse);}
    @Override @Transactional public ScheduleResponse activate(UUID id, AccountPrincipal actor, RequestMetadata md) {
        Schedule schedule = schedule(id);
        scope(schedule, actor);
        Robot robot = schedule.getRobot();
        UUID robotId = robot == null ? null : robot.getRobotId();
        if (PatrolWorkflowService.isPatrol(schedule.getWorkflow()) && !patrolOwnerAllowed(schedule)) {
            throw new AccessDeniedException("Schedule owner lacks patrol permission for this robot");
        }
        if (schedule.getStatus() == ScheduleStatus.ACTIVE) return mapper.toResponse(schedule);
        if (schedule.getStatus() == ScheduleStatus.RETIRED) throw new BusinessRuleException("RETIRED schedule cannot be activated");
        requireUsableWorkflow(schedule.getWorkflow(), actor, robotId);
        readiness.requireReady(schedule.getWorkflow());
        patrol.validateScheduledRoute(schedule.getWorkflow(), robot, schedule.getPriority(),
                schedule.getIntervalSec(), schedule.getInputTemplateJson());
        Instant now = Instant.now(clock);
        if (schedule.getEndsAt() != null && !schedule.getEndsAt().isAfter(now)) {
            throw new BusinessRuleException("Schedule window has already ended");
        }
        if (robotId != null && !PatrolWorkflowService.isPatrol(schedule.getWorkflow())
                && repository.existsActiveRobotCollision(robotId, schedule.getStartsAt(), schedule.getEndsAt(), id)) {
            throw new ConflictException("Robot already has an overlapping ACTIVE schedule");
        }
        schedule.setStatus(ScheduleStatus.ACTIVE);
        schedule.setNextRunAt(firstRun(schedule, now));
        if (schedule.getNextRunAt() == null) schedule.setStatus(ScheduleStatus.RETIRED);
        audit(actor, "SCHEDULE_ACTIVATED", schedule, md);
        return mapper.toResponse(schedule);
    }
    @Override @Transactional public ScheduleResponse pause(UUID id,AccountPrincipal a,RequestMetadata md){Schedule s=schedule(id);scope(s,a);if(s.getStatus()==ScheduleStatus.PAUSED)return mapper.toResponse(s);if(s.getStatus()!=ScheduleStatus.ACTIVE)throw new BusinessRuleException("Only ACTIVE schedule can be paused");s.setStatus(ScheduleStatus.PAUSED);s.setNextRunAt(null);audit(a,"SCHEDULE_PAUSED",s,md);return mapper.toResponse(s);}
    @Override @Transactional public ScheduleResponse retire(UUID id,String reason,AccountPrincipal a,RequestMetadata md){Schedule s=schedule(id);scope(s,a);if(s.getStatus()==ScheduleStatus.RETIRED)return mapper.toResponse(s);ScheduleStatus before=s.getStatus();s.setStatus(ScheduleStatus.RETIRED);s.setNextRunAt(null);auditService.record(account(a.accountId()),"SCHEDULE_RETIRED","Schedule",id,Map.of("status",before.name()),Map.of("status","RETIRED","reason",reason),md);return mapper.toResponse(s);}
    @Override @Transactional public ScheduleResponse restore(UUID id,String reason,AccountPrincipal a,RequestMetadata md){Schedule s=schedule(id);scope(s,a);if(s.getStatus()!=ScheduleStatus.RETIRED)throw new BusinessRuleException("Only RETIRED schedule can be restored");s.setStatus(ScheduleStatus.PAUSED);s.setNextRunAt(null);auditService.record(account(a.accountId()),"SCHEDULE_RESTORED","Schedule",id,Map.of("status","RETIRED"),Map.of("status","PAUSED","reason",reason),md);return mapper.toResponse(s);}
    @Override public com.mediassistrover.backend.dto.common.DeletionContracts.DeletionImpactResponse deletionImpact(UUID id,AccountPrincipal a){Schedule s=schedule(id);scope(s,a);return scheduleDelete.impact(id);}
    @Override @Transactional public com.mediassistrover.backend.dto.common.DeletionContracts.HardDeleteResponse forceDelete(UUID id,String reason,AccountPrincipal a,RequestMetadata md){Schedule s=schedule(id);scope(s,a);if(a.role()!=Role.ADMIN)throw new AccessDeniedException("Only ADMIN can hard-delete schedules");var result=scheduleDelete.delete(id);auditService.record(account(a.accountId()),"SCHEDULE_FORCE_DELETED","Schedule",id,null,Map.of("reason",reason,"deleted",result.deleted()),md);return result;}
    @Override
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public int runDue(Instant now, int batchSize) {
        var page = PageRequest.of(0, batchSize);
        var cursor = dueCursor;
        List<Schedule> due = cursor == null ? repository.lockDue(now, page)
                : repository.lockDueAfter(now, cursor.fireAt(), cursor.scheduleId(), page);
        if (due.isEmpty() && cursor != null) due = repository.lockDue(now, page);
        // Rotate bounded scans so an unchanged blocked ONCE occurrence cannot starve later rows.
        if (!due.isEmpty()) {
            var last = due.getLast();
            dueCursor = new DueCursor(last.getNextRunAt(), last.getScheduleId());
        }
        int count = 0;
        for (Schedule schedule : due) {
            Instant fire = schedule.getNextRunAt();
            boolean isPatrol = PatrolWorkflowService.isPatrol(schedule.getWorkflow());
            if (isPatrol && !patrolOwnerAllowed(schedule)) {
                schedule.setStatus(ScheduleStatus.PAUSED);
                schedule.setNextRunAt(null);
                continue;
            }
            Instant activeAt = isPatrol ? now : fire;
            if (schedule.getEndsAt() != null && activeAt.isAfter(schedule.getEndsAt())) {
                schedule.setStatus(ScheduleStatus.RETIRED);
                schedule.setNextRunAt(null);
                continue;
            }
            Job job = jobExecutionService.createForSchedule(schedule, fire, schedule.getInputTemplateJson());
            if (job != null) {
                schedule.setLastRunAt(fire);
                count++;
            }
            // Keep an ONCE intent due until it has a durable job (or its window expires).
            if (isPatrol && job == null && schedule.getScheduleType() == ScheduleType.ONCE) continue;
            // Recurring patrols coalesce missed occurrences rather than accumulating jobs.
            schedule.setNextRunAt(nextRun(schedule, activeAt));
            if (schedule.getScheduleType() == ScheduleType.ONCE || schedule.getNextRunAt() == null) {
                schedule.setStatus(ScheduleStatus.RETIRED);
            }
        }
        return count;
    }
    private void validateShape(ScheduleCreateRequest r){try{ZoneId.of(r.timezone());}catch(Exception e){throw new BusinessRuleException("Invalid IANA timezone");}if(r.endsAt()!=null&&!r.endsAt().isAfter(r.startsAt()))throw new BusinessRuleException("endsAt must be after startsAt");switch(r.scheduleType()){case ONCE->{if(r.intervalSec()!=null||r.cronExpression()!=null)throw new BusinessRuleException("ONCE cannot define interval or cron");}case INTERVAL->{if(r.intervalSec()==null||r.cronExpression()!=null)throw new BusinessRuleException("INTERVAL requires intervalSec only");}case CRON->{if(r.cronExpression()==null||r.intervalSec()!=null)throw new BusinessRuleException("CRON requires cronExpression only");try{CronExpression.parse(r.cronExpression());}catch(Exception e){throw new BusinessRuleException("Invalid cron expression");}}}}
    private Instant firstRun(Schedule s,Instant now){if(s.getStartsAt().isAfter(now))return s.getScheduleType()==ScheduleType.CRON?nextRun(s,s.getStartsAt().minusNanos(1)):s.getStartsAt();return s.getMisfirePolicy()==MisfirePolicy.FIRE_ONCE?now:nextRun(s,now);}
    private Instant nextRun(Schedule s,Instant after){return switch(s.getScheduleType()){case ONCE->null;case INTERVAL->after.plusSeconds(s.getIntervalSec());case CRON->{ZonedDateTime next=CronExpression.parse(s.getCronExpression()).next(after.atZone(ZoneId.of(s.getTimezone())));yield next==null?null:next.toInstant();}};}
    private void scope(Schedule s,AccountPrincipal a){staffScope.requireScheduleAccess(s,a);}
    private void requireUsableWorkflow(Workflow workflow, AccountPrincipal actor, UUID robotId) {
        if (workflow.getStatus() != WorkflowStatus.PUBLISHED || !workflow.isAcceptsNewJobs()) {
            throw new BusinessRuleException("Schedule requires a published workflow accepting jobs");
        }
        if (actor.role() != Role.STAFF) return;
        if (PatrolWorkflowService.isPatrol(workflow)) {
            if (!hasPatrolGrant(staffScope.requireCurrentStaffOrAdmin(actor), robotId)) {
                throw new AccessDeniedException("Patrol permission is required for this robot");
            }
            return;
        }
        if (!STAFF_SERVICE_TYPES.contains(workflow.getServiceType().toUpperCase(Locale.ROOT))) {
            throw new AccessDeniedException("Workflow service type is not available to Staff schedules");
        }
        if (robotId != null) throw new BusinessRuleException("Staff schedules use server-side robot selection");
    }
    private boolean patrolOwnerAllowed(Schedule schedule) {
        Account owner = schedule.getCreatedByAccount();
        // Historical system/admin schedules retain their existing authorization.
        if (owner == null || owner.getRole() == Role.ADMIN) return true;
        return schedule.getRobot() != null && hasPatrolGrant(owner, schedule.getRobot().getRobotId());
    }
    private boolean hasPatrolGrant(Account owner, UUID robotId) {
        return robotId != null && owner.getRole() == Role.STAFF && owner.getStatus() == AccountStatus.ACTIVE
                && !owner.isMustChangePassword() && owner.getPatrolScheduleRobotIds().contains(robotId);
    }
    private Schedule schedule(UUID id){return repository.findById(id).orElseThrow(()->new ResourceNotFoundException("Schedule not found: "+id));}
    private Account account(UUID id){return accountRepository.findById(id).orElseThrow(()->new ResourceNotFoundException("Account not found: "+id));}
    private void audit(AccountPrincipal a,String action,Schedule s,RequestMetadata md){auditService.record(account(a.accountId()),action,"Schedule",s.getScheduleId(),null,Map.of("status",s.getStatus().name()),md);}
}
