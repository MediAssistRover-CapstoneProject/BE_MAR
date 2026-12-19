package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mediassistrover.backend.dto.job.request.JobRequests.*;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Clock;
import java.util.*;

/** Close one Job through the same durable cancellation and reconciliation paths used by MQTT. */
@Service @RequiredArgsConstructor
public class JobCloseService {
    public record CloseRequest(@NotBlank @Size(max=1000) String reason, Boolean cargoRecoveryConfirmed) {
        // Omitting this flag only asks for a stop. A reason never asserts custody.
        public CloseRequest { cargoRecoveryConfirmed=Boolean.TRUE.equals(cargoRecoveryConfirmed); }
    }
    public enum Motion { STOPPED, STOPPING, UNKNOWN, NOT_REQUIRED }
    public enum Cargo { LOADED, WAITING_STAFF, RECOVERED, CLEAR }
    public enum Action { WAIT_STOP, CONFIRM_CARGO_RECOVERY, WAIT_PI, REVIEW_OPERATION, NONE }
    public record State(UUID jobId,JobStatus jobStatus,JobStopStatus stopStatus,Motion motionStatus,
                        Cargo cargoStatus,Action nextAction,boolean closed,boolean mqttPending) {}
    private final JobRepository jobs;
    private final JobEventRepository events;
    private final RobotCommandOutboxRepository commands;
    private final StaffOperationalScopePolicy scope;
    private final DeliverySosHandoverService sos;
    private final DeliveryReleasePolicy delivery;
    private final JobCancellationService cancellations;
    private final JobService service;
    private final ObjectMapper json;
    private final Clock clock;

    private static boolean held(Job job) {
        return job.getStatus()==JobStatus.RECOVERY_REQUIRED || job.stopOutstanding();
    }

    @Transactional(readOnly=true)
    public State status(UUID id,AccountPrincipal principal) {
        Job job=jobs.findById(id).orElseThrow(()->new ResourceNotFoundException("Job not found"));
        if(!scope.canAccessJob(job,principal) && !sos.canRecoverCargo(job,principal))
            throw new AccessDeniedException("Job outside operational scope");
        return describe(job);
    }

    @Transactional
    public State close(UUID id,String key,CloseRequest request,AccountPrincipal principal,RequestMetadata metadata) {
        Job job=jobs.lockById(id).orElseThrow(()->new ResourceNotFoundException("Job not found"));
        Account actor=scope.requireCurrentStaffOrAdmin(principal);
        boolean normal=scope.canAccessJob(job,principal);
        if(!normal && !request.cargoRecoveryConfirmed())throw new AccessDeniedException("Job outside operational scope");
        // Lock serializes clicks from app/web. Keep the intent in the audit stream in the same transaction.
        // Matching retries only read current state. Never defer a cargo attestation until another visit.
        var body=json.valueToTree(request);
        var previous=events.findByJobJobIdAndEventType(id,"JOB_CLOSE_REQUESTED").stream()
                .filter(e->key.equals(e.getCorrelationKey()) && e.getActorAccount()!=null
                        && actor.getAccountId().equals(e.getActorAccount().getAccountId())).findFirst();
        if(previous.isPresent()) {
            if(!body.equals(previous.get().getEventDataJson()))throw new ConflictException("Close key already used for another request");
            return describe(job);
        }
        // A successful handover removes SOS eligibility. An identical retry
        // by that same actor can still read the outcome above.
        if(!normal && !sos.canRecoverCargo(job,principal))throw new AccessDeniedException("Job outside operational scope");
        var state=describe(job);
        if(state.closed())return state;
        String before=job.getStatus().name();
        if(request.cargoRecoveryConfirmed()) {
            if(state.nextAction()!=Action.CONFIRM_CARGO_RECOVERY)
                throw new BusinessRuleException("Refresh close status. Confirm cargo only after the stopped return is eligible");
            // The policy re-reads the live session under lock and checks idle, journal, odometry and all commands.
            var outcome=job.getStatus()==JobStatus.FAILED ? ReconcileOutcome.RESUME_AS_FAILED : ReconcileOutcome.CONFIRM_CANCELLED;
            service.reconcile(id,new ReconcileJobRequest(request.reason(),outcome,
                    new DeliveryRecoveryConfirmation(true,true,true)),principal,metadata);
        } else {
            if(job.getStatus()!=JobStatus.FAILED && job.getStatus()!=JobStatus.SUCCEEDED)
                cancellations.cancel(job,actor,request.reason(),metadata,actor.getRole()==Role.ADMIN);
        }
        var now=clock.instant();
        events.save(JobEvent.builder().jobEventId(UUID.randomUUID()).job(job).robot(job.getRobot())
                .actorAccount(actor).producerType(JobEventProducerType.valueOf(actor.getRole().name()))
                .producerSessionId(UUID.randomUUID()).sequenceNo(1).correlationKey(key).eventType("JOB_CLOSE_REQUESTED")
                .statusScope("JOB").previousStatus(before).newStatus(job.getStatus().name()).eventDataJson(body)
                .occurredAt(now).receivedAt(now).persistedAt(now).build());
        return describe(job);
    }

    State describe(Job job) {
        boolean terminal=Set.of(JobStatus.CANCELLED,JobStatus.FAILED,JobStatus.SUCCEEDED).contains(job.getStatus());
        boolean hold=held(job);
        boolean loaded=delivery.requiresReconciliation(job);
        boolean pendingCargo=hold && loaded;
        Cargo cargo=pendingCargo?Cargo.WAITING_STAFF:loaded?Cargo.LOADED:delivery.cleared(job)?Cargo.RECOVERED:Cargo.CLEAR;
        var history=commands.findByJobIdOrderByCreatedAt(job.getJobId());
        boolean pending=!delivery.settled(job,history);
        boolean hasStop=history.stream().anyMatch(c->c.getSendAttempts()>0 && Boolean.TRUE.equals(c.getPhysicalStopConfirmed()));
        boolean physical=history.stream().anyMatch(c->c.getSendAttempts()>0);
        boolean closed=terminal && !hold && !pending && !loaded;
        Motion motion=pending?(job.getStopStatus()==JobStopStatus.PENDING ? Motion.STOPPING:Motion.UNKNOWN)
                : hasStop || job.getStopStatus()==JobStopStatus.CONFIRMED ? Motion.STOPPED :
                  !physical || closed ? Motion.NOT_REQUIRED : Motion.UNKNOWN;
        Action next=Action.NONE;
        if(pending) next=job.getStopStatus()==JobStopStatus.PENDING?Action.WAIT_STOP:Action.REVIEW_OPERATION;
        else if(pendingCargo) {
            if(commands.existsUnreconciledByJobId(job.getJobId()))next=Action.REVIEW_OPERATION;
            else if(!delivery.canConfirm(job))next=Action.WAIT_PI;
            else { next=Action.CONFIRM_CARGO_RECOVERY; motion=Motion.STOPPED; }
        } else if(hold || terminal && loaded) next=job.getStopStatus()==JobStopStatus.PENDING ? Action.WAIT_STOP:Action.REVIEW_OPERATION;
        return new State(job.getJobId(),job.getStatus(),job.getStopStatus(),motion,cargo,next,closed,pending);
    }
}
