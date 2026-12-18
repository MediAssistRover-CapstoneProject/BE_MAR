package com.mediassistrover.backend.mqtt;

import com.fasterxml.jackson.databind.JsonNode;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.service.OrchestrationWorkService;
import com.mediassistrover.backend.validation.StepResultContractValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

@Service @RequiredArgsConstructor @Slf4j
public class MqttRuntimeEvents {
    private final JobStepRepository steps;
    private final RobotCommandOutboxRepository commands;
    private final JobEventRepository events;
    private final JobTaskRepository tasks;
    private final StepResultContractValidator outputs;
    private final OrchestrationWorkService wakeups;
    private final MqttJobSafety safety;
    private final Clock clock;
    private final org.springframework.context.ApplicationEventPublisher updates;
    private final MqttOperationControlService control;
    private final MqttWire wire;
    private final jakarta.persistence.EntityManager entityManager;
    private final com.mediassistrover.backend.service.NavigationTargetService navigationTargets;
    private final com.mediassistrover.backend.mapping.MappingLifecycleService mapping;
    private final com.mediassistrover.backend.ai.AiSensingService ai;
    private final com.mediassistrover.backend.validation.StepExecutionPolicy executionPolicy;
    private final com.mediassistrover.backend.service.OperationAuthorizationService operationAuthorization;
    private final com.mediassistrover.backend.service.DeliveryReleasePolicy deliveryRelease;

    public void apply(Job job,MqttWire.Envelope e) {
        if (job==null || !job.isBeOrchestrated() || job.getSchemaVersion()!=3 || job.getRobot()==null
                || !job.getRobot().getRobotId().equals(e.robotId()) || e.correlationId()==null)
            throw new BusinessRuleException("MQTT event is outside orchestrated Job/Robot scope");
        UUID acknowledged="COMMAND_ACK".equals(e.messageType())?UUID.fromString(e.payload().path("commandId").asText()):e.correlationId();
        RobotCommandOutbox correlated=commands.lock(acknowledged).orElseThrow(()->new BusinessRuleException("No command for MQTT event"));
        boolean cancelAck="COMMAND_ACK".equals(e.messageType()) && "CANCEL_STEP".equals(correlated.getCommandType());
        boolean nullCancel=cancelAck && e.jobId()==null && e.jobStepId()==null;
        JobStep step=steps.lockById(correlated.getJobStepId()).orElseThrow(()->new BusinessRuleException("Unknown MQTT JobStep"));
        // Job ownership/schema were verified above. Reuse that Job instead of
        // initializing step.jobTask.job merely to rediscover executor ownership.
        if (executionPolicy.executor(job.getSchemaVersion(),StepType.valueOf(step.getStepTypeSnapshot()),step.getResolvedInputsJson())==StepExecutorKind.SERVER)
            throw new BusinessRuleException("Backend-owned step cannot accept MQTT runtime events");
        if (!correlated.getJobId().equals(job.getJobId()) || !correlated.getRobotId().equals(e.robotId())
                || !correlated.getCommandId().equals(e.correlationId()) || correlated.getSendAttempts()==0
                || !cancelAck && !"EXECUTE_STEP".equals(correlated.getCommandType())
                || !step.getJobStepId().equals(correlated.getJobStepId()) || !step.getOperationKey().equals(correlated.getOperationKey())
                || !nullCancel && (!job.getJobId().equals(e.jobId()) || !step.getJobStepId().equals(e.jobStepId()) || !step.getOperationKey().equals(e.operationKey())))
            throw new BusinessRuleException("MQTT operation scope mismatch / event does not match a published command");
        RobotCommandOutbox command=correlated;
        if(cancelAck){
            command=commands.findByJobStepId(step.getJobStepId()).orElseThrow();command=commands.lock(command.getCommandId()).orElseThrow();
            if(!MqttJobSafety.sameOperation(command,correlated) || !"CANCEL_STEP".equals(e.payload().path("commandType").asText()))
                throw new BusinessRuleException("Cancel acknowledgement is outside the published operation");
        }
        boolean move="MOVE".equals(step.getStepTypeSnapshot());
        if(move && (cancelAck || "STEP_ERROR".equals(e.messageType()))) {
            // The winning receipt can be followed by a stale rejection or the other stop receipt.
            // ACK it without overwriting the evidence or recovering a new foreground job.
            if("RESOLVED_BY_STAFF".equals(command.getState())
                    || "COMPLETED".equals(command.getState()) && Boolean.TRUE.equals(command.getPhysicalStopConfirmed()))return;
            if(nullCancel && e.payload().path("accepted").booleanValue())
                throw new BusinessRuleException("MOVE stop requires job, step and operation identity");
            if(!cancelAck && !MqttJobSafety.matchesStopRecheck(command,e.payload()))
                throw new BusinessRuleException("MOVE stop recheck does not match its previous unconfirmed error");
        }
        if(job.getStatus()==JobStatus.CANCELLED && job.getStopStatus()==null && !acceptedExecuteAck(e))
            throw new BusinessRuleException("Job is already cancelled");
        // A delayed acceptance receipt can be delivered after the matching stop
        // completed, with a different MQTT messageId. The inbox still commits
        // and ACKs it, but it must never request another start, overwrite the
        // terminal result, or recover the new foreground owner. Scope and the
        // original published operation were validated above; only affirmative
        // EXECUTE_STEP acceptance with durable stop evidence is harmless.
        if(acceptedExecuteAck(e) && "EXECUTE_STEP".equals(correlated.getCommandType())
                && Boolean.TRUE.equals(command.getPhysicalStopConfirmed())
                && Set.of("COMPLETED","RESOLVED_BY_STAFF").contains(command.getState())
                && Set.of(JobStepStatus.SUCCEEDED,JobStepStatus.FAILED,JobStepStatus.TIMED_OUT,JobStepStatus.CANCELLED).contains(step.getStatus()))
            return;
        if(job.getStatus()==JobStatus.CANCELLED && job.getStopStatus()!=null && !step.isMappingCleanup()) {
            if(MqttJobSafety.settledSpeech(command) && (cancelAck || Set.of("STEP_ERROR","STEP_RESULT").contains(e.messageType()))) {
                control.retireSpeechCancellation(command);
                wakeups.request(job);
                return;
            }
            if(cancelAck) cancelAck(job,step,command,correlated,e.payload(),e,true);
            else if(Set.of("STEP_ERROR","STEP_RESULT").contains(e.messageType())) {
                var p=e.payload();
                if(p.has("stepType") && !step.getStepTypeSnapshot().equals(p.path("stepType").asText()))
                    throw new BusinessRuleException("Stop evidence StepType mismatch");
                if(move && "STEP_ERROR".equals(e.messageType()) && "RECOVERY_REQUIRED".equals(p.path("status").asText())
                        && job.stopOutstanding()) {
                    // The worker waits for a durable ACK of the first uncertain report before sending proof.
                    remember(command,e);
                    safety.recovery(job,"Cancelled MOVE awaits physical stop evidence");
                    return;
                }
                if(!Set.of("SUCCEEDED","FAILED","TIMED_OUT","CANCELLED").contains(p.path("status").asText()))
                    throw new BusinessRuleException("Stop evidence requires a terminal operation");
                // Later duplicates cannot replace committed stop evidence or put a released robot back in recovery.
                if(Boolean.TRUE.equals(command.getPhysicalStopConfirmed()) || "RESOLVED_BY_STAFF".equals(command.getState()))return;
                if(MqttJobSafety.speechCompletion(command,wireNode(e))) {
                    remember(command,e);
                    command.setState("COMPLETED");
                    step.setStatus(JobStepStatus.valueOf(p.path("status").asText()));
                    step.setEndedAt(clock.instant());
                    step.setErrorCode(p.path("errorCode").asText(null));
                    control.retireSpeechCancellation(command);
                    wakeups.request(job);
                } else if(p.path("physicalStopConfirmed").booleanValue()) {
                    command.setPhysicalStopConfirmed(true);command.setState("COMPLETED");remember(command,e);
                    step.setStatus(JobStepStatus.CANCELLED);step.setEndedAt(clock.instant());
                    control.completeStopped(job,step,command,"JOB_CANCEL");
                } else {
                    if(move && "STEP_ERROR".equals(e.messageType()))remember(command,e);
                    safety.recovery(job,"Cancelled operation has no physical stop evidence");
                }
            } else if(acceptedExecuteAck(e) || "STEP_STARTED".equals(e.messageType())) {
                // Reject permission to start, but retain the outstanding cancellation for the Pi.
                throw new BusinessRuleException("Execution forbidden after job cancellation");
            } else if("OPERATOR_RECONCILED".equals(e.messageType())) {
                remember(command,e);safety.recovery(job,"Operator stop awaits recovery review");
            }
            updates.publishEvent(new com.mediassistrover.backend.service.RuntimeChanged(job.getJobId()));return;
        }
        if(job.getStatus()==JobStatus.CANCELLED && !step.isMappingCleanup())throw new BusinessRuleException("Job is already cancelled");
        boolean lateTerminal=Set.of(JobStatus.SUCCEEDED,JobStatus.FAILED,JobStatus.CANCELLED).contains(job.getStatus()) && !step.isMappingCleanup();
        if(lateTerminal && !cancelAck && !(step.getInterruptionReason()!=null && Set.of("STEP_ERROR","STEP_RESULT").contains(e.messageType())))
            throw new BusinessRuleException("New MQTT event arrived after Job terminal");
        boolean selected=job.getSelectedJobStep()!=null && job.getSelectedJobStep().getJobStepId().equals(step.getJobStepId());
        boolean stoppedVisit=step.getInterruptionReason()!=null && Boolean.TRUE.equals(command.getPhysicalStopConfirmed())
                && Set.of(JobStepStatus.SUCCEEDED,JobStepStatus.FAILED,JobStepStatus.TIMED_OUT,JobStepStatus.CANCELLED).contains(step.getStatus());
        if(!selected && !(stoppedVisit && (cancelAck || Set.of("STEP_ERROR","STEP_RESULT").contains(e.messageType()))))throw new BusinessRuleException("Event is not for the selected graph visit");
        JsonNode p=e.payload();Instant now=Instant.now(clock);String previous=step.getStatus().name();
        if(Set.of("STEP_RESULT","STEP_ERROR").contains(e.messageType()) && p.has("stepType")
                && !step.getStepTypeSnapshot().equals(p.path("stepType").asText()))
            throw new BusinessRuleException(e.messageType()+" StepType does not match the dispatched JobStep");
        switch (e.messageType()) {
            case "COMMAND_ACK" -> {
                boolean combined=startRequested(job,step,correlated,p,cancelAck);
                if(cancelAck) {cancelAck(job,step,command,correlated,p,e,lateTerminal);break;}
                if (!command.getCommandId().equals(UUID.fromString(p.path("commandId").asText())) || !"EXECUTE_STEP".equals(p.path("commandType").asText())) throw new BusinessRuleException("COMMAND_ACK mismatch");
                if (!p.path("accepted").asBoolean()) {
                    if (Set.of("ACKNOWLEDGED","STARTED","COMPLETED").contains(command.getState())) throw new BusinessRuleException("Rejected ACK contradicts previous acceptance");
                    command.setState("REJECTED");step.setStatus(JobStepStatus.FAILED);step.setEndedAt(now);step.setErrorCode(p.path("errorCode").asText("COMMAND_REJECTED"));step.setErrorDetailsJson(p.deepCopy());
                    if (physical(step) && !p.path("physicalStopConfirmed").asBoolean()) safety.recovery(job,"Rejected physical command without stop evidence");
                    wakeups.request(job);
                } else {
                    if (Set.of("REJECTED","EXPIRED","RECOVERY_REQUIRED").contains(command.getState())) throw new BusinessRuleException("ACK after rejected/expired command");
                    if (!Set.of("STARTED","COMPLETED").contains(command.getState())) command.setState("ACKNOWLEDGED");command.setAcknowledgedAt(now);
                    if(combined){
                        // This single receipt is durable acceptance + permission
                        // to start. Pi still waits for its post-commit EVENT_ACK
                        // before any physical effect; no second round trip.
                        step.setStatus(JobStepStatus.RUNNING);step.setStartedAt(now);step.setAttemptNo(1);command.setState("STARTED");
                    }
                    if (p.path("replayed").asBoolean()) {
                        JsonNode snapshot=p.path("result");String status=snapshot.path("status").asText(p.path("status").asText());
                        if ("SUCCEEDED".equals(status) && snapshot.path("result").isObject()) result(job,step,command,snapshot,e.time());
                        else if (Set.of("FAILED","TIMED_OUT","CANCELLED","RECOVERY_REQUIRED").contains(status)) error(job,step,command,snapshot,status);
                        else if (!Set.of("ACCEPTED","RUNNING").contains(status)) safety.recovery(job,"Replay ACK has no usable journal state");
                    }
                }
            }
            case "STEP_STARTED" -> {
                if ("ACCEPT_AND_START".equals(command.getPayloadJson().path("startMode").asText()))
                    throw new BusinessRuleException("Combined command cannot request STEP_STARTED separately");
                if(step.getInterruptionReason()!=null || job.getCancelRequestedAt()!=null && !step.isMappingCleanup())throw new BusinessRuleException("STEP_STARTED after cancellation intent");
                if ((job.getStatus()!=JobStatus.RUNNING && !(job.getStatus()==JobStatus.CANCELLED && step.isMappingCleanup())) || step.getStatus()!=JobStepStatus.PENDING || !"ACKNOWLEDGED".equals(command.getState())) throw new BusinessRuleException("STEP_STARTED requires accepted command and PENDING selected step");
                if (!step.getStepTypeSnapshot().equals(p.path("stepType").asText()) || !command.getPayloadJson().path("step").path("params").equals(p.path("resolvedInputs")))
                    throw new BusinessRuleException("STEP_STARTED differs from frozen command params");
                JsonNode grant = p.path("resolvedInputs").path("authorization");
                if ("CONTROL_HARDWARE".equals(step.getStepTypeSnapshot()) && "STAFF_VERIFIED".equals(grant.path("mode").asText()))
                    operationAuthorization.requireBound(step, grant);
                step.setStatus(JobStepStatus.RUNNING);step.setStartedAt(now);step.setAttemptNo(1);command.setState("STARTED");
            }
            case "STEP_RESULT" -> {if(!lateTerminal && selected)control.handle(job,step);remember(command,e);result(job,step,command,p,e.time());}
            case "STEP_ERROR" -> {
                // Never enqueue a timeout cancellation while consuming the late MOVE proof.
                if(!lateTerminal && selected && !(move && job.getStatus()==JobStatus.RECOVERY_REQUIRED))control.handle(job,step);
                remember(command,e);
                error(job,step,command,p,p.path("status").asText());
            }
            case "OPERATOR_RECONCILED" -> {
                command.setResultEnvelopeJson(wireNode(e));command.setState("RECOVERY_REQUIRED");
                safety.recovery(job,"Pi operator reconciliation requires BE staff review");
                if(move && "MQTT_RECOVERY_REQUIRED".equals(job.getErrorCode()))job.setErrorCode("OPERATOR_REVIEW_REQUIRED");
            }
            default -> throw new BusinessRuleException("Unsupported durable runtime event");
        }
        entityManager.persist(JobEvent.builder().jobEventId(e.messageId()).job(job).robot(job.getRobot()).jobTask(step.getJobTask()).jobStep(step)
                .producerType(JobEventProducerType.ROBOT).producerSessionId(e.producerSessionId()).sequenceNo(e.sequenceNo()).eventType(e.messageType())
                .correlationKey(e.correlationId().toString()).attemptNo(1).previousStatus(previous).newStatus(step.getStatus().name()).statusScope("JOB_STEP")
                .eventDataJson(p.deepCopy()).occurredAt(e.time()).receivedAt(now).persistedAt(now).build());
        // Includes both the negotiated combined ACK and legacy STEP_STARTED.
        // Only a committed first start can enqueue a cache hint, never a replay.
        if ("PENDING".equals(previous) && step.getStatus()==JobStepStatus.RUNNING
                && "MOVE".equals(step.getStepTypeSnapshot()) && !p.path("replayed").asBoolean())
            updates.publishEvent(new com.mediassistrover.backend.speech.ArrivalSpeechPrewarmer.MoveStarted(step.getJobStepId()));
        updates.publishEvent(new com.mediassistrover.backend.service.RuntimeChanged(job.getJobId()));
    }
    private static boolean acceptedExecuteAck(MqttWire.Envelope envelope) {
        JsonNode payload=envelope.payload();
        return "COMMAND_ACK".equals(envelope.messageType()) && payload!=null && payload.isObject()
                && "EXECUTE_STEP".equals(payload.path("commandType").asText())
                && payload.path("accepted").isBoolean() && payload.path("accepted").booleanValue();
    }
    /** Validate all combined-start metadata before either acceptance or start mutates state. */
    private boolean startRequested(Job job,JobStep step,RobotCommandOutbox command,JsonNode payload,boolean cancelAck) {
        boolean frozen="ACCEPT_AND_START".equals(command.getPayloadJson().path("startMode").asText());
        boolean start=payload.has("start")||"START_REQUESTED".equals(payload.path("status").asText());
        boolean accepted=payload.path("accepted").asBoolean(),replayed=payload.path("replayed").asBoolean();
        if(start && (cancelAck||!frozen||!accepted||replayed))
            throw new BusinessRuleException("Combined start metadata was not negotiated for this command");
        // A rejection or historical journal replay does not request new physical
        // execution and keeps its existing stop/reconciliation path.
        if(!frozen||!accepted||replayed)return false;
        JsonNode frozenStep=command.getPayloadJson().path("step");
        String type=step.getStepTypeSnapshot();
        boolean move="MOVE".equals(type) && command.getPayloadJson().path("navigationContext").isObject();
        boolean speak="INTERACT".equals(type) && "SPEAK".equals(frozenStep.path("params").path("action").asText())
                && !command.getPayloadJson().has("navigationContext");
        if(!start||!payload.path("start").isObject()||!"START_REQUESTED".equals(payload.path("status").asText())
                ||!"EXECUTE_STEP".equals(command.getCommandType())||!type.equals(frozenStep.path("stepType").asText())
                ||!(move||speak))
            throw new BusinessRuleException("Combined start requires a negotiated MOVE or INTERACT/SPEAK");
        if(job.getStatus()!=JobStatus.RUNNING||step.getStatus()!=JobStepStatus.PENDING
                ||job.getCancelRequestedAt()!=null||step.getInterruptionReason()!=null
                ||!Set.of("PENDING","PUBLISHING","PUBLISHED","ACKNOWLEDGED").contains(command.getState()))
            throw new BusinessRuleException("Combined start requires an uncancelled PENDING selected step");
        JsonNode requested=payload.path("start");
        if(requested.path("attemptNo").asInt(-1)!=1||!type.equals(requested.path("stepType").asText())
                ||!frozenStep.path("params").equals(requested.path("resolvedInputs")))
            throw new BusinessRuleException("Combined start differs from frozen command params");
        return true;
    }

    private final com.mediassistrover.backend.service.DeliveryNoticeService deliveryNotices;
    private void result(Job job,JobStep step,RobotCommandOutbox command,JsonNode p,Instant reportedAt) {
        if(step.getInterruptionReason()!=null && Set.of(JobStepStatus.SUCCEEDED,JobStepStatus.FAILED,JobStepStatus.TIMED_OUT,JobStepStatus.CANCELLED).contains(step.getStatus())) {
            if(!"SUCCEEDED".equals(p.path("status").asText()) || step.getStatus()!=JobStepStatus.SUCCEEDED || !p.path("physicalStopConfirmed").asBoolean())
                throw new BusinessRuleException("Late result contradicts cancellation completion");
            outputs.validate(step,p.path("result"),reportedAt);return;
        }
        if (step.getStatus()!=JobStepStatus.RUNNING || !"STARTED".equals(command.getState())) throw new BusinessRuleException("Result requires committed STEP_STARTED snapshot");
        if (!p.path("result").isObject()) throw new BusinessRuleException("Journal completion lacks step output");
        outputs.validate(step,p.path("result"),reportedAt);
        ai.completed(step,command,p.path("result"),reportedAt);
        applyBackendState(step,p.path("result"));
        step.setResultJson(p.path("result").deepCopy());step.setStatus(JobStepStatus.SUCCEEDED);step.setEndedAt(Instant.now(clock));command.setState("COMPLETED");
        command.setPhysicalStopConfirmed(p.path("physicalStopConfirmed").isBoolean()?p.path("physicalStopConfirmed").asBoolean():null);
        if(com.mediassistrover.backend.mapping.MappingLifecycleService.mapping(step) && p.path("physicalStopConfirmed").asBoolean())mapping.completed(step,p.path("result"),true);
        if (physical(step) && !p.path("physicalStopConfirmed").asBoolean()) {
            command.setInterruptionReason("PHYSICAL_STOP_UNCONFIRMED");
            safety.recovery(job,"Successful physical action has no confirmed stop");
        }
        if("MOVE".equals(step.getStepTypeSnapshot()) && (job.getStatus()==JobStatus.RUNNING || job.getStatus()==JobStatus.SUSPENDING)
                && (step.getInterruptionReason()==null || "JOB_SUSPEND".equals(step.getInterruptionReason()))
                && p.path("physicalStopConfirmed").asBoolean() && step.getResultJson().path("reached").asBoolean()) { navigationTargets.reached(step); deliveryNotices.arrived(step); }
        finishInterrupted(job,step,command,p);
    }
    private void error(Job job,JobStep step,RobotCommandOutbox command,JsonNode p,String status) {
        boolean recoveringMove=job.getStatus()==JobStatus.RECOVERY_REQUIRED && "MOVE".equals(step.getStepTypeSnapshot());
        if(recoveringMove && Set.of("FAILED","TIMED_OUT","CANCELLED").contains(status)
                && p.path("physicalStopConfirmed").booleanValue()) {
            // A journal replay inside an EXECUTE_STEP ACK cannot replace the durable terminal event.
            if(command.getResultEnvelopeJson()==null || !"STEP_ERROR".equals(command.getResultEnvelopeJson().path("messageType").asText())
                    || !p.equals(command.getResultEnvelopeJson().path("payload")))return;
            step.setErrorDetailsJson(p.deepCopy());
            step.setErrorCode(p.path("errorCode").asText("MOVE_FAILED"));
            logMoveStop(job,step,p);
            command.setPhysicalStopConfirmed(true);
            control.completeStopped(job,step,command,step.getInterruptionReason());
            return;
        }
        if (!Set.of(JobStepStatus.PENDING,JobStepStatus.RUNNING).contains(step.getStatus())) {
            if(!recoveringMove && job.getStatus()==JobStatus.RECOVERY_REQUIRED && Set.of("FAILED","TIMED_OUT","CANCELLED").contains(status) && p.path("physicalStopConfirmed").asBoolean()) {
                // The shared recovery guard verifies every command before closing a stopped Job.
                command.setPhysicalStopConfirmed(true);command.setState("COMPLETED");
                if(!mapping.open(job.getJobId()))safety.failSettledRecovery(job);
                return;
            }
            if(step.getInterruptionReason()!=null && step.getStatus().name().equals(status) && Boolean.TRUE.equals(command.getPhysicalStopConfirmed()) && p.path("physicalStopConfirmed").asBoolean())return;
            throw new BusinessRuleException("Error contradicts existing terminal step");
        }
        JobStepStatus next;try {next=JobStepStatus.valueOf(status);} catch (IllegalArgumentException ex) {throw new BusinessRuleException("Invalid journal error status");}
        if (!Set.of(JobStepStatus.FAILED,JobStepStatus.TIMED_OUT,JobStepStatus.CANCELLED,JobStepStatus.RECOVERY_REQUIRED).contains(next)) throw new BusinessRuleException("Invalid error status");
        step.setStatus(next);step.setEndedAt(Instant.now(clock));step.setErrorCode(p.path("errorCode").isNull()?null:p.path("errorCode").asText());step.setErrorDetailsJson(p.deepCopy());
        logMoveStop(job,step,p);
        if (p.path("result").isObject()) step.setResultJson(p.path("result").deepCopy());
        command.setState(next==JobStepStatus.RECOVERY_REQUIRED?"RECOVERY_REQUIRED":"COMPLETED");
        command.setPhysicalStopConfirmed(p.path("physicalStopConfirmed").isBoolean()?p.path("physicalStopConfirmed").asBoolean():null);
        if(next==JobStepStatus.RECOVERY_REQUIRED && "MOVE".equals(step.getStepTypeSnapshot()))command.setPhysicalStopConfirmed(false);
        if (next==JobStepStatus.RECOVERY_REQUIRED || physical(step) && !p.path("physicalStopConfirmed").asBoolean()) {
            command.setInterruptionReason("PHYSICAL_STOP_UNCONFIRMED");
            safety.recovery(job,"Pi error/restart lacks confirmed physical stop");
        }
        else if(job.getStatus()==JobStatus.RECOVERY_REQUIRED && !mapping.open(job.getJobId()))safety.failSettledRecovery(job);
        else if(step.getInterruptionReason()!=null)finishInterrupted(job,step,command,p);
        else if (next==JobStepStatus.CANCELLED && job.getStatus()==JobStatus.RUNNING) {
            if(deliveryRelease.requiresReconciliation(job)) {deliveryRelease.retain(job);wakeups.request(job);return;}
            if(mapping.open(job.getJobId())) {job.setCancelRequestedAt(Instant.now(clock));wakeups.request(job);return;}
            Instant now=Instant.now(clock);job.setStatus(JobStatus.CANCELLED);job.setEndedAt(now);
            if (job.getServiceRequest()!=null) {job.getServiceRequest().setStatus(ServiceRequestStatus.CANCELLED);job.getServiceRequest().setCompletedAt(now);}
            if (job.getRobot().getStatus()==RobotStatus.BUSY) job.getRobot().setStatus(RobotStatus.IDLE);
            for (JobTask task:tasks.findByJobJobIdOrderBySequenceNoAsc(job.getJobId())) if (task.getStatus()==JobTaskStatus.RUNNING) {task.setStatus(JobTaskStatus.CANCELLED);task.setEndedAt(now);}
            wakeups.request(job);
        } else if (job.getStatus()==JobStatus.RUNNING) wakeups.request(job);
    }

    private void logMoveStop(Job job,JobStep step,JsonNode payload) {
        if(!"MOVE".equals(step.getStepTypeSnapshot()))return;
        var details=payload.path("details");
        var diagnostic=details.path("navigationDiagnostic");
        if(!diagnostic.isObject())diagnostic=details.path("causeDetails").path("navigationDiagnostic");
        if(!diagnostic.isObject())return;
        String phase=diagnostic.path("phase").asText("");
        if(!Set.of("PREDICTED_SWEEP","CURRENT_LOCAL_FOOTPRINT","PIVOT_SWEEP","PIVOT_BRAKING_SWEEP").contains(phase))
            phase="UNAVAILABLE";
        var mapKind=diagnostic.path("mapFootprintKind").asText("");
        if(!Set.of("occupied","unknown","boundary","clear").contains(mapKind))mapKind="unavailable";
        log.info("MOVE_STOP_DIAGNOSTIC job={} step={} code={} phase={} mapFootprint={} rawTfFresh={} mapPoseFresh={} physicalStopConfirmed={}",
                job.getJobId(),step.getJobStepId(),step.getErrorCode(),phase,mapKind,
                diagnostic.path("rawMapTfFresh").isBoolean()?diagnostic.path("rawMapTfFresh").asBoolean():null,
                diagnostic.path("mapPoseFresh").isBoolean()?diagnostic.path("mapPoseFresh").asBoolean():null,
                payload.path("physicalStopConfirmed").asBoolean());
    }
    private void finishInterrupted(Job job,JobStep step,RobotCommandOutbox command,JsonNode payload) {
        if(step.getInterruptionReason()!=null) {
            if(payload.path("physicalStopConfirmed").asBoolean())control.completeStopped(job,step,command,step.getInterruptionReason());
            else if("STEP_TIMEOUT".equals(step.getInterruptionReason()) && MqttJobSafety.settledSpeech(command)) {
                control.retireSpeechCancellation(command);
                step.setInterruptionReason(null);
                wakeups.request(job);
            }
            else safety.recovery(job,"Interrupted operation completed without confirmed stop");
        } else if(job.getStatus()==JobStatus.RUNNING)wakeups.request(job);
    }
    private void cancelAck(Job job,JobStep step,RobotCommandOutbox execute,RobotCommandOutbox cancel,JsonNode p,MqttWire.Envelope e,boolean lateTerminal) {
        if(!"CANCEL_STEP".equals(p.path("commandType").asText()))throw new BusinessRuleException("Cancel COMMAND_ACK type mismatch");
        if(Set.of("RESOLVED_BY_STAFF","STOP_CONFIRMED").contains(cancel.getState()))return;
        remember(cancel,e);cancel.setAcknowledgedAt(Instant.now(clock));
        if(!p.path("accepted").asBoolean()) {
            cancel.setState("REJECTED");safety.recovery(job,"Pi rejected cancellation");return;
        }
        String status=p.path("result").path("status").asText(p.path("status").asText());
        if(MqttJobSafety.terminalCancelStop(p)) {
            cancel.setPhysicalStopConfirmed(true);cancel.setState("STOP_CONFIRMED");execute.setPhysicalStopConfirmed(true);
            if(job.getStatus()==JobStatus.CANCELLED && job.getStopStatus()!=null) {
                step.setStatus(JobStepStatus.CANCELLED);step.setEndedAt(clock.instant());
                control.completeStopped(job,step,execute,"JOB_CANCEL");return;
            }
            if(job.getStatus()==JobStatus.RECOVERY_REQUIRED && "MOVE".equals(step.getStepTypeSnapshot())) {
                // An ACK proves standstill only. Do not replay a successful arrival or resume this workflow.
                step.setErrorDetailsJson(p.deepCopy());
                step.setErrorCode(step.getInterruptionReason()==null?"MOVE_FAILED":"BE_"+step.getInterruptionReason());
                control.completeStopped(job,step,execute,step.getInterruptionReason());
                return;
            }
            if(!Set.of(JobStepStatus.SUCCEEDED,JobStepStatus.FAILED,JobStepStatus.TIMED_OUT,JobStepStatus.CANCELLED,JobStepStatus.RECOVERY_REQUIRED).contains(step.getStatus())) {
                if("SUCCEEDED".equals(status)) {
                    if(step.getStatus()!=JobStepStatus.RUNNING || !"STARTED".equals(execute.getState())) {safety.recovery(job,"Succeeded cancel journal lacks committed STEP_STARTED");return;}
                    JsonNode output=p.path("result").path("result");
                    if(!output.isObject()) {safety.recovery(job,"Cancel journal succeeded but successful output is missing");return;}
                    outputs.validate(step,output,e.time());ai.completed(step,execute,output,e.time());mapping.completed(step,output,true);step.setResultJson(output.deepCopy());
                    if("JOB_SUSPEND".equals(step.getInterruptionReason()) && "MOVE".equals(step.getStepTypeSnapshot()) && output.path("reached").asBoolean()) {
                        navigationTargets.reached(step);deliveryNotices.arrived(step);
                    }
                }
                step.setStatus(JobStepStatus.valueOf(status));step.setEndedAt(Instant.now(clock));
                step.setErrorCode("BE_"+step.getInterruptionReason());step.setErrorDetailsJson(p.deepCopy());
            }
            if(!lateTerminal)control.completeStopped(job,step,execute,step.getInterruptionReason());
        } else if(Set.of("CANCELLED","FAILED","TIMED_OUT","SUCCEEDED","RECOVERY_REQUIRED").contains(status)) {
            cancel.setState("RECOVERY_REQUIRED");safety.recovery(job,"Cancel ACK has terminal state without confirmed stop");
        } else cancel.setState("ACKNOWLEDGED");
    }
    private void remember(RobotCommandOutbox command,MqttWire.Envelope e) {command.setResultEnvelopeJson(wireNode(e));}
    private JsonNode wireNode(MqttWire.Envelope e) {
        return wire.tree(e);
    }
    private void applyBackendState(JobStep step,JsonNode result) {
        if(!"SET_CONTEXT".equals(step.getStepTypeSnapshot()))return;
        Job job=step.getJobTask().getJob();
        com.fasterxml.jackson.databind.node.ObjectNode context=job.getContextJson()!=null && job.getContextJson().isObject()
                ?((com.fasterxml.jackson.databind.node.ObjectNode)job.getContextJson()).deepCopy():wire.object();
        result.path("updated").fields().forEachRemaining(entry->{
            if("delivery_recovery".equals(entry.getKey()))throw new BusinessRuleException("Delivery recovery evidence is allocated only by BE staff reconciliation");
            context.set(entry.getKey(),entry.getValue().deepCopy());
        });
        job.setContextJson(context);
    }
    private boolean physical(JobStep step) {return Set.of("MOVE","CONTROL_HARDWARE").contains(step.getStepTypeSnapshot()) || com.mediassistrover.backend.mapping.MappingLifecycleService.mapping(step);}
}
