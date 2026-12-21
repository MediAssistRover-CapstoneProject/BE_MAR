package com.mediassistrover.backend.mqtt;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.service.JobSuspensionService;
import com.mediassistrover.backend.service.NormalMoveFallPolicy;
import com.mediassistrover.backend.service.DeliverySosHandoverService;
import com.mediassistrover.backend.validation.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;

@Service @RequiredArgsConstructor
public class MqttStepDispatchService {
    public enum LocalizationContinuation { UNAVAILABLE, WAIT, READY }
    private static final Set<String> LOCALIZATION_WAIT_ERRORS = Set.of(
            "LOCALIZATION_RECOVERY_TIMEOUT", "LOCALIZATION_RECOVERY_EXHAUSTED",
            "LOCALIZATION_LOST", "LOCALIZATION_LOST_AT_GOAL");
    @org.springframework.beans.factory.annotation.Value("${app.workflow.localization-retry-wait-sec:45}")
    private int localizationRetryWaitSec=45;
    private final MqttProperties properties;
    private final com.mediassistrover.backend.validation.StepExecutionPolicy executionPolicy;
    private final MqttSessionRegistry registry;
    private final RobotMqttSessionRepository sessions;
    private final RobotCommandOutboxRepository commands;
    private final RobotTestSubmissionRepository robotTests;
    private final RobotRepository robots;
    private final StepInputContractValidator inputs;
    private final StepInputScopeValidator scope;
    private final MqttContractValidator contracts;
    private final MqttWire wire;
    private final Clock clock;
    private final com.mediassistrover.backend.service.OperationAuthorizationService operationAuthorization;
    private final com.mediassistrover.backend.service.NavigationProfileService navigationProfiles;
    private final com.mediassistrover.backend.mapping.MappingLifecycleService mapping;
    private final com.mediassistrover.backend.ai.AiSensingService ai;
    private final MqttRolloutService rollout;
    private final com.mediassistrover.backend.service.NavigationSessionService navigationSessions;
    private final org.springframework.context.ApplicationEventPublisher updates;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.mediassistrover.backend.service.RobotBatteryPolicyService> batteryPolicy;
    @org.springframework.beans.factory.annotation.Autowired
    private JobStepRepository jobSteps;

    public boolean supportsDeliverySos(UUID robotId) {
        var session = sessions.findById(robotId).orElse(null);
        // Pickup still requires the sender's QR, even for a face delivery.
        return supportsSosUnlockSession(session) && hasCapability(session.getHelloJson(), "staff-qr-scan-v1");
    }

    public boolean supportsSosUnlock(UUID robotId) {
        return supportsSosUnlockSession(sessions.findById(robotId).orElse(null));
    }

    private boolean supportsSosUnlockSession(RobotMqttSession session) {
        return session != null && registry.fresh(session) && session.getHelloJson() != null
                && "STAFF_VERIFIED".equals(session.getHelloJson().path("unlockPolicy").asText())
                && hasCapability(session.getHelloJson(), "delivery-sos-handover-v1")
                && hasCapability(session.getHelloJson(), "secure-unlock-v1");
    }

    public boolean waitingForSosReturnPose(JobStep step) {
        if (!DeliverySosHandoverService.MOVE.equals(step.getStepCodeSnapshot())
                || commands.findByJobStepId(step.getJobStepId()).isPresent()) return false;
        Robot robot=step.getJobTask().getJob().getRobot();
        var session=sessions.findById(robot.getRobotId()).orElse(null);
        return !registry.fresh(session) || !navigationSessions.localized(robot.getRobotId(),session)
                || navigationProfiles.ready(robot,session,step.getResolvedInputsJson())==null;
    }

    /**
     * Reuse the graph visit only after the executed attempt has a durable stopped receipt.
     * The caller holds Job and the normal MQTT control path has already run.
     */
    public LocalizationContinuation localizationContinuation(Job job,JobStep step,Instant now) {
        return localizationContinuation(job,step,now,false);
    }

    public LocalizationContinuation localizationContinuation(Job job,JobStep step,Instant now,boolean allowSearch) {
        if(localizationRetryWaitSec<=0 || job.getSchemaVersion()!=3 || job.getRobot()==null
                || job.getCancelRequestedAt()!=null || step==null || step.getStatus()!=JobStepStatus.FAILED
                || !"MOVE".equals(step.getStepTypeSnapshot()) || step.getErrorCode()==null
                || !LOCALIZATION_WAIT_ERRORS.contains(step.getErrorCode()) || step.getStartedAt()==null
                || step.getEndedAt()==null || !step.getEndedAt().plusSeconds(Math.min(localizationRetryWaitSec,120)).isAfter(now)
                || step.getInterruptionReason()!=null && !"JOB_SUSPEND".equals(step.getInterruptionReason()))
            return LocalizationContinuation.UNAVAILABLE;
        Robot robot=robots.findByIdForUpdate(job.getRobot().getRobotId()).orElseThrow();
        var previous=commands.findByJobStepId(step.getJobStepId()).orElse(null);
        if(previous==null || previous.getSendAttempts()<1 || !"COMPLETED".equals(previous.getState())
                || !Boolean.TRUE.equals(previous.getPhysicalStopConfirmed())
                || !step.getOperationKey().equals(previous.getOperationKey()) || !job.getJobId().equals(previous.getJobId())
                || !robot.getRobotId().equals(previous.getRobotId()) || previous.getNavigationProfileHash()==null)
            return LocalizationContinuation.UNAVAILABLE;
        var context=previous.getPayloadJson().path("navigationContext");
        if(!context.isObject() || !navigationSessions.matchesStoppedRetry(robot.getRobotId(),context))
            return LocalizationContinuation.UNAVAILABLE;
        var receipt=step.getErrorDetailsJson();
        if(receipt!=null && "SENSORS_NOT_READY".equals(receipt.path("details").path("causeCode").asText())
                && receipt.path("details").path("mapPoseFresh").asBoolean())
            return LocalizationContinuation.UNAVAILABLE;
        var session=sessions.lock(robot.getRobotId()).orElse(null);
        if(session==null || !session.getTransportSessionId().toString().equals(previous.getPayloadJson().path("transportSessionId").asText()))
            return LocalizationContinuation.UNAVAILABLE;
        var heartbeat=session.getHeartbeatJson();
        if(allowSearch && heartbeat!=null && registry.fresh(session)
                && "POSE_RESEED_REQUIRED".equals(heartbeat.at("/telemetry/localization/reason").asText())
                && navigationSessions.requestStoppedSearch(job,session,context))
            return LocalizationContinuation.WAIT;
        if(!registry.fresh(session) || heartbeat==null || session.getLastHeartbeatAt()==null
                || !session.getLastHeartbeatAt().isAfter(step.getEndedAt())
                || !session.getLastHeartbeatAt().isAfter(now.minusSeconds(5))
                || !"IDLE".equals(heartbeat.path("status").asText()) || !heartbeat.path("activeJobStepId").isNull()
                || !"LOCALIZED".equals(heartbeat.path("telemetry").path("localization").path("reason").asText())
                || !navigationSessions.localized(robot.getRobotId(),session))
            return LocalizationContinuation.WAIT;
        var telemetry=heartbeat.path("telemetry");
        var scan=telemetry.path("scan");
        var odom=telemetry.path("odom_speed");
        if(!scan.path("value").asBoolean() || scan.path("age_sec").asDouble(99)>.75
                || odom.path("age_sec").asDouble(99)>.5 || Math.abs(odom.path("value").asDouble(99))>.02)
            return LocalizationContinuation.WAIT;
        var profile=navigationProfiles.ready(robot,session,step.getResolvedInputsJson());
        if(profile==null)return LocalizationContinuation.WAIT;
        return navigationProfiles.sameRouteAfterReseed(robot, context, previous.getNavigationProfileHash(), profile) ? LocalizationContinuation.READY
                : LocalizationContinuation.UNAVAILABLE;
    }

    public void requireActionSupported(Step step) {
        if(!executionPolicy.requiresMqtt(step))throw new BusinessRuleException("Step is backend-owned and cannot use MQTT dispatch");
        if (!properties.isEnabled() || !properties.isDispatchEnabled() || properties.getRobotIds().isEmpty()
                || !properties.getEnabledStepTypes().contains(step.getStepType().name()))
            throw new BusinessRuleException("Step "+step.getStepCode()+" awaits configured MQTT dispatch; keep workflow DRAFT");
        ObjectNode params=((ObjectNode)step.getParamsJson()).deepCopy();params.setAll((ObjectNode)step.getInputMappingJson());
        boolean secureUnlock=step.getStepType()==StepType.CONTROL_HARDWARE
                && Set.of("UNLOCK_COMPARTMENT","UNLOCK").contains(params.path("action").asText())
                && "STAFF_VERIFIED".equals(params.path("authorization").path("mode").asText());
        if (step.getStepType()==StepType.CONTROL_HARDWARE && !Set.of("LOCK_COMPARTMENT","LOCK").contains(params.path("action").asText())
                && !secureUnlock && !(properties.isAllowCommissioningUnlock() && HardwareCommissioningWorkflow.unlockWithoutGrant(step)))
            throw new BusinessRuleException("Official UNLOCK awaits Pi STAFF_VERIFIED enforcement and a confirmed HELLO/output contract; keep workflow DRAFT");
        if (step.getStepType()==StepType.EXECUTE_SENSING && "MAPPING".equals(params.path("sensing_type").asText()))mapping.requireSupported(step);
        if(step.getStepType()==StepType.EXECUTE_SENSING && com.mediassistrover.backend.ai.AiSensingService.TYPES.contains(params.path("sensing_type").asText()))ai.requireEnabled();
        if (step.getStepType()==StepType.EXECUTE_SENSING && !Set.of("ROBOT_HEALTH","SIDE_CLEARANCE","MAPPING","CROWD_DENSITY","RESTRICTED_ZONE","PATROL_FALL","VOICE_CAPTURE","AUDIO_LOOPBACK").contains(params.path("sensing_type").asText()))
            throw new BusinessRuleException("Sensing action is outside the integrated Pi contract; keep workflow DRAFT");
        if (step.getStepType()==StepType.INTERACT && (!"SPEAK".equals(params.path("action").asText()) || step.getInputMappingJson().has("action")))
            throw new BusinessRuleException("Only fixed INTERACT/SPEAK is executed by Pi");
        if (step.getStepType()==StepType.WAIT && !"DURATION".equals(params.path("wait_type").asText()))
            throw new BusinessRuleException("Only WAIT/DURATION is executed by Pi");
    }

    @Transactional
    public void dispatch(JobStep step) {
        if(!step.isMappingCleanup() && !rollout.dispatchAllowed())return;
        if (!properties.isEnabled() || !properties.isDispatchEnabled() && !step.isMappingCleanup()) return;
        Job job=step.getJobTask().getJob();
        if (!job.isBeOrchestrated() || (job.getStatus()!=JobStatus.RUNNING && !(job.getStatus()==JobStatus.CANCELLED && job.stopOutstanding() && step.isMappingCleanup())) || job.getSelectedJobStep()==null
                || !job.getSelectedJobStep().getJobStepId().equals(step.getJobStepId()) || step.getStatus()!=JobStepStatus.PENDING
                || executionPolicy.isServer(step,step.getResolvedInputsJson())) throw new BusinessRuleException("Dispatch requires selected PENDING Pi step");
        if(step.getInterruptionReason()!=null || job.getCancelRequestedAt()!=null && !step.isMappingCleanup())return;
        // Configuration/catalog changes after commit must not reinterpret an existing operation.
        if (commands.findByJobStepId(step.getJobStepId()).isPresent()) return;
        if(mapping.open(job.getJobId()) && !com.mediassistrover.backend.mapping.MappingLifecycleService.mapping(step))
            throw new BusinessRuleException("Open mapping permits only MAPPING/SAVE or STOP Pi actions");
        boolean unlock="CONTROL_HARDWARE".equals(step.getStepTypeSnapshot())
                && "UNLOCK_COMPARTMENT".equals(step.getResolvedInputsJson().path("action").asText());
        boolean commissioning=unlock && properties.isAllowCommissioningUnlock()
                && HardwareCommissioningWorkflow.unlockWithoutGrant(step.getStep());
        if(unlock && !commissioning) operationAuthorization.requireBound(step,step.getResolvedInputsJson().path("authorization"));
        if(!step.isMappingCleanup())requireActionSupported(step.getStep());
        if(com.mediassistrover.backend.mapping.MappingLifecycleService.mapping(step))mapping.requireBound(step);
        ObjectNode business=((ObjectNode)step.getResolvedInputsJson()).deepCopy();
        if(unlock) business.remove("authorization");
        scope.validate(step.getStep(),business,job);
        if (job.getRobot()==null || !properties.manages(job.getRobot().getRobotId())) throw new BusinessRuleException("Robot is not enrolled for MQTT");
        robots.findByIdForUpdate(job.getRobot().getRobotId()).orElseThrow();
        var battery=batteryPolicy==null?null:batteryPolicy.getIfAvailable();
        if(!step.isMappingCleanup() && battery!=null && battery.publicationBlocked(job))return;
        RobotMqttSession session=sessions.lock(job.getRobot().getRobotId()).orElse(null);
        if (!registry.fresh(session)) return;
        if(commissioning && !HardwareCommissioningWorkflow.piSupportsUnlock(session.getHelloJson()))
            throw new BusinessRuleException("Commissioning UNLOCK must be enabled on both BE and Pi");
        boolean mixedCommissioning=commissioning
                && !"COMMISSIONING_ONLY".equals(session.getHelloJson().path("unlockPolicy").asText());
        if (mixedCommissioning && (!"ROBOT_TEST".equals(job.getWorkflow().getServiceType())
                || robotTests.findById(job.getInputJson().path("test_request_key").asText())
                        .map(RobotTestSubmission::getJobId).filter(job.getJobId()::equals).isEmpty())) {
            throw new BusinessRuleException("Commissioning UNLOCK alongside staff QR requires an administrator robot test");
        }
        if(unlock && !commissioning && (!"STAFF_VERIFIED".equals(session.getHelloJson().path("unlockPolicy").asText())
                || !hasCapability(session.getHelloJson(),"secure-unlock-v1")))
            throw new BusinessRuleException("Official UNLOCK requires Pi STAFF_VERIFIED and secure-unlock-v1");
        boolean sosPickup = "MOVE_SENDER".equals(step.getStepCodeSnapshot()) && job.getWorkflow().getInputUiJson()!=null
                && job.getWorkflow().getInputUiJson().path("deliverySosHandover").asBoolean();
        if ((sosPickup || Set.of(DeliverySosHandoverService.MOVE, "UNLOCK_SOS").contains(step.getStepCodeSnapshot()))
                && !hasCapability(session.getHelloJson(),"delivery-sos-handover-v1"))
            throw new BusinessRuleException("Pi does not support the delivery SOS handover");
        if(com.mediassistrover.backend.mapping.MappingLifecycleService.mapping(step) && !session.getHelloJson().path("mappingEnabled").asBoolean())
            throw new BusinessRuleException("Pi does not enable mapping");
        if (session.getHelloJson().path("simulation").asBoolean() && !properties.isAllowSimulation()) throw new BusinessRuleException("Simulation dispatch is disabled");
        boolean enabled=false;for (var type:session.getHelloJson().path("enabledStepTypes")) if (step.getStepTypeSnapshot().equals(type.asText())) enabled=true;
        if (!enabled) throw new BusinessRuleException("Pi does not enable selected StepType");
        if (step.getResolvedInputsJson().path("fall_detection").asBoolean()
                && (!com.mediassistrover.backend.service.PatrolWorkflowService.isPatrol(job.getWorkflow())
                || !com.mediassistrover.backend.service.PatrolWorkflowService.fallCapable(session)))
            throw new BusinessRuleException("Patrol fall detection requires an opted-in Pi and a patrol workflow");
        if ("MOVE".equals(step.getStepTypeSnapshot()) && (job.getMap()==null || job.getRobot().getCurrentMap()==null
                || !job.getMap().getMapId().equals(job.getRobot().getCurrentMap().getMapId()) || job.getMap().getAssetHash()==null
                || !job.getMap().getAssetHash().equalsIgnoreCase(Objects.toString(job.getRobot().getMapAssetHash(),""))))
            throw new BusinessRuleException("MOVE requires matching map UUID and asset hash");
        String profileHash=null;
        com.fasterxml.jackson.databind.JsonNode aiProfile=com.mediassistrover.backend.ai.AiSensingService.ai(step)?ai.bind(step):null;
        if("MOVE".equals(step.getStepTypeSnapshot())) {
            profileHash=navigationProfiles.ready(job.getRobot(),session,step.getResolvedInputsJson());
            if(profileHash==null) return;
            if(step.getResumedFromJobStepId()!=null && jobSteps!=null && jobSteps.findById(step.getResumedFromJobStepId())
                    .filter(JobSuspensionService::stoppedForLocalizationRetry).isPresent()) {
                var original=commands.findByJobStepId(step.getResumedFromJobStepId()).orElseThrow();
                var originalContext = original.getPayloadJson().path("navigationContext");
                if(!"COMPLETED".equals(original.getState()) || !Boolean.TRUE.equals(original.getPhysicalStopConfirmed())
                            || !navigationSessions.matchesStoppedRetry(session.getRobotId(), originalContext)
                            || !navigationProfiles.sameRouteAfterReseed(job.getRobot(), originalContext, original.getNavigationProfileHash(), profileHash)
                            || !session.getTransportSessionId().toString().equals(original.getPayloadJson().path("transportSessionId").asText())
                            || !step.getResolvedInputsJson().equals(original.getPayloadJson().path("step").path("params")))
                    throw new BusinessRuleException("Localization retry differs from the stopped MOVE");
            }
        }
        if (!commands.findByRobotIdAndStateIn(session.getRobotId(),List.of("PENDING","PUBLISHING","PUBLISHED","ACKNOWLEDGED","STARTED","RECOVERY_REQUIRED")).isEmpty())
            throw new BusinessRuleException("Robot already has an unresolved Pi command");
        ObjectNode params=((ObjectNode)step.getResolvedInputsJson()).deepCopy();
        if ("EXECUTE_SENSING".equals(step.getStepTypeSnapshot()) && "PATROL_FALL".equals(params.path("sensing_type").asText())
                && params.path("window_sec").asDouble(3) < 3
                && !hasCapability(session.getHelloJson(), "patrol-fall-short-v1"))
            throw new BusinessRuleException("Short patrol observation requires an updated Pi with continuous fall monitoring");
        if(params.has("path_search") && !hasCapability(session.getHelloJson(),"group-path-budget-v1"))
            throw new BusinessRuleException("Grouped path-search policy requires Pi group-path-budget-v1 capability");
        // Metadata permitted in BE templates is never sent as GPIO/authorization or unrelated business data.
        if ("CONTROL_HARDWARE".equals(step.getStepTypeSnapshot())) {params.remove(List.of("maxAttempts","service_request_id"));
            if ("LOCK".equals(params.path("action").asText())) params.put("action","LOCK_COMPARTMENT");}
        inputs.validatePiParams(step.getStep(),params);
        UUID commandId=UUID.randomUUID();Instant now=Instant.now(clock).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        Instant expiresAt = now.plusSeconds(properties.getCommandTtlSec());
        Instant batteryDeadline=battery==null?null:battery.commandDeadline(job);
        if(batteryDeadline!=null) {
            if(!batteryDeadline.isAfter(now))return;
            if(batteryDeadline.isBefore(expiresAt))expiresAt=batteryDeadline;
        }
        if (unlock && !commissioning) {
            Instant grantExpiry = Instant.parse(params.path("authorization").path("valid_until").asText());
            if (!grantExpiry.isAfter(now)) throw new BusinessRuleException("UNLOCK authorization has expired");
            if (grantExpiry.isBefore(expiresAt)) expiresAt = grantExpiry;
        }
        ObjectNode command=wire.object().put("protocolVersion","1.0").put("contract","MAR-STEP-2").put("messageType","COMMAND")
                .put("commandId",commandId.toString()).put("correlationId",commandId.toString()).put("robotId",session.getRobotId().toString())
                .put("transportSessionId",session.getTransportSessionId().toString()).put("commandType","EXECUTE_STEP")
                .put("expiresAt",expiresAt.toString());
        if (mixedCommissioning) {
            command.put("commissioningUnlock", true);
        }
        ObjectNode action=command.putObject("step").put("jobId",job.getJobId().toString()).put("jobStepId",step.getJobStepId().toString())
                .put("stepId",step.getStep().getStepId().toString()).put("stepCode",step.getStepCodeSnapshot()).put("stepType",step.getStepTypeSnapshot())
                .put("visitNo",step.getVisitNo()).put("operationKey",step.getOperationKey()).put("timeoutSec",step.getTimeoutSecSnapshot());action.set("params",params);
        if("MOVE".equals(step.getStepTypeSnapshot())){
            var context=navigationSessions.commandContext(session.getRobotId(),profileHash);
            if(context!=null){
                command.set("navigationContext",context);
                if (NormalMoveFallPolicy.eligible(job, step) && NormalMoveFallPolicy.capable(session.getHelloJson()))
                    command.put("fallObservation", true);
                // Opt in per frozen operation only after this Pi process has
                // advertised support. Old Pi/BE peers keep the two-event flow.
                if(hasCapability(session.getHelloJson(),"move-start-commit-v1"))command.put("startMode","ACCEPT_AND_START");
            }
        } else if ("INTERACT".equals(step.getStepTypeSnapshot()) && "SPEAK".equals(params.path("action").asText())
                && hasCapability(session.getHelloJson(),"speak-start-commit-v1")) {
            command.put("startMode","ACCEPT_AND_START");
        }
        contracts.command(command);
        // A resumed MOVE rechecks localization and hold ownership after the
        // commit before counting its first send. START/SAVE retain their
        // prepared publication and mapping lifecycle transaction.
        boolean resumedMove = "MOVE".equals(step.getStepTypeSnapshot()) && step.getResumedFromJobStepId()!=null;
        if(!resumedMove)mapping.publishing(step);
        commands.save(RobotCommandOutbox.builder().commandId(commandId).robotId(session.getRobotId()).jobId(job.getJobId()).jobStepId(step.getJobStepId())
                .operationKey(step.getOperationKey()).navigationProfileHash(profileHash).aiProfileSnapshotJson(aiProfile)
                .payloadJson(command).expiresAt(expiresAt).state(resumedMove?"PENDING":"PUBLISHING")
                .sendAttempts(resumedMove?0:1).lastPublishAt(resumedMove?null:now).createdAt(now).build());
        updates.publishEvent(new MqttDurablePublisher.CommandQueued(commandId,
            resumedMove?null:new MqttPublicationPlans.Publication(commandId,session.getRobotId(),session.getTransportSessionId(),command.deepCopy())));
    }

    private boolean hasCapability(com.fasterxml.jackson.databind.JsonNode hello,String expected) {
        for(var capability:hello.path("capabilities")) if(expected.equals(capability.asText())) return true;
        return false;
    }
}
