package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.mqtt.MqttStepDispatchService.LocalizationContinuation;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.validation.StepExecutionPolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;

/** One durable unit of work per transaction; the selected graph edge is the only source of next steps. */
@Service @RequiredArgsConstructor
public class WorkflowOrchestratorService {
    static final String WAIT_LOCALIZATION = "WAIT_LOCALIZATION";
    private final JobRepository jobs;
    private final JobStepRepository steps;
    private final JobTaskRepository tasks;
    private final RobotRepository robots;
    private final JobEventRepository events;
    private final WorkflowOrchestrationWorkRepository work;
    private final OrchestrationWorkService wakeups;
    private final WorkflowRuntimeTransitionService transitions;
    private final JobStepRuntimeGuard guard;
    private final JobStepInputResolver resolver;
    private final ServerStepExecutionService server;
    private final com.mediassistrover.backend.mqtt.MqttStepDispatchService mqttDispatch;
    private final com.mediassistrover.backend.mqtt.MqttOperationControlService mqttControl;
    private final WorkflowEventService workflowEvents;
    private final ApplicationEventPublisher updates;
    private final ObjectMapper json;
    private final Clock clock;
    private final com.mediassistrover.backend.mapping.MappingLifecycleService mapping;
    private final StepExecutionPolicy executionPolicy;
    private final DeliveryRequestRepository deliveries;
    private final StaffDutyService staffDuty;
    private final JobSuspensionService suspension;
    private final RobotTaskArbitrationService arbitration;
    private final PatrolWorkflowService patrol;
    private final DeliveryReleasePolicy deliveryRelease;

    @Transactional
    public void advance(UUID jobId) {
        Job job=jobs.lockById(jobId).orElseThrow();
        advanceLocked(jobId,job);
    }

    /** A delayed notification must never advance a different visit or a resumed patrol. */
    @Transactional
    public void advanceVoiceStop(JobSuspensionService.VoicePatrolStop event) {
        Job job=jobs.lockById(event.jobId()).orElseThrow();
        if(job.getStatus()!=JobStatus.SUSPENDING || job.getCancelRequestedAt()!=null
                || job.getSelectedJobStep()==null || event.stepId()==null
                || !event.stepId().equals(job.getSelectedJobStep().getJobStepId()))return;
        advanceLocked(event.jobId(),job);
    }

    private void advanceLocked(UUID jobId,Job job) {
        if (!job.isBeOrchestrated()) return;
        WorkflowOrchestrationWork row=work.findForUpdate(jobId).orElse(null);
        if (row==null || row.getRequestedGeneration()<=row.getProcessedGeneration()) return;
        long generation=row.getRequestedGeneration();
        row.setProcessedGeneration(generation);
        Instant now=Instant.now(clock);
        if(WAIT_LOCALIZATION.equals(job.getErrorCode())
                && (job.getCancelRequestedAt()!=null || !suspension.deadline(job).isAfter(now)))
            job.setErrorCode(null);
        if(job.getStatus()==JobStatus.CANCELLED) return; // Cancellation outbox has its own durable reconciler.
        if(job.getStatus()==JobStatus.SUSPENDED && job.getCancelRequestedAt()!=null) {
            job.setResumeRequested(false);finish(job,TerminalStatus.CANCELLED);return;
        }
        if (job.getStatus()==JobStatus.QUEUED && job.getCancelRequestedAt()!=null) {
            finish(job,TerminalStatus.CANCELLED); return;
        }
        if (job.getStatus()==JobStatus.QUEUED) {
            if (job.getRobot()==null) return; // assign-robot will wake the same durable work
            if (PatrolWorkflowService.isTemplate(job.getWorkflow())) {
                try {
                    patrol.requireQueuedTemplate(job);
                } catch (BusinessRuleException | com.mediassistrover.backend.exception.ResourceNotFoundException invalidRoute) {
                    job.setErrorCode("PATROL_ROUTE_INVALIDATED");
                    job.setFailureReason(invalidRoute.getMessage());
                    job.setStopStatus(JobStopStatus.NOT_REQUIRED);
                    finish(job,TerminalStatus.FAILED);
                    return;
                }
            }
            if (!arbitration.canStart(job)) return;
            Robot robot=robots.findByIdForUpdate(job.getRobot().getRobotId()).orElseThrow();
            if (robot.getStatus()!=RobotStatus.IDLE) return;
            if (jobs.findByRobotRobotIdAndStatusIn(robot.getRobotId(),List.of(JobStatus.ACCEPTED,JobStatus.RUNNING,JobStatus.RECOVERY_REQUIRED))
                    .stream().anyMatch(other->!other.getJobId().equals(jobId))) return;
            now=clock.instant();
            if (rejectExpiredDelivery(job,now)) return;
            job.setStatus(JobStatus.RUNNING); job.setAcceptedAt(now); job.setStartedAt(now); robot.setStatus(RobotStatus.BUSY);
            if(suspension.isPatrol(job)) {
                if(job.getPatrolRound()<1)job.setPatrolRound(1);
                if(job.getPatrolRoundStartedAt()==null)job.setPatrolRoundStartedAt(now);
            }
            if (job.getServiceRequest()!=null) job.getServiceRequest().setStatus(ServiceRequestStatus.IN_PROGRESS);
            event(job,null,"BE_JOB_STARTED",json.createObjectNode());
        }
        if(job.getStatus()==JobStatus.SUSPENDING) {
            JobStep interrupted=job.getSelectedJobStep();
            if(interrupted!=null && !executionPolicy.isServer(interrupted,interrupted.getResolvedInputsJson())) {
                mqttControl.handle(job,interrupted);
            } else {
                if(interrupted!=null && Set.of(JobStepStatus.PENDING,JobStepStatus.RUNNING,JobStepStatus.RETRYING).contains(interrupted.getStatus())) {
                    interrupted.setInterruptionReason("JOB_SUSPEND");interrupted.setInterruptionRequestedAt(now);
                    interrupted.setStatus(JobStepStatus.CANCELLED);interrupted.setEndedAt(now);
                }
                suspension.settled(job);
            }
            return;
        }
        if(job.getStatus()==JobStatus.SUSPENDED && !suspension.tryResume(job))return;
        if (job.getStatus()!=JobStatus.RUNNING) return;
        if(mqttControl.handle(job,job.getSelectedJobStep()))return;
        JobStep cleanup=job.getSelectedJobStep();
        if(cleanup!=null && cleanup.isMappingCleanup()) {
            if(cleanup.getStatus()==JobStepStatus.PENDING)mqttDispatch.dispatch(cleanup);
            else if(cleanup.getStatus()!=JobStepStatus.RUNNING)finish(job,mapping.cleanupOutcome(cleanup));
            updates.publishEvent(new RuntimeChanged(jobId));return;
        }
        List<JobStep> visits=steps.findByJobId(jobId);
        if (visits.stream().anyMatch(s->s.getStatus()==JobStepStatus.RECOVERY_REQUIRED)) { finish(job,TerminalStatus.RECOVERY_REQUIRED); return; }
        if (job.getCancelRequestedAt()!=null) {
            // Active Pi operations are handled above; completed stop evidence governs a server/UI wait.
            finish(job,mqttControl.hasUnresolvedPiWork(visits)?TerminalStatus.RECOVERY_REQUIRED:TerminalStatus.CANCELLED); return;
        }
        if (!suspension.deadline(job).isAfter(now)) {
            job.setErrorCode("WORKFLOW_DURATION_EXCEEDED");
            finish(job,mqttControl.hasUnresolvedPiWork(visits)?TerminalStatus.RECOVERY_REQUIRED:TerminalStatus.FAILED); return;
        }
        JobStep selected=job.getSelectedJobStep();
        if (selected!=null && selected.getStatus()==JobStepStatus.RUNNING) {
            if (!executionPolicy.isServer(selected,selected.getResolvedInputsJson())) return;
            if (!selected.getStartedAt().plusSeconds(selected.getTimeoutSecSnapshot()).isAfter(now)) {
                if (DeliverySosWaitWindow.isSosWait(job,selected)
                        && DeliverySosWaitWindow.extendIfExpired(job,selected,
                            deliveries.lockById(job.getServiceRequest().getServiceRequestId()).orElse(null), now)) {
                    event(job,selected,"DELIVERY_SOS_WAIT_RENEWED",json.createObjectNode()
                            .put("expires_at",selected.getStartedAt().plusSeconds(selected.getTimeoutSecSnapshot()).toString()));
                    updates.publishEvent(new RuntimeChanged(jobId));
                    return;
                }
                selected.setStatus(JobStepStatus.TIMED_OUT); selected.setEndedAt(now); selected.setErrorCode("STEP_TIMEOUT");
                selected.setErrorDetailsJson(json.createObjectNode().put("reason","STEP_TIMEOUT"));
                event(job,selected,"STEP_TIMEOUT",selected.getErrorDetailsJson());
            } else {
                if ("WAIT".equals(selected.getStepTypeSnapshot())) workflowEvents.consumeAvailable(selected);
                updates.publishEvent(new RuntimeChanged(jobId)); return;
            }
        }
        Step target;
        // The Pi finished its sensing window to yield to staff review. The incident
        // row can be visible before the after-commit suspension listener gets this Job lock.
        if (selected != null && JobSuspensionService.stoppedForFallReview(selected)
                && job.getRobot() != null && arbitration.robotEventHeld(job.getRobot().getRobotId())) return;
        if(selected!=null && selected.getStatus()==JobStepStatus.FAILED && "MOVE".equals(selected.getStepTypeSnapshot())) {
            var localization=localizationRetryUsed(selected,visits) ? LocalizationContinuation.UNAVAILABLE
                    : mqttDispatch.localizationContinuation(job,selected,now,
                        WAIT_LOCALIZATION.equals(job.getErrorCode()) && job.getRobot()!=null
                        && !arbitration.robotEventHeld(job.getRobot().getRobotId()));
            if(localization==LocalizationContinuation.WAIT
                    || localization==LocalizationContinuation.READY && arbitration.robotEventHeld(job.getRobot().getRobotId())) {
                if(!WAIT_LOCALIZATION.equals(job.getErrorCode())) {
                    job.setErrorCode(WAIT_LOCALIZATION);
                    event(job,selected,"BE_MOVE_WAIT_LOCALIZATION",json.createObjectNode().put("cause",selected.getErrorCode()));
                }
                return;
            }
            if(WAIT_LOCALIZATION.equals(job.getErrorCode()))job.setErrorCode(null);
            if(localization==LocalizationContinuation.READY) {
                selected.setInterruptionReason(JobSuspensionService.LOCALIZATION_RETRY);
                selected.setInterruptionRequestedAt(now);
                event(job,selected,"BE_MOVE_RETRY_LOCALIZED",json.createObjectNode().put("cause",selected.getErrorCode()));
            }
        }
        boolean continuation=selected!=null && JobSuspensionService.suspendedExecution(selected);
        if (selected==null) target=job.getWorkflow().getStartStep();
        else if(continuation) target=selected.getStep();
        else if (Set.of(JobStepStatus.SUCCEEDED,JobStepStatus.FAILED,JobStepStatus.TIMED_OUT).contains(selected.getStatus())
                || selected.getStatus()==JobStepStatus.CANCELLED && "STEP_TIMEOUT".equals(selected.getInterruptionReason())) {
            StepTransition route=transitions.resolve(selected);
            if (PatrolDeferredCheckpoint.enabled(job)) {
                if (route.getToStep()!=null && route.getToStep().getStepCode().startsWith("DEFER_")) {
                    if (!mqttControl.confirmedPatrolStop(job,selected)) {
                        job.setErrorCode("PATROL_STOP_UNCONFIRMED");
                        finish(job,TerminalStatus.RECOVERY_REQUIRED);return;
                    }
                    if (patrolHeld(job)) return;
                    if (!PatrolDeferredCheckpoint.canDefer(job,selected,route.getToStep().getStepCode())) {
                        finish(job,TerminalStatus.FAILED);return;
                    }
                }
                if (selected.getStepCodeSnapshot().startsWith("DEFER_") && selected.getStatus()==JobStepStatus.SUCCEEDED) {
                    String source="MOVE_"+selected.getStepCodeSnapshot().substring("DEFER_".length());
                    if (route.getTerminalStatus()==TerminalStatus.FAILED) {
                        job.setErrorCode("PATH_UNAVAILABLE");
                        job.setFailureReason("Step "+source+" failed: no remaining checkpoint before retry");
                    } else event(job,selected,"BE_PATROL_CHECKPOINT_DEFERRED",json.createObjectNode()
                            .put("round",job.getPatrolRound()).put("step",source).put("reason","PATH_UNAVAILABLE"));
                }
                if (route.getTerminalStatus()==TerminalStatus.SUCCEEDED && !PatrolDeferredCheckpoint.allRevisited(job,visits)) {
                    job.setErrorCode("PATROL_CHECKPOINT_NOT_REACHED");
                    finish(job,TerminalStatus.FAILED);return;
                }
            }
            if (route.getToStep()==null) {
                if (StandaloneMoveFailure.automaticPathFailure(job,selected,route,visits)
                        && !mapping.open(jobId) && mqttControl.confirmedStandaloneStop(job,selected)) {
                    String eventType="PATH_UNAVAILABLE".equals(selected.getErrorCode())
                            ? "BE_MOVE_PATH_FAILURE_SETTLED" : "BE_MOVE_FAILURE_SETTLED";
                    event(job,selected,eventType,json.createObjectNode()
                            .put("errorCode",selected.getErrorCode()).put("physicalStopConfirmed",true));
                    finish(job,TerminalStatus.FAILED);
                    return;
                }
                if(route.getTerminalStatus()==TerminalStatus.SUCCEEDED && suspension.isPatrol(job)
                        && (job.getPatrolRepeatCount()==0 || job.getPatrolRound()<job.getPatrolRepeatCount())) {
                    job.setPatrolRound(Math.addExact(job.getPatrolRound(),1));job.setPatrolRoundStartedAt(now);
                    job.setPatrolRoundSuspendedBaseMs(job.getSuspendedDurationMs());
                    job.setSelectedJobStep(null);selected=null;
                    target=job.getWorkflow().getStartStep();
                    event(job,null,"BE_PATROL_ROUND_STARTED",json.createObjectNode().put("round",job.getPatrolRound()));
                } else {finish(job,route.getTerminalStatus());return;}
            } else target=route.getToStep();
        } else {
            if (selected.getStatus()==JobStepStatus.PENDING && executionPolicy.isServer(selected,selected.getResolvedInputsJson()))
                server.execute(selected);
            else if(selected.getStatus()==JobStepStatus.PENDING) dispatchPi(job,selected,now);
            updates.publishEvent(new RuntimeChanged(jobId)); return;
        }
        if (target==null || !target.isEnabled() || !target.getWorkflow().getWorkflowId().equals(job.getWorkflow().getWorkflowId()))
            throw new BusinessRuleException("Selected graph target is invalid");
        long total=visits.stream().filter(s->s.getPatrolRound()==job.getPatrolRound() && s.getSelectedAt()!=null && !JobSuspensionService.suspendedExecution(s)).count();
        long count=visits.stream().filter(s->s.getPatrolRound()==job.getPatrolRound() && s.getSelectedAt()!=null && !JobSuspensionService.suspendedExecution(s) && s.getStep().getStepId().equals(target.getStepId())).count();
        boolean targetIsStop=target.getStepType()==StepType.EXECUTE_SENSING && "MAPPING".equals(target.getParamsJson().path("sensing_type").asText()) && "STOP".equals(target.getParamsJson().path("action").asText());
        int totalLimit=job.getWorkflow().getMaxTotalVisits()-(mapping.open(jobId) && !targetIsStop?1:0);
        if (total>=totalLimit || count>=target.getMaxVisits()) {
            job.setErrorCode("WORKFLOW_VISIT_LIMIT");
            finish(job,mqttControl.hasUnresolvedPiWork(visits)?TerminalStatus.RECOVERY_REQUIRED:TerminalStatus.FAILED); return;
        }
        if(continuation && visits.stream().filter(s->s.getPatrolRound()==job.getPatrolRound() && s.getStep().getStepId().equals(target.getStepId()) && s.getResumedFromJobStepId()!=null).count()>=100) {
            job.setErrorCode("PATROL_CONTINUATION_LIMIT");finish(job,TerminalStatus.RECOVERY_REQUIRED);return;
        }
        JobStep next=visits.stream().filter(s->s.getStep().getStepId().equals(target.getStepId())
                && s.getPatrolRound()==job.getPatrolRound()
                && s.getStatus()==JobStepStatus.PENDING && s.getSelectedAt()==null).findFirst().orElse(null);
        if (next==null) {
            JobTask task=tasks.findByJobJobIdOrderBySequenceNoAsc(jobId).stream()
                    .filter(t->t.getTask().getTaskId().equals(target.getTask().getTaskId())).findFirst().orElseThrow();
            int visit=visits.stream().filter(s->s.getStep().getStepId().equals(target.getStepId())).mapToInt(JobStep::getVisitNo).max().orElse(0)+1;
            next=steps.saveAndFlush(JobStep.builder().jobTask(task).step(target).visitNo(visit)
                    .stepCodeSnapshot(target.getStepCode()).stepTypeSnapshot(target.getStepType().name())
                    .executionSequenceNo(visits.stream().mapToLong(JobStep::getExecutionSequenceNo).max().orElse(0)+1)
                    .status(JobStepStatus.PENDING).attemptNo(1).timeoutSecSnapshot(target.getTimeoutSec())
                    .resumedFromJobStepId(continuation?selected.getJobStepId():null)
                    .patrolRound(job.getPatrolRound())
                    .resolvedInputsJson(json.createObjectNode()).operationKey(jobId+":"+target.getStepCode()+":"+visit).build());
        } else next.setExecutionSequenceNo(visits.stream().mapToLong(JobStep::getExecutionSequenceNo).max().orElse(0)+1);
        if(continuation)next.setResumedFromJobStepId(selected.getJobStepId());
        guard.requireStartAllowed(next);
        mapping.prepareSelection(job,target);
        job.setSelectedJobStep(next);
        next.setSelectedAt(now);
        next.setResolvedInputsJson(resolver.resolve(next).deepCopy());
        JobTask task=next.getJobTask(); task.setStatus(JobTaskStatus.RUNNING); task.setEndedAt(null);
        if (task.getStartedAt()==null) task.setStartedAt(now);
        event(job,next,"BE_STEP_SELECTED",next.getResolvedInputsJson());
        // Freeze and enqueue a ready Pi action in this selection transaction.
        // Publishing still happens only after commit. Missing HELLO/profile
        // keeps the durable wake-up below; no extra scheduler turn is required
        // solely to discover the PENDING step we have just selected.
        if(!executionPolicy.isServer(next,next.getResolvedInputsJson()))dispatchPi(job,next,now);
        wakeups.request(job);
        updates.publishEvent(new RuntimeChanged(jobId));
    }

    private boolean patrolHeld(Job job) {
        return suspension.hasHolds(job) || arbitration.patrolPublicationBlocked(job);
    }

    private void dispatchPi(Job job,JobStep step,Instant now) {
        if (PatrolDeferredCheckpoint.enabled(job) && patrolHeld(job)) return;
        if (DeliverySosHandoverService.MOVE.equals(step.getStepCodeSnapshot())) {
            if (arbitration.robotEventHeld(job.getRobot().getRobotId())) return;
            if (mqttDispatch.waitingForSosReturnPose(step)) {
                if (step.getSelectedAt().plusSeconds(45).isAfter(now)) {
                    job.setErrorCode(WAIT_LOCALIZATION);
                } else {
                    job.setErrorCode(null);
                    step.setStatus(JobStepStatus.FAILED);
                    step.setEndedAt(now);
                    step.setErrorCode("DELIVERY_SOS_POSE_UNAVAILABLE");
                    event(job,step,"DELIVERY_SOS_POSE_UNAVAILABLE",json.createObjectNode());
                    wakeups.request(job);
                }
                return;
            }
            if (WAIT_LOCALIZATION.equals(job.getErrorCode())) job.setErrorCode(null);
        }
        mqttDispatch.dispatch(step);
    }

    private boolean localizationRetryUsed(JobStep selected,List<JobStep> visits) {
        var byId=new HashMap<UUID,JobStep>();
        if(selected.getResumedFromJobStepId()==null)return false;
        for(JobStep visit:visits)byId.put(visit.getJobStepId(),visit);
        for(JobStep prior=byId.get(selected.getResumedFromJobStepId());
                prior!=null && prior.getExecutionSequenceNo()<selected.getExecutionSequenceNo();
                prior=byId.get(prior.getResumedFromJobStepId())) {
            if(JobSuspensionService.stoppedForLocalizationRetry(prior))return true;
        }
        return false;
    }

    /** Called in a new transaction after a rejected server execution was rolled back. */
    @Transactional
    public void reject(UUID jobId,String reason) {
        Job job=jobs.lockById(jobId).orElseThrow();
        if (!job.isBeOrchestrated() || !Set.of(JobStatus.RUNNING,JobStatus.QUEUED).contains(job.getStatus())) return;
        JobStep selected=job.getSelectedJobStep();
        if (selected==null || selected.getStatus()!=JobStepStatus.PENDING) {
            job.setErrorCode("ORCHESTRATION_REJECTED"); job.setFailureReason(reason); finish(job,TerminalStatus.RECOVERY_REQUIRED); return;
        }
        selected.setStartedAt(Instant.now(clock)); selected.setEndedAt(Instant.now(clock));
        selected.setStatus(JobStepStatus.FAILED); selected.setErrorCode("SERVER_STEP_REJECTED");
        selected.setErrorDetailsJson(json.createObjectNode().put("message",reason));
        event(job,selected,"SERVER_STEP_REJECTED",selected.getErrorDetailsJson()); wakeups.request(job);
    }

    private boolean rejectExpiredDelivery(Job job, Instant now) {
        var request=job.getServiceRequest();
        if(request==null || request.getRequestType()!=ServiceRequestType.DELIVERY)return false;
        var delivery=deliveries.findById(request.getServiceRequestId()).orElse(null);
        if(delivery==null) {
            job.setErrorCode("DELIVERY_REQUEST_MISSING");
            job.setFailureReason("The queued job has no delivery request.");
        } else if(delivery.getDeliveryDeadline()!=null && !delivery.getDeliveryDeadline().isAfter(now)) {
            job.setErrorCode("DELIVERY_DEADLINE_EXPIRED");
            job.setFailureReason("The delivery deadline elapsed while this job was queued.");
        } else if(delivery.getReceiverShift()!=null && (delivery.getExpectedReceiverAccount()==null
                || delivery.getDeliveryRoom()==null || !staffDuty.receiverStillOnDuty(delivery.getReceiverShift().getShiftId(),
                delivery.getExpectedReceiverAccount().getAccountId(),delivery.getDeliveryRoom().getRoomId()))) {
            job.setErrorCode("DELIVERY_RECEIVER_OFF_DUTY");
            job.setFailureReason("The expected receiver is no longer on duty in the delivery room.");
        } else return false;
        finish(job,TerminalStatus.FAILED);
        return true;
    }

    private boolean hasPhysicalWork(List<JobStep> visits) {
        return visits.stream().anyMatch(s->(s.getStartedAt()!=null || !s.getResolvedInputsJson().isEmpty())
                && !executionPolicy.isServer(s,s.getResolvedInputsJson()));
    }
    private void finish(Job job,TerminalStatus terminal) {
        boolean heldReturn=false;
        if(terminal!=TerminalStatus.RECOVERY_REQUIRED && deliveryRelease.requiresReconciliation(job)) {
            heldReturn=terminal==TerminalStatus.FAILED && !mapping.open(job.getJobId()) && deliveryRelease.stoppedReturn(job);
            deliveryRelease.retain(job);
            if(heldReturn) {
                // Keep the existing DB reservation and block dispatch even after the trip ends.
                job.setStopStatus(JobStopStatus.RECOVERY_REQUIRED);
                job.setStopConfirmedAt(clock.instant());
            } else terminal=TerminalStatus.RECOVERY_REQUIRED;
        }
        JobStep finishingStep=job.getSelectedJobStep();
        if(com.mediassistrover.backend.mapping.MappingLifecycleService.mapping(finishingStep) && "STOP".equals(finishingStep.getResolvedInputsJson().path("action").asText())
                && finishingStep.getStatus()!=JobStepStatus.SUCCEEDED && mapping.open(job.getJobId()))terminal=TerminalStatus.RECOVERY_REQUIRED;
        if(mapping.deferTerminal(job,terminal)) {updates.publishEvent(new RuntimeChanged(job.getJobId()));return;}
        JobFailureSummary.apply(job,terminal);
        Instant now=Instant.now(clock); job.setStatus(JobStatus.valueOf(terminal.name()));
        if (terminal!=TerminalStatus.RECOVERY_REQUIRED) job.setEndedAt(now);
        List<JobStep> all=steps.findByJobId(job.getJobId());
        if (terminal==TerminalStatus.CANCELLED || terminal==TerminalStatus.FAILED)
            for (JobStep step:all) if (step.getStartedAt()!=null && Set.of(JobStepStatus.RUNNING,JobStepStatus.RETRYING).contains(step.getStatus())) {
                step.setStatus(terminal==TerminalStatus.CANCELLED?JobStepStatus.CANCELLED:JobStepStatus.TIMED_OUT);
                step.setEndedAt(now);
            }
        for (JobTask task:tasks.findByJobJobIdOrderBySequenceNoAsc(job.getJobId())) {
            var selected=all.stream().filter(s->s.getJobTask().getJobTaskId().equals(task.getJobTaskId()) && s.getSelectedAt()!=null).toList();
            if (selected.isEmpty()) task.setStatus(JobTaskStatus.NOT_VISITED);
            else if (terminal!=TerminalStatus.RECOVERY_REQUIRED) {
                var executed=selected.stream().filter(s->!JobSuspensionService.suspendedExecution(s)).toList();
                // Every completed V6 round passed allRevisited. Keep the original failed MOVE in the audit.
                boolean retried=terminal==TerminalStatus.SUCCEEDED && PatrolDeferredCheckpoint.enabled(job);
                boolean succeeded=!executed.isEmpty() && executed.stream().allMatch(s->s.getStatus()==JobStepStatus.SUCCEEDED
                        || retried && PatrolDeferredCheckpoint.blocked(s));
                task.setStatus(succeeded?JobTaskStatus.SUCCEEDED:terminal==TerminalStatus.CANCELLED?JobTaskStatus.CANCELLED:JobTaskStatus.FAILED);
                task.setEndedAt(now);
            }
        }
        if (terminal==TerminalStatus.SUCCEEDED && job.getSelectedJobStep()!=null) {
            JsonNode root=resolver.runtimeContext(job.getSelectedJobStep());
            job.setResultJson(resolveMapping(job.getWorkflow().getOutputMappingJson(),root));
        }
        if (job.getServiceRequest()!=null && !heldReturn) {
            job.getServiceRequest().setStatus(terminal==TerminalStatus.SUCCEEDED?ServiceRequestStatus.COMPLETED:ServiceRequestStatus.valueOf(terminal.name()));
            if (terminal!=TerminalStatus.RECOVERY_REQUIRED) job.getServiceRequest().setCompletedAt(now);
        }
        if (job.getRobot()!=null) {
            if (terminal==TerminalStatus.RECOVERY_REQUIRED || heldReturn) job.getRobot().setStatus(RobotStatus.ERROR);
            else if (job.getRobot().getStatus()==RobotStatus.BUSY && jobs.findByRobotRobotIdAndStatusIn(job.getRobot().getRobotId(),
                    List.of(JobStatus.ACCEPTED,JobStatus.RUNNING,JobStatus.SUSPENDING,JobStatus.RECOVERY_REQUIRED)).stream()
                    .noneMatch(other->!other.getJobId().equals(job.getJobId()))) job.getRobot().setStatus(RobotStatus.IDLE);
        }
        event(job,job.getSelectedJobStep(),"BE_JOB_"+terminal.name(),json.createObjectNode());
        updates.publishEvent(new RuntimeChanged(job.getJobId()));
    }
    private JsonNode resolveMapping(JsonNode mapping,JsonNode root) {
        if (mapping.isObject()) {
            if (mapping.size()==1 && mapping.has("$ref")) {
                JsonNode value=root.at(mapping.path("$ref").asText());
                if (value.isMissingNode()) throw new BusinessRuleException("Unresolved workflow output "+mapping.path("$ref").asText());
                return value.deepCopy();
            }
            ObjectNode output=json.createObjectNode(); mapping.fields().forEachRemaining(e->output.set(e.getKey(),resolveMapping(e.getValue(),root))); return output;
        }
        if (mapping.isArray()) { var output=json.createArrayNode(); mapping.forEach(value->output.add(resolveMapping(value,root))); return output; }
        return mapping.deepCopy();
    }
    private void event(Job job,JobStep step,String type,JsonNode data) {
        Instant now=Instant.now(clock);
        events.save(JobEvent.builder().jobEventId(UUID.randomUUID()).job(job).robot(job.getRobot()).jobStep(step)
                .jobTask(step==null?null:step.getJobTask()).producerType(JobEventProducerType.SERVER)
                .producerSessionId(UUID.randomUUID()).sequenceNo(1).eventType(type).statusScope(step==null?"JOB":"JOB_STEP")
                .newStatus(step==null?job.getStatus().name():step.getStatus().name()).eventDataJson(data.deepCopy())
                .occurredAt(now).receivedAt(now).persistedAt(now).build());
    }
}
