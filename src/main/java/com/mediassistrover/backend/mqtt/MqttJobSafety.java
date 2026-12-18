package com.mediassistrover.backend.mqtt;

import com.fasterxml.jackson.databind.JsonNode;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.repository.JobEventRepository;
import com.mediassistrover.backend.repository.JobRepository;
import com.mediassistrover.backend.repository.JobTaskRepository;
import com.mediassistrover.backend.repository.MappingSessionRepository;
import com.mediassistrover.backend.repository.RobotCommandOutboxRepository;
import com.mediassistrover.backend.service.JobOccupancyPolicy;
import com.mediassistrover.backend.service.OrchestrationWorkService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

/** Called with the Job lock held. No recovery path releases a potentially moving robot. */
@Service @RequiredArgsConstructor
public class MqttJobSafety {
    private final JobEventRepository events;
    private final JobTaskRepository tasks;
    private final RobotCommandOutboxRepository commands;
    private final OrchestrationWorkService wakeups;
    private final MqttWire wire;
    private final Clock clock;
    private final org.springframework.context.ApplicationEventPublisher updates;
    private final com.mediassistrover.backend.service.DeliveryReleasePolicy deliveryRelease;
    private final JobRepository jobs;
    private final MappingSessionRepository mappingSessions;

    /** The caller holds the Job lock and has verified that no mapping session is open. */
    public void failSettledRecovery(Job job) {
        if (!job.isBeOrchestrated() || job.getStatus()!=JobStatus.RECOVERY_REQUIRED) return;
        if(deliveryRelease.requiresReconciliation(job)) {deliveryRelease.retain(job);return;}
        var history=commands.findByJobIdOrderByCreatedAt(job.getJobId());
        if (!history.stream().allMatch(command -> settledForDisconnect(command,job.getCancelRequestedAt())
                || "ABANDONED".equals(command.getState()) && history.stream().anyMatch(c->supersededMoveCancel(command,c)))) return;
        JobStep selected=job.getSelectedJobStep();
        boolean move=selected!=null && "MOVE".equals(selected.getStepTypeSnapshot());
        if (move) {
            // A graph-selected manual recovery and a staff inspection are separate decisions.
            if (!"MQTT_RECOVERY_REQUIRED".equals(job.getErrorCode()) || job.getRobot()==null
                    || !confirmedMove(job,selected,history)) return;
            UUID robotId=job.getRobot().getRobotId();
            if (!mappingSessions.findByRobotIdAndPotentiallyOpenTrue(robotId).isEmpty()
                    || jobs.findByRobotRobotIdAndStatusIn(robotId,JobOccupancyPolicy.EXECUTING).stream()
                        .anyMatch(other->!job.getJobId().equals(other.getJobId()))) return;
        }
        if (selected!=null && Set.of(JobStepStatus.RUNNING,JobStepStatus.RECOVERY_REQUIRED).contains(selected.getStatus())
                && Set.of("MOVE","CONTROL_HARDWARE","EXECUTE_SENSING").contains(selected.getStepTypeSnapshot())
                && history.stream().noneMatch(c->selected.getJobStepId().equals(c.getJobStepId())
                        && "EXECUTE_STEP".equals(c.getCommandType()))) return;

        Instant now=Instant.now(clock);
        boolean cancelled=move && job.getCancelRequestedAt()!=null;
        String note=move?"Pi confirmed the selected MOVE stopped and all commands are settled"
                :"MQTT session ended with settled commands and no open mapping session";
        job.setStatus(cancelled?JobStatus.CANCELLED:JobStatus.FAILED);
        if (move) {
            job.setResumeRequested(false);
            job.setErrorCode(cancelled?null:Objects.requireNonNullElse(selected.getErrorCode(),"MOVE_FAILED"));
            job.setFailureReason(cancelled?null:note);
            if (cancelled) {
                job.setStopStatus(JobStopStatus.CONFIRMED);
                job.setStopConfirmedAt(now);
            }
        }
        job.setEndedAt(now);
        job.setReconciledAt(now);
        job.setReconciliationNote(note);
        if (selected!=null && Set.of(JobStepStatus.PENDING,JobStepStatus.RUNNING,JobStepStatus.RETRYING,JobStepStatus.RECOVERY_REQUIRED)
                .contains(selected.getStatus())) {
            selected.setStatus(cancelled?JobStepStatus.CANCELLED:JobStepStatus.FAILED);
            selected.setEndedAt(now);
            if (selected.getErrorCode()==null) selected.setErrorCode(job.getErrorCode());
        }
        for (JobTask task : tasks.findByJobJobIdOrderBySequenceNoAsc(job.getJobId())) {
            if (task.getStatus()==JobTaskStatus.RUNNING) {
                task.setStatus(cancelled?JobTaskStatus.CANCELLED:JobTaskStatus.FAILED);
                task.setEndedAt(now);
            } else if (task.getStatus()==JobTaskStatus.PENDING) {
                task.setStatus(JobTaskStatus.NOT_VISITED);
            }
        }
        if (job.getServiceRequest()!=null) {
            job.getServiceRequest().setStatus(cancelled?ServiceRequestStatus.CANCELLED:ServiceRequestStatus.FAILED);
            if(cancelled)job.getServiceRequest().setCancelledAt(now);
            job.getServiceRequest().setCompletedAt(now);
        }
        events.save(JobEvent.builder().jobEventId(UUID.randomUUID()).job(job).robot(job.getRobot())
                .producerType(JobEventProducerType.SERVER).producerSessionId(UUID.randomUUID()).sequenceNo(1)
                .eventType("MQTT_RECOVERY_AUTO_"+job.getStatus().name()).statusScope("JOB")
                .previousStatus(JobStatus.RECOVERY_REQUIRED.name()).newStatus(job.getStatus().name())
                .eventDataJson(wire.object().put("reason",note)).occurredAt(now).receivedAt(now).persistedAt(now).build());
        wakeups.request(job);
        updates.publishEvent(new com.mediassistrover.backend.service.RuntimeChanged(job.getJobId()));
    }

    /** A stop belongs to the published operation. Keep each receipt on the command that produced it. */
    static boolean sameOperation(RobotCommandOutbox execute,RobotCommandOutbox cancel) {
        return "EXECUTE_STEP".equals(execute.getCommandType()) && execute.getSendAttempts()>0
                && "CANCEL_STEP".equals(cancel.getCommandType())
                && execute.getJobId()!=null && execute.getJobId().equals(cancel.getJobId())
                && execute.getRobotId()!=null && execute.getRobotId().equals(cancel.getRobotId())
                && execute.getJobStepId()!=null && execute.getJobStepId().equals(cancel.getJobStepId())
                && execute.getOperationKey()!=null && execute.getOperationKey().equals(cancel.getOperationKey());
    }

    static boolean terminalCancelStop(JsonNode payload) {
        JsonNode result=payload.path("result");
        String status=result.path("status").asText(payload.path("status").asText());
        return "CANCEL_STEP".equals(payload.path("commandType").asText()) && payload.path("accepted").booleanValue()
                && Set.of("CANCELLED","FAILED","TIMED_OUT","SUCCEEDED").contains(status)
                && (!payload.has("status") || status.equals(payload.path("status").asText()))
                && (payload.path("physicalStopConfirmed").booleanValue() || result.path("physicalStopConfirmed").booleanValue())
                && (!payload.hasNonNull("physicalStopConfirmed") || payload.path("physicalStopConfirmed").booleanValue())
                && (!result.hasNonNull("physicalStopConfirmed") || result.path("physicalStopConfirmed").booleanValue());
    }

    private static boolean scopedReceipt(RobotCommandOutbox command,JsonNode receipt) {
        return receipt!=null && receipt.hasNonNull("messageId")
                && command.getCommandId().toString().equals(receipt.path("correlationId").asText())
                && command.getJobId().toString().equals(receipt.path("jobId").asText())
                && command.getJobStepId().toString().equals(receipt.path("jobStepId").asText())
                && command.getRobotId().toString().equals(receipt.path("robotId").asText())
                && command.getOperationKey().equals(receipt.path("operationKey").asText());
    }

    static boolean matchesStopRecheck(RobotCommandOutbox execute,JsonNode payload) {
        JsonNode source=payload.at("/details/stopRecheckOf");
        if(source.isMissingNode())return true; // A regular terminal receipt needs no recheck marker.
        JsonNode prior=execute.getResultEnvelopeJson();
        return scopedReceipt(execute,prior) && "STEP_ERROR".equals(prior.path("messageType").asText())
                && source.equals(prior.path("messageId")) && !prior.at("/payload/physicalStopConfirmed").booleanValue()
                && "FAILED".equals(payload.path("status").asText()) && payload.path("physicalStopConfirmed").booleanValue();
    }

    private static boolean executeStop(RobotCommandOutbox execute) {
        JsonNode receipt=execute.getResultEnvelopeJson();
        if(!scopedReceipt(execute,receipt) || !receipt.at("/payload/physicalStopConfirmed").booleanValue())return false;
        String status=receipt.at("/payload/status").asText();
        return "STEP_ERROR".equals(receipt.path("messageType").asText()) && Set.of("FAILED","CANCELLED","TIMED_OUT").contains(status)
                || "STEP_RESULT".equals(receipt.path("messageType").asText()) && "SUCCEEDED".equals(status);
    }

    public static boolean supersededMoveCancel(RobotCommandOutbox cancel,RobotCommandOutbox execute) {
        return "ABANDONED".equals(cancel.getState()) && sameOperation(execute,cancel)
                && "COMPLETED".equals(execute.getState()) && Boolean.TRUE.equals(execute.getPhysicalStopConfirmed())
                && "MOVE".equals(execute.getPayloadJson().at("/step/stepType").asText()) && executeStop(execute);
    }

    private static boolean confirmedMove(Job job,JobStep step,List<RobotCommandOutbox> history) {
        RobotCommandOutbox execute=history.stream().filter(c->step.getJobStepId().equals(c.getJobStepId())
                && "EXECUTE_STEP".equals(c.getCommandType())).findFirst().orElse(null);
        if (execute==null || execute.getSendAttempts()<1 || !"COMPLETED".equals(execute.getState())
                || !Boolean.TRUE.equals(execute.getPhysicalStopConfirmed())
                || !job.getJobId().equals(execute.getJobId()) || !job.getRobot().getRobotId().equals(execute.getRobotId())
                || !step.getOperationKey().equals(execute.getOperationKey())
                || !"MOVE".equals(execute.getPayloadJson().at("/step/stepType").asText()))return false;
        return executeStop(execute) || history.stream().anyMatch(cancel->{
            JsonNode receipt=cancel.getResultEnvelopeJson();
            return sameOperation(execute,cancel) && cancel.getSendAttempts()>0 && "STOP_CONFIRMED".equals(cancel.getState())
                    && scopedReceipt(cancel,receipt) && "COMMAND_ACK".equals(receipt.path("messageType").asText())
                    && cancel.getCommandId().toString().equals(receipt.at("/payload/commandId").asText())
                    && terminalCancelStop(receipt.path("payload"));
        });
    }

    /** Completed speech, waits and read-only patrol fall observations have no actuator stop to prove. */
    public static boolean completedWithoutPhysicalStop(RobotCommandOutbox command,Instant cancelRequestedAt) {
        if(!"EXECUTE_STEP".equals(command.getCommandType()) || command.getSendAttempts()==0
                || !"COMPLETED".equals(command.getState())
                || command.getPayloadJson()==null)return false;
        if (settledSpeech(command)) return true;
        var step=command.getPayloadJson().path("step");
        String type=step.path("stepType").asText();
        boolean patrolFall="EXECUTE_SENSING".equals(type)
                && "PATROL_FALL".equals(step.path("params").path("sensing_type").asText());
        if(!patrolFall && !Set.of("WAIT","INTERACT").contains(type))return false;
        String interruption=command.getInterruptionReason();
        if(!patrolFall && interruption==null)return true;
        if(interruption!=null && (!"JOB_CANCEL".equals(interruption) || cancelRequestedAt==null))return false;
        // A fall observation must carry its original, scoped success receipt.
        var receipt=command.getResultEnvelopeJson();
        if(receipt==null
                || !"STEP_RESULT".equals(receipt.path("messageType").asText())
                || !"SUCCEEDED".equals(receipt.path("payload").path("status").asText())
                || patrolFall && !"PATROL_FALL".equals(receipt.path("payload").path("result").path("sensing_type").asText())
                || command.getCommandId()==null || command.getJobId()==null || command.getJobStepId()==null || command.getRobotId()==null
                || !command.getCommandId().toString().equals(receipt.path("correlationId").asText())
                || !command.getJobId().toString().equals(receipt.path("jobId").asText())
                || !command.getJobStepId().toString().equals(receipt.path("jobStepId").asText())
                || !command.getRobotId().toString().equals(receipt.path("robotId").asText())
                || command.getOperationKey()==null || !command.getOperationKey().equals(receipt.path("operationKey").asText())
                || receipt.path("payload").has("stepType") && !type.equals(receipt.path("payload").path("stepType").asText()))return false;
        try{
            Instant completedAt=Instant.parse(receipt.path("occurredAt").asText());
            return cancelRequestedAt==null || completedAt.isBefore(cancelRequestedAt);
        }
        catch(java.time.format.DateTimeParseException invalid){return false;}
    }

    public static boolean settledSpeech(RobotCommandOutbox command) {
        return "COMPLETED".equals(command.getState()) && speechCompletion(command,command.getResultEnvelopeJson());
    }

    static boolean speechCompletion(RobotCommandOutbox command, JsonNode receipt) {
        var payload=command.getPayloadJson();
        if (!"EXECUTE_STEP".equals(command.getCommandType()) || command.getSendAttempts()<1
                || payload==null || receipt==null) return false;
        var step = payload.path("step");
        var result = receipt.path("payload");
        String status = result.path("status").asText();
        boolean terminal = "STEP_RESULT".equals(receipt.path("messageType").asText()) && "SUCCEEDED".equals(status)
                || "STEP_ERROR".equals(receipt.path("messageType").asText())
                && Set.of("TIMED_OUT","FAILED","CANCELLED").contains(status);
        return "INTERACT".equals(step.path("stepType").asText()) && "SPEAK".equals(step.path("params").path("action").asText())
                && terminal && !result.hasNonNull("physicalStopConfirmed")
                && !"PHYSICAL_STOP_UNCONFIRMED".equals(result.path("errorCode").asText())
                && command.getCommandId().toString().equals(receipt.path("correlationId").asText())
                && command.getJobId().toString().equals(receipt.path("jobId").asText())
                && command.getJobStepId().toString().equals(receipt.path("jobStepId").asText())
                && command.getRobotId().toString().equals(receipt.path("robotId").asText())
                && command.getOperationKey().equals(receipt.path("operationKey").asText());
    }

    private static boolean settledForDisconnect(RobotCommandOutbox command,Instant cancelRequestedAt) {
        String state=command.getState();
        if (command.getSendAttempts()==0) return Set.of("ABANDONED","EXPIRED").contains(state);
        boolean stopped=Boolean.TRUE.equals(command.getPhysicalStopConfirmed());
        if ("CANCEL_STEP".equals(command.getCommandType())) return "STOP_CONFIRMED".equals(state) && stopped;
        if (!"EXECUTE_STEP".equals(command.getCommandType()) || !"COMPLETED".equals(state)) return false;
        if(completedWithoutPhysicalStop(command,cancelRequestedAt))return true;
        if (command.getInterruptionReason()!=null && !stopped) return false;
        var step=command.getPayloadJson().path("step");
        return switch (step.path("stepType").asText()) {
            case "MOVE" -> stopped;
            case "EXECUTE_SENSING" -> !"MAPPING".equals(step.path("params").path("sensing_type").asText()) || stopped;
            case "WAIT", "INTERACT" -> stopped;
            // A sent servo command requires review of the compartment state.
            default -> false;
        };
    }

    public void recovery(Job job,String reason) {
        if(job.getStatus()==JobStatus.CANCELLED && job.stopOutstanding()) {
            job.setStopStatus(JobStopStatus.RECOVERY_REQUIRED);job.setFailureReason(reason);
            if(job.getRobot()!=null)job.getRobot().setStatus(RobotStatus.ERROR);
            updates.publishEvent(new com.mediassistrover.backend.service.RuntimeChanged(job.getJobId()));return;
        }
        if (!job.isBeOrchestrated() || Set.of(JobStatus.SUCCEEDED,JobStatus.FAILED,JobStatus.CANCELLED).contains(job.getStatus())) return;
        boolean changed=job.getStatus()!=JobStatus.RECOVERY_REQUIRED;
        // A late rejection or reconnect cannot turn an independent recovery decision into a MOVE stop hold.
        if (!changed && job.getSelectedJobStep()!=null && "MOVE".equals(job.getSelectedJobStep().getStepTypeSnapshot())
                && !"MQTT_RECOVERY_REQUIRED".equals(job.getErrorCode())) return;
        job.setStatus(JobStatus.RECOVERY_REQUIRED);job.setErrorCode("MQTT_RECOVERY_REQUIRED");job.setFailureReason(reason);
        if (job.getRobot()!=null) job.getRobot().setStatus(RobotStatus.ERROR);
        if (job.getServiceRequest()!=null) job.getServiceRequest().setStatus(ServiceRequestStatus.RECOVERY_REQUIRED);
        if (changed) {
            Instant now=Instant.now(clock);
            events.save(JobEvent.builder().jobEventId(UUID.randomUUID()).job(job).robot(job.getRobot()).producerType(JobEventProducerType.SERVER)
                    .producerSessionId(UUID.randomUUID()).sequenceNo(1).eventType("MQTT_RECOVERY_REQUIRED").statusScope("JOB")
                    .newStatus(JobStatus.RECOVERY_REQUIRED.name()).eventDataJson(wire.object().put("reason",reason)).occurredAt(now).receivedAt(now).persistedAt(now).build());
        }
        wakeups.request(job);
        updates.publishEvent(new com.mediassistrover.backend.service.RuntimeChanged(job.getJobId()));
    }
}
