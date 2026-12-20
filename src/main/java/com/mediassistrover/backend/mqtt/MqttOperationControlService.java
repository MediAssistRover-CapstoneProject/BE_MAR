package com.mediassistrover.backend.mqtt;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.service.*;
import com.mediassistrover.backend.validation.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

/** Caller holds Job lock; cancellation intent and outbox are committed with orchestration work. */
@Service @RequiredArgsConstructor
public class MqttOperationControlService {
    private final RobotCommandOutboxRepository commands;
    private final RobotMqttSessionRepository sessions;
    private final RobotRepository robots;
    private final JobStepRepository steps;
    private final JobTaskRepository tasks;
    private final JobEventRepository events;
    private final MqttSessionRegistry registry;
    private final MqttProperties properties;
    private final MqttJobSafety safety;
    private final MqttContractValidator contracts;
    private final MqttWire wire;
    private final OrchestrationWorkService wakeups;
    private final org.springframework.context.ApplicationEventPublisher updates;
    private final Clock clock;
    private final com.mediassistrover.backend.mapping.MappingLifecycleService mapping;
    private final StepExecutionPolicy executionPolicy;
    private final JobSuspensionService suspension;
    private final JobRepository jobs;
    private final DeliveryReleasePolicy deliveryRelease;
    private static final Set<JobStepStatus> TERMINAL=EnumSet.of(JobStepStatus.SUCCEEDED,JobStepStatus.FAILED,JobStepStatus.TIMED_OUT,JobStepStatus.CANCELLED);
    /** Never infer a stop from a PATH_UNAVAILABLE error, or from absence of an outbox row. */
    public boolean confirmedPatrolStop(Job job, JobStep step) {
        if (job.getRobot()==null || step.getOperationKey()==null || step.getJobStepId()==null) return false;
        var command=commands.findByJobStepId(step.getJobStepId()).orElse(null);
        return confirmedStop(job,step,command) && !commands.existsUnreconciledByJobId(job.getJobId());
    }

    /** A standalone MOVE must have exactly one matching execution, with the original Pi error receipt. */
    public boolean confirmedStandaloneStop(Job job, JobStep step) {
        if (job.getRobot()==null || job.getRobot().getRobotId()==null || job.getJobId()==null
                || step.getOperationKey()==null || step.getJobStepId()==null) return false;
        var history=commands.findByJobIdOrderByCreatedAt(job.getJobId());
        if (history.size()!=1) return false;
        var command=history.getFirst();
        var envelope=command.getResultEnvelopeJson();
        return command.getCommandId()!=null && command.getPayloadJson()!=null && command.getInterruptionReason()==null
                && MqttJobSafety.confirmedMove(job,step,history)
                && envelope!=null && "STEP_ERROR".equals(envelope.path("messageType").asText())
                && envelope.path("payload").equals(step.getErrorDetailsJson());
    }

    private static boolean confirmedStop(Job job, JobStep step, RobotCommandOutbox command) {
        return command!=null && command.getSendAttempts()>0 && "COMPLETED".equals(command.getState())
                && Boolean.TRUE.equals(command.getPhysicalStopConfirmed()) && command.getInterruptionReason()==null
                && step.getOperationKey().equals(command.getOperationKey())
                && job.getJobId().equals(command.getJobId()) && job.getRobot().getRobotId().equals(command.getRobotId());
    }

    public boolean hasUnresolvedPiWork(List<JobStep> visits) {
        for(JobStep step:visits)if(!executionPolicy.isServer(step,step.getResolvedInputsJson())) {
            var command=commands.findByJobStepId(step.getJobStepId()).orElse(null);
            if(command!=null && command.getSendAttempts()>0 && !Boolean.TRUE.equals(command.getPhysicalStopConfirmed())
                    && (!TERMINAL.contains(step.getStatus()) || Set.of("MOVE","CONTROL_HARDWARE").contains(step.getStepTypeSnapshot())
                    || com.mediassistrover.backend.mapping.MappingLifecycleService.mapping(step)))return true;
        }
        return false;
    }

    public boolean handle(Job job,JobStep step) {
        return handle(job,step,false);
    }
    public boolean handle(Job job,JobStep step,boolean recheck) {
        if(step==null || executionPolicy.isServer(step,step.getResolvedInputsJson()))return false;
        if(job.getRobot()!=null)robots.findByIdForUpdate(job.getRobot().getRobotId()).orElseThrow();
        var session=job.getRobot()==null?null:sessions.lock(job.getRobot().getRobotId()).orElse(null);
        var execute=commands.findByJobStepId(step.getJobStepId()).orElse(null);
        Instant now=Instant.now(clock);
        boolean jobExpired=job.getStartedAt()!=null && !suspension.deadline(job).isAfter(now);
        String reason=step.getInterruptionReason();
        if("JOB_SUSPEND".equals(reason) && job.getStatus()==JobStatus.RUNNING && job.getCancelRequestedAt()==null
                && TERMINAL.contains(step.getStatus()) && (execute==null || Boolean.TRUE.equals(execute.getPhysicalStopConfirmed())))
            return false; // Settled old operation: the resumed job must reach continuation/graph selection.
        if(job.getCancelRequestedAt()!=null && "JOB_SUSPEND".equals(reason)) {reason="JOB_CANCEL";step.setInterruptionReason(reason);}
        if(reason==null) {
            if(job.getCancelRequestedAt()!=null && !step.isMappingCleanup())reason="JOB_CANCEL";
            else if(job.getStatus()==JobStatus.SUSPENDING)reason="JOB_SUSPEND";
            else if(jobExpired && !step.isMappingCleanup())reason="WORKFLOW_TIMEOUT";
            else if(!TERMINAL.contains(step.getStatus()) && (step.getStartedAt()!=null && !step.getStartedAt().plusSeconds(step.getTimeoutSecSnapshot()).isAfter(now)
                    || execute!=null && "ACKNOWLEDGED".equals(execute.getState()) && !execute.getExpiresAt().isAfter(now)))reason="STEP_TIMEOUT";
            else return false;
            step.setInterruptionReason(reason);step.setInterruptionRequestedAt(now);
            record(job,step,"BE_OPERATION_INTERRUPTED",wire.object().put("reason",reason));
        }
        if(TERMINAL.contains(step.getStatus()) && (execute==null || Boolean.TRUE.equals(execute.getPhysicalStopConfirmed()))) {
            completeStopped(job,step,execute,reason);return !"STEP_TIMEOUT".equals(reason);
        }
        if(execute==null || execute.getSendAttempts()==0) {
            if(execute!=null) {execute.setState("ABANDONED");execute.setPhysicalStopConfirmed(true);}
            step.setStatus(Set.of("JOB_CANCEL","JOB_SUSPEND").contains(reason)?JobStepStatus.CANCELLED:JobStepStatus.TIMED_OUT);step.setEndedAt(now);step.setErrorCode("BE_"+reason+"_BEFORE_PUBLISH");
            completeStopped(job,step,execute,reason);return !"STEP_TIMEOUT".equals(reason);
        }
        var cancel=commands.findByJobStepIdAndCommandType(step.getJobStepId(),"CANCEL_STEP").orElse(null);
        boolean remote = recheck && job.getStatus()==JobStatus.CANCELLED && job.stopOutstanding()
                && "JOB_CANCEL".equals(reason) && "MOVE".equals(step.getStepTypeSnapshot())
                && job.getSelectedJobStep()!=null && step.getJobStepId().equals(job.getSelectedJobStep().getJobStepId())
                && session!=null && registry.observationFresh(session) && !mapping.open(job.getJobId())
                && canRequestMoveStop(job,step,execute,session);
        boolean creating = cancel==null;
        if(creating) {
            if(session==null) {safety.recovery(job,"Cannot cancel without a known MQTT session");return true;}
            UUID id=UUID.randomUUID();
            ObjectNode payload=wire.object().put("protocolVersion","1.0").put("contract","MAR-STEP-2").put("messageType","COMMAND")
                    .put("commandId",id.toString()).put("correlationId",id.toString()).put("robotId",job.getRobot().getRobotId().toString())
                    .put("transportSessionId",session.getTransportSessionId().toString()).put("commandType","CANCEL_STEP").put("expiresAt",now.plusSeconds(properties.getCommandTtlSec()).toString())
                    .put("jobId",job.getJobId().toString()).put("jobStepId",step.getJobStepId().toString());
            if(remote) attachMoveStop(payload,execute,session);
            contracts.command(payload);
            cancel=commands.save(RobotCommandOutbox.builder().commandId(id).commandType("CANCEL_STEP").jobId(job.getJobId()).jobStepId(step.getJobStepId())
                    .robotId(job.getRobot().getRobotId()).operationKey(step.getOperationKey()).interruptionReason(reason).payloadJson(payload)
                    .createdAt(now).expiresAt(now.plusSeconds(properties.getCommandTtlSec())).state("PENDING").build());
            updates.publishEvent(new MqttDurablePublisher.CommandQueued(id));
        }
        if(job.getStatus()==JobStatus.CANCELLED && job.stopOutstanding() && session!=null
                && registry.observationFresh(session) && session.getHelloJson()!=null
                && !Boolean.TRUE.equals(cancel.getPhysicalStopConfirmed())) {
            boolean newTransport=!session.getTransportSessionId().toString()
                    .equals(cancel.getPayloadJson().path("transportSessionId").asText());
            boolean retryRejectedMove="MOVE".equals(step.getStepTypeSnapshot())
                    && Set.of("REJECTED","RECOVERY_REQUIRED").contains(cancel.getState())
                    && java.util.stream.StreamSupport.stream(session.getHelloJson().path("capabilities").spliterator(),false)
                            .anyMatch(capability->"cancel-stop-recheck-v1".equals(capability.asText()));
            boolean renew=(!creating && remote && !Set.of("ABANDONED","STOP_CONFIRMED","RESOLVED_BY_STAFF").contains(cancel.getState()))
                    || (newTransport && (cancel.getAcknowledgedAt()==null || retryRejectedMove))
                    || recheck && retryRejectedMove;
            // A step started after this HELLO can instead be identified by its committed acceptance
            // on this exact transport. After a reconnect only the Pi journal can identify the step.
            boolean known= !newTransport && execute!=null && execute.getAcknowledgedAt()!=null
                    && session.getTransportSessionId().toString()
                            .equals(execute.getPayloadJson().path("transportSessionId").asText());
            if(renew && !known) for(var state:session.getHelloJson().path("states")) {
                if(step.getJobStepId().toString().equals(state.path("jobStepId").asText())
                        && job.getJobId().toString().equals(state.path("jobId").asText())
                        && step.getOperationKey().equals(state.path("operationKey").asText())) {known=true;break;}
            }
            if(renew && (known || remote)) {
                var payload=((ObjectNode)cancel.getPayloadJson()).deepCopy();
                payload.put("transportSessionId",session.getTransportSessionId().toString());
                Instant expires=now.plusSeconds(properties.getCommandTtlSec());
                if(remote && !expires.isAfter(cancel.getExpiresAt())) expires=cancel.getExpiresAt().plusMillis(1);
                payload.put("expiresAt",expires.toString());
                payload.remove("remoteMoveStop");
                if(remote) {
                    attachMoveStop(payload,execute,session);
                    contracts.command(payload);
                }
                cancel.setPayloadJson(payload);cancel.setExpiresAt(expires);
                cancel.setState("PENDING");cancel.setLastPublishAt(null);
                cancel.setAcknowledgedAt(null);
                updates.publishEvent(new MqttDurablePublisher.CommandQueued(cancel.getCommandId()));
            }
        }
        if(!cancel.getExpiresAt().isAfter(now) && !Boolean.TRUE.equals(cancel.getPhysicalStopConfirmed())) {
            cancel.setState("RECOVERY_REQUIRED");safety.recovery(job,"Cancellation deadline passed without confirmed stop");
        } else if(!registry.fresh(session)) {
            // A new HELLO may reconcile the same operation; no execution is replayed here.
            if(session==null || session.isClosed())safety.recovery(job,"Cancel waits for disconnected operation recovery");
        }
        return true;
    }

    /** An explicit admin retry may ask the current worker to prove a stopped MOVE.
     * This never grants navigation authority or replays EXECUTE_STEP. */
    private boolean canRequestMoveStop(Job job,JobStep step,RobotCommandOutbox execute,RobotMqttSession session) {
        var hello=session.getHelloJson();
        if(hello==null || session.getProducerSessionId()==null || session.getTransportSessionId()==null
                || !job.getRobot().getRobotId().equals(session.getRobotId())
                || !"EXECUTE_STEP".equals(execute.getCommandType()) || execute.getCommandId()==null
                || !job.getJobId().equals(execute.getJobId()) || !step.getJobStepId().equals(execute.getJobStepId())
                || !session.getRobotId().equals(execute.getRobotId()) || !step.getOperationKey().equals(execute.getOperationKey())
                || Boolean.TRUE.equals(execute.getPhysicalStopConfirmed()) || execute.getPayloadJson()==null
                || !"MOVE".equals(execute.getPayloadJson().at("/step/stepType").asText())
                || java.util.stream.StreamSupport.stream(hello.path("capabilities").spliterator(),false)
                        .noneMatch(c->"remote-move-stop-v1".equals(c.asText()))) return false;
        for(var entry:hello.path("states")) {
            if(!step.getJobStepId().toString().equals(entry.path("jobStepId").asText()))continue;
            return job.getJobId().toString().equals(entry.path("jobId").asText())
                    && step.getOperationKey().equals(entry.path("operationKey").asText())
                    && "RECOVERY_REQUIRED".equals(entry.path("status").asText());
        }
        return execute.getAcknowledgedAt()!=null && session.getTransportSessionId().toString()
                .equals(execute.getPayloadJson().path("transportSessionId").asText())
                && (step.getStatus()==JobStepStatus.RECOVERY_REQUIRED || "RECOVERY_REQUIRED".equals(execute.getState()));
    }

    private void attachMoveStop(ObjectNode payload,RobotCommandOutbox execute,RobotMqttSession session) {
        payload.putObject("remoteMoveStop").put("operationKey",execute.getOperationKey())
                .put("executeCommandId",execute.getCommandId().toString())
                .put("producerSessionId",session.getProducerSessionId().toString());
    }

    public void retireSpeechCancellation(RobotCommandOutbox execute) {
        var cancel=commands.findByJobStepIdAndCommandType(execute.getJobStepId(),"CANCEL_STEP").orElse(null);
        if(cancel!=null && !"STOP_CONFIRMED".equals(cancel.getState()) && !"RESOLVED_BY_STAFF".equals(cancel.getState())) {
            cancel.setState("ABANDONED");
            cancel.setInterruptionReason(null);
        }
        execute.setInterruptionReason(null);
    }

    /** Caller holds Job and Robot, has settled every command and checked cargo and other owners. */
    public void afterCancellation(Job job, boolean wasInRecovery) {
        var robot=job.getRobot();
        var session=sessions.lock(robot.getRobotId()).orElse(null);
        if (!registry.owned(session)) return;
        boolean held=MqttSessionRegistry.heldForRecovery(session,job);
        // Cancellation and its stop can both commit before the first recovery heartbeat.
        boolean move=job.getSelectedJobStep()!=null && "MOVE".equals(job.getSelectedJobStep().getStepTypeSnapshot());
        if (!wasInRecovery && !held && !(move && job.getStopStatus()==JobStopStatus.CONFIRMED)) return;
        if (job.getStatus()!=JobStatus.CANCELLED || job.stopOutstanding()) return;
        awaitIdle(job,session,job.getStopStatus()==JobStopStatus.CONFIRMED && verifiedStop(job)?job.getStopConfirmedAt():null);
    }

    private void awaitIdle(Job job,RobotMqttSession session,Instant confirmedAt) {
        // Never promote a staff override, an old HELLO denial or a Pi fault to a verified Pi stop.
        if (confirmedAt!=null && (MqttSessionRegistry.heldForRecovery(session,job)
                || (session.isDispatchReady() && session.getFailureReason()==null)) && registry.observationFresh(session)) {
            MqttSessionRegistry.waitForIdleAfterStop(session,confirmedAt);
        } else {
            // Closing stops server heartbeats and makes the same worker re-handshake its journal.
            session.setDispatchReady(false);
            session.setClosed(true);
            updates.publishEvent(new MqttMaintenanceScheduler.Reconnect(session.getRobotId(),session.getTransportSessionId()));
            if(confirmedAt!=null)MqttSessionRegistry.waitForIdleAfterStop(session,confirmedAt);
            else session.setFailureReason("Recovery closed; new HELLO/heartbeat required before dispatch");
        }
        job.getRobot().setStatus(RobotStatus.STARTING);
    }

    private boolean verifiedStop(Job job) {
        boolean confirmed=false;
        for (var row:commands.findByJobIdOrderByCreatedAt(job.getJobId())) {
            if (row.getSendAttempts()==0) continue;
            if ("RESOLVED_BY_STAFF".equals(row.getState())) return false;
            if (!"EXECUTE_STEP".equals(row.getCommandType())) continue;
            if (Boolean.TRUE.equals(row.getPhysicalStopConfirmed())) confirmed=true;
            else if (!MqttJobSafety.completedWithoutPhysicalStop(row,job.getCancelRequestedAt())) return false;
        }
        return confirmed;
    }

    public void completeStopped(Job job,JobStep step,RobotCommandOutbox execute,String reason) {
        var cancel=commands.findByJobStepIdAndCommandType(step.getJobStepId(),"CANCEL_STEP").orElse(null);
        boolean move="MOVE".equals(step.getStepTypeSnapshot());
        if(cancel!=null && !Set.of("STOP_CONFIRMED","RESOLVED_BY_STAFF").contains(cancel.getState())) {
            if(move) {
                // An EXECUTE_STEP receipt supersedes a pending or rejected cancel. It is not a cancel ACK.
                if(execute!=null && Boolean.TRUE.equals(execute.getPhysicalStopConfirmed()) && MqttJobSafety.sameOperation(execute,cancel)) {
                    cancel.setState("ABANDONED");
                    cancel.setInterruptionReason(null);
                }
            } else {cancel.setState("STOP_CONFIRMED");cancel.setPhysicalStopConfirmed(true);}
        }
        if(execute!=null && !Set.of("ABANDONED","RESOLVED_BY_STAFF").contains(execute.getState()))execute.setState("COMPLETED");
        if(job.getStatus()==JobStatus.CANCELLED && job.getStopStatus()!=null) {
            if(execute!=null)execute.setPhysicalStopConfirmed(true);
            updates.publishEvent(new JobCancellationService.StopReceived(job.getJobId()));
            wakeups.request(job);updates.publishEvent(new RuntimeChanged(job.getJobId()));return;
        }
        boolean selected=job.getSelectedJobStep()!=null && job.getSelectedJobStep().getJobStepId().equals(step.getJobStepId());
        if(job.getStatus()==JobStatus.RECOVERY_REQUIRED) {
            if(move && selected && !mapping.open(job.getJobId())) {
                safety.failSettledRecovery(job);
                if(job.getStatus()!=JobStatus.RECOVERY_REQUIRED) {
                    var session=sessions.lock(job.getRobot().getRobotId()).orElse(null);
                    if(registry.owned(session))awaitIdle(job,session,job.getReconciledAt());
                }
            }
            return;
        }
        if("JOB_SUSPEND".equals(reason) && selected && job.getCancelRequestedAt()!=null)reason="JOB_CANCEL";
        if("JOB_SUSPEND".equals(reason)) {
            // Late evidence for an older resumed visit must never suspend the current operation again.
            if(job.getStatus()==JobStatus.SUSPENDING && job.getSelectedJobStep()!=null
                    && job.getSelectedJobStep().getJobStepId().equals(step.getJobStepId()))suspension.settled(job);
            return;
        }
        if("JOB_CANCEL".equals(reason) || "WORKFLOW_TIMEOUT".equals(reason)) {
            if(deliveryRelease.requiresReconciliation(job)) {
                deliveryRelease.retain(job);wakeups.request(job);updates.publishEvent(new RuntimeChanged(job.getJobId()));return;
            }
            if(mapping.open(job.getJobId())) {mapping.deferTerminal(job,"JOB_CANCEL".equals(reason)?TerminalStatus.CANCELLED:TerminalStatus.FAILED);updates.publishEvent(new RuntimeChanged(job.getJobId()));return;}
            Instant now=Instant.now(clock);JobStatus status="JOB_CANCEL".equals(reason)?JobStatus.CANCELLED:JobStatus.FAILED;
            job.setStatus(status);job.setEndedAt(now);job.setErrorCode("JOB_CANCEL".equals(reason)?null:"WORKFLOW_DURATION_EXCEEDED");
            if(job.getServiceRequest()!=null){job.getServiceRequest().setStatus(ServiceRequestStatus.valueOf(status.name()));
                if(status==JobStatus.CANCELLED)job.getServiceRequest().setCancelledAt(now);else job.getServiceRequest().setCompletedAt(now);}
            for(JobStep visit:steps.findByJobId(job.getJobId()))if(visit.getSelectedAt()!=null && Set.of(JobStepStatus.RUNNING,JobStepStatus.PENDING).contains(visit.getStatus())) {
                visit.setStatus(status==JobStatus.CANCELLED?JobStepStatus.CANCELLED:JobStepStatus.TIMED_OUT);visit.setEndedAt(now);
            }
            for(JobTask task:tasks.findByJobJobIdOrderBySequenceNoAsc(job.getJobId())) {
                if(task.getStartedAt()==null)task.setStatus(JobTaskStatus.NOT_VISITED);
                else {task.setStatus(status==JobStatus.CANCELLED?JobTaskStatus.CANCELLED:JobTaskStatus.FAILED);task.setEndedAt(now);}
            }
            job.setResumeRequested(false);
            if(job.getRobot()!=null && job.getRobot().getStatus()==RobotStatus.BUSY
                    && jobs.findByRobotRobotIdAndStatusIn(job.getRobot().getRobotId(),JobOccupancyPolicy.EXECUTING).stream()
                    .noneMatch(other->!other.getJobId().equals(job.getJobId())))job.getRobot().setStatus(RobotStatus.IDLE);
            record(job,step,"BE_JOB_"+status.name(),wire.object().put("reason",reason));
        }
        wakeups.request(job);updates.publishEvent(new RuntimeChanged(job.getJobId()));
    }
    private void record(Job job,JobStep step,String type,ObjectNode data) {
        Instant now=Instant.now(clock);events.save(JobEvent.builder().jobEventId(UUID.randomUUID()).job(job).jobStep(step).jobTask(step.getJobTask()).robot(job.getRobot())
                .producerType(JobEventProducerType.SERVER).producerSessionId(UUID.randomUUID()).sequenceNo(1).eventType(type).statusScope("JOB_STEP")
                .newStatus(step.getStatus().name()).eventDataJson(data).occurredAt(now).receivedAt(now).persistedAt(now).build());
        updates.publishEvent(new RuntimeChanged(job.getJobId()));
    }
}
