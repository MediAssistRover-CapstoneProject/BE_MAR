package com.mediassistrover.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.mediassistrover.backend.ai.PatrolFallEventService.PatientLocation;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.*;
import com.mediassistrover.backend.mqtt.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.DevicePrincipal;
import com.mediassistrover.backend.service.*;
import com.mediassistrover.backend.entity.DetectionEvent;
import com.mediassistrover.backend.entity.Job;
import com.mediassistrover.backend.entity.Robot;
import com.mediassistrover.backend.entity.Zone;
import org.springframework.context.ApplicationEventPublisher;
import com.mediassistrover.backend.validation.DeviceResourceScopePolicy;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import java.math.*;
import java.time.*;
import java.util.*;

/** One shared EC2 inference supplies both floor suspicion and registered ground anchors. */
@Service @RequiredArgsConstructor
public class RestrictedZoneEventService {
    static final String KEN_BODY_PAIR = "KEN_BODY_PAIR";

    /** Patrol sends both identifiers. Independent monitoring omits both and never borrows another job's step. */
    @Schema(name="RestrictedZoneObservationRequest")
    public record Request(@NotNull UUID eventId,UUID jobId,UUID jobStepId,
                          @NotNull Instant detectedAt,@NotBlank @Size(max=100) String algorithm,
                          @NotNull @DecimalMin("0.5") @DecimalMax("1") BigDecimal confidence,
                          @NotNull UUID zoneId,@NotNull @PositiveOrZero Long trackId,
                          @NotNull @Valid PatientLocation personLocation,
                          @Schema(description="FEET uses both ankles. KEN_BODY and KEN_BOX are preview only. "
                                  + "KEN_BODY_PAIR is event only and requires two samples, each measuring both hips. "
                                  + "Shoulders or a single hip do not qualify.",
                                  allowableValues={"FEET","KEN_BODY","KEN_BOX",KEN_BODY_PAIR},defaultValue="FEET")
                          @Pattern(regexp="FEET|KEN_BODY|KEN_BOX|KEN_BODY_PAIR") String locationSource,
                          @Schema(description="Earlier hip sample for KEN_BODY_PAIR, up to 1 s and 0.10 m from personLocation")
                          @Valid PatientLocation previousBodyLocation,
                          @Schema(description="Confidence of previousBodyLocation for KEN_BODY_PAIR")
                          @DecimalMin("0.75") @DecimalMax("1") BigDecimal previousConfidence) {
        // Older Pi releases only sent paired feet.
        public Request {
            if(locationSource==null) locationSource="FEET";
        }
        public Request(UUID eventId,UUID jobId,UUID jobStepId,Instant detectedAt,String algorithm,
                       BigDecimal confidence,UUID zoneId,Long trackId,PatientLocation personLocation) {
            this(eventId,jobId,jobStepId,detectedAt,algorithm,confidence,zoneId,trackId,personLocation,null);
        }
        public Request(UUID eventId,UUID jobId,UUID jobStepId,Instant detectedAt,String algorithm,
                       BigDecimal confidence,UUID zoneId,Long trackId,PatientLocation personLocation,String locationSource) {
            this(eventId,jobId,jobStepId,detectedAt,algorithm,confidence,zoneId,trackId,personLocation,locationSource,null,null);
        }

        private void requireSource(boolean formal) {
            if(KEN_BODY_PAIR.equals(locationSource)) {
                if(!formal || previousBodyLocation==null || previousConfidence==null)
                    throw new BusinessRuleException("KEN_BODY_PAIR requires a formal event with two hip measurements");
            } else {
                if(previousBodyLocation!=null || previousConfidence!=null)
                    throw new BusinessRuleException("Previous hip evidence is only valid for KEN_BODY_PAIR");
                if("FEET".equals(locationSource))return;
                if(formal || !("KEN_BODY".equals(locationSource) || "KEN_BOX".equals(locationSource)))
                    throw new BusinessRuleException("Only paired ankles or confirmed hip measurements can raise an intrusion");
            }
            if(!RobotFallEventService.kenModel(algorithm))
                throw new BusinessRuleException("Ken location source requires a Ken model");
        }
    }
    @Schema(name="RestrictedZoneEventResult")
    public record Result(UUID detectionEventId,UUID alertId,boolean duplicate) { }
    private final DeviceResourceScopePolicy scope;
    private final JobRepository jobs;
    private final RobotRepository robots;
    private final ZoneRepository zones;
    private final RobotMqttSessionRepository links;
    private final RobotNavigationSessionRepository sessions;
    private final MqttSessionRegistry registry;
    private final NavigationSessionService navigation;
    private final NavigationProfileService profiles;
    private final PatrolFallEventService locationEvidence;
    private final DetectionEventRepository detections;
    private final RestrictedIntrusionAlertService alerts;
    private final MonitoringReceiptService receipts;
    private final RobotCommandOutboxRepository commands;
    private final MqttWire wire;
    private final Clock clock;
    private final ApplicationEventPublisher notices;
    private final AlertRepository inbox;

    @Transactional(readOnly=true)
    public JsonNode profile(UUID zoneId,DevicePrincipal device) {
        scope.requireCurrentDevice(device);
        var job=jobs.findByRobotRobotIdAndStatusIn(device.robotId(),List.of(JobStatus.RUNNING)).stream()
                .filter(j->JobOccupancyPolicy.patrol(j) && j.getStatus()==JobStatus.RUNNING).findFirst()
                .orElseThrow(()->new BusinessRuleException("No running patrol"));
        var step=job.getSelectedJobStep();
        if(step==null || !"EXECUTE_SENSING".equals(step.getStepTypeSnapshot())
                || !zoneId.toString().equals(step.getResolvedInputsJson().path("zone_id").asText()))
            throw new BusinessRuleException("Zone differs from the current sensing checkpoint");
        var command=commands.findByJobStepId(step.getJobStepId()).orElseThrow();
        var frozen=command.getAiProfileSnapshotJson();
        if(frozen==null || !"RESTRICTED_ZONE".equals(frozen.path("sensing_type").asText()))
            throw new BusinessRuleException("Restricted checkpoint has no commissioned producer profile");
        return frozen.deepCopy();
    }

    private Job patrol(Request request, DevicePrincipal device, boolean lock) {
        if((request.jobId()==null)!=(request.jobStepId()==null))
            throw new BusinessRuleException("jobId and jobStepId must both be supplied or both omitted");
        var job=request.jobId()==null?null:(lock ? jobs.lockById(request.jobId()) : jobs.findById(request.jobId()))
                .orElseThrow(()->new ResourceNotFoundException("Patrol job not found"));
        if(job!=null && (job.getRobot()==null || !device.robotId().equals(job.getRobot().getRobotId())))
            throw new org.springframework.security.access.AccessDeniedException("Patrol is outside this Device scope");
        return job;
    }

    /** A first valid exposure is informational only. Never acquire mission write locks here. */
    @Transactional(readOnly=true, isolation=Isolation.READ_COMMITTED)
    public boolean observe(Request request, DevicePrincipal device) {
        var robot=scope.requireCurrentDevice(device);
        request.requireSource(false);
        var job=patrol(request,device,false);
        var now=clock.instant();
        if(!request.detectedAt().isAfter(now.minusSeconds(5)))
            throw new BusinessRuleException("Restricted preview expired");
        var zone=verify(request,robot,job,now,false);
        if(inbox.findActiveRestrictedByRobotId(robot.getRobotId()).stream().anyMatch(a ->
                a.getZone()!=null && request.zoneId().equals(a.getZone().getZoneId())))return false;
        notices.publishEvent(new RestrictedObservations.Hint(request.eventId(),robot.getRobotId(),
                zone.getMap().getMapId(),zone.getZoneId(),zone.getZoneName(),request.trackId(),
                "SUSPECTED",request.detectedAt(),request.detectedAt().isAfter(now)
                        ? now.plusSeconds(5) : request.detectedAt().plusSeconds(5),request.locationSource()));
        return true;
    }

    @Transactional(readOnly=true)
    public void clearObservation(UUID id, DevicePrincipal device) {
        notices.publishEvent(new RestrictedObservations.Cleared(scope.requireCurrentDevice(device).getRobotId(),id));
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Result record(Request request,DevicePrincipal device) {
        var authenticated=scope.requireCurrentDevice(device);
        request.requireSource(true);
        var job=patrol(request,device,true);
        var robot=robots.findByIdForUpdate(authenticated.getRobotId()).orElseThrow();
        var payload=wire.object().put("event_id",request.eventId().toString()).put("zone_id",request.zoneId().toString())
                .put("track_id",request.trackId()).put("detected_at",request.detectedAt().toString())
                .put("algorithm",request.algorithm()).put("confidence",request.confidence());
        if(job!=null)payload.put("job_id",request.jobId().toString()).put("job_step_id",request.jobStepId().toString());
        payload.set("person_location",PatrolFallEventService.patientPayload(request.personLocation(),wire));
        // Preserve the original FEET receipt hash across upgrades. Bind both hip samples to a paired event.
        if(KEN_BODY_PAIR.equals(request.locationSource())) {
            payload.put("location_source",KEN_BODY_PAIR).put("previous_confidence",request.previousConfidence());
            payload.set("previous_body_location",PatrolFallEventService.patientPayload(request.previousBodyLocation(),wire));
        }
        var replay=receipts.duplicateRestrictedZone(request.eventId(),robot,payload);
        if(replay.isPresent())return new Result(UUID.fromString(replay.get().path("detection_event_id").asText()),
                UUID.fromString(replay.get().path("alert_id").asText()),true);
        Instant now=clock.instant();
        var zone=verify(request,robot,job,now,true);
        var map=zone.getMap();
        var step=job==null?null:job.getSelectedJobStep();
        var person=request.personLocation();
        if(detections.existsById(request.eventId()))throw new ConflictException("Detection event ID already exists");
        var data=payload.deepCopy().put("source","SHARED_POSE_RGBD").put("map_id",map.getMapId().toString())
                .put("location_source",request.locationSource());
        var detection=detections.saveAndFlush(DetectionEvent.builder().detectionEventId(request.eventId()).robot(robot)
                .map(map).zone(zone).eventType(DetectionEventType.RESTRICTED_INTRUSION).locationBasis(DetectionLocationBasis.OBJECT)
                .xM(person.xM()).yM(person.yM()).confidenceScore(request.confidence().setScale(4,RoundingMode.HALF_UP))
                .modelVersion(request.algorithm()).eventPayloadJson(data).detectedAt(request.detectedAt()).receivedAt(now).build());
        var alert=alerts.recordTracked(detection,step);
        receipts.recordRestrictedZone(request.eventId(),robot,payload,wire.object()
                .put("detection_event_id",detection.getDetectionEventId().toString()).put("alert_id",alert.getAlertId().toString()));
        return new Result(detection.getDetectionEventId(),alert.getAlertId(),false);
    }

    private Zone verify(Request request, Robot robot, Job job, Instant now, boolean lock) {
        var step=job==null?null:job.getSelectedJobStep();
        if(job!=null && (!JobOccupancyPolicy.patrol(job) || job.getStatus()!=JobStatus.RUNNING || job.getCancelRequestedAt()!=null
                || step==null || !request.jobStepId().equals(step.getJobStepId())
                || !Set.of("MOVE","EXECUTE_SENSING").contains(step.getStepTypeSnapshot())
                || step.getStatus()!=JobStepStatus.RUNNING))
            throw new BusinessRuleException("Restricted observation requires the current running patrol step");
        if(request.detectedAt().isBefore(now.minusSeconds(15)) || request.detectedAt().isAfter(now.plusSeconds(2)))
            throw new BusinessRuleException("Restricted observation timestamp must be fresh");
        var link=links.findById(robot.getRobotId()).orElse(null);
        if(link==null || !registry.observationFresh(link) || link.getHelloJson()==null
                || link.getHelloJson().path("simulation").asBoolean()
                || !hasCapability(link.getHelloJson().path("capabilities"),"continuous-restricted-v1"))
            throw new BusinessRuleException("Restricted observation requires a live opted-in Pi");
        var map=job==null?robot.getCurrentMap():job.getMap();
        var zone=(lock ? zones.lockById(request.zoneId()) : zones.findById(request.zoneId()))
                .orElseThrow(()->new ResourceNotFoundException("Zone not found"));
        if(map==null || robot.getCurrentMap()==null || !map.getMapId().equals(robot.getCurrentMap().getMapId())
                || !zone.isActive() || zone.getZoneType()!=ZoneType.KEEP_OUT || !map.getMapId().equals(zone.getMap().getMapId()))
            throw new BusinessRuleException("Restricted zone must be active in the robot's current map");
        var session=sessions.findById(robot.getRobotId()).orElseThrow(()->new BusinessRuleException("Navigation session required"));
        navigation.requireReadyContext(robot.getRobotId(),session.getSessionId(),map.getMapId());
        // The patrol dispatch already verifies its navigation profile. Standalone reports
        // have no such dispatch, so verify the live map and zone catalogue here.
        if(job==null && !profiles.currentProfileAcknowledged(robot,link))
            throw new BusinessRuleException("Restricted observation requires the current acknowledged navigation profile");
        var viewpoint=locationEvidence.viewpoint(session,request.detectedAt());
        var person=PatrolFallEventService.verifiedPatientLocation(request.detectedAt(),request.personLocation(),session,map,viewpoint);
        requirePosition(zone,person,request.locationSource(),request.confidence());
        if(KEN_BODY_PAIR.equals(request.locationSource())) {
            var previous=request.previousBodyLocation();
            var at=previous.capturedAt();
            if(at==null || !at.isBefore(person.capturedAt()) || at.isBefore(person.capturedAt().minusSeconds(1)))
                throw new BusinessRuleException("Hip samples must be ordered and at most one second apart");
            // The same live viewpoint must be within the two-second pose window of both exposures.
            if(viewpoint.capturedAt().isAfter(at.plusSeconds(2)))
                throw new BusinessRuleException("Robot viewpoint is too late for the previous hip sample");
            var first=PatrolFallEventService.verifiedPatientLocation(at,previous,session,map,viewpoint);
            requirePosition(zone,first,KEN_BODY_PAIR,request.previousConfidence());
            double dx=person.xM().doubleValue()-first.xM().doubleValue();
            double dy=person.yM().doubleValue()-first.yM().doubleValue();
            if(Math.hypot(dx,dy)>.10+1e-9)
                throw new BusinessRuleException("Hip positions must be within 0.10 m of each other");
        }
        return zone;
    }

    private static void requirePosition(Zone zone,PatientLocation person,String source,BigDecimal confidence) {
        if(person==null || person.floorHeightM()==null || person.floorHeightM().abs().compareTo(new BigDecimal("0.30"))>0
                || !inside(zone.getPolygonJson(),person.xM().doubleValue(),person.yM().doubleValue()))
            throw new BusinessRuleException("Restricted observation requires a valid position inside the zone");
        if(!"FEET".equals(source)) {
            boolean body=!"KEN_BOX".equals(source);
            if(confidence==null || confidence.compareTo(BigDecimal.valueOf(body ? .75 : .80))<0
                    || confidence.compareTo(BigDecimal.ONE)>0
                    || person.rangeM().compareTo(BigDecimal.valueOf(4))>0
                    || person.floorHeightM().compareTo(BigDecimal.valueOf(-.08))<0
                    || !clearOfBoundary(zone.getPolygonJson(),person.xM().doubleValue(),
                                        person.yM().doubleValue(),body ? .05 : .07))
                throw new BusinessRuleException("Ken estimate lacks sufficient depth quality or zone clearance");
        }
    }
    // Recheck the Pi's metric margin against every edge, including concave corners.
    private static boolean clearOfBoundary(JsonNode polygon,double x,double y,double margin) {
        var points=polygon.isObject()?polygon.path("points"):polygon;
        for(int i=0,j=points.size()-1;i<points.size();j=i++) {
            var a=points.get(j);var b=points.get(i);
            double ax=a.get(0).asDouble(),ay=a.get(1).asDouble();
            double dx=b.get(0).asDouble()-ax,dy=b.get(1).asDouble()-ay;
            double lengthSquared=dx*dx+dy*dy;
            double t=lengthSquared==0 ? 0 : Math.clamp(((x-ax)*dx+(y-ay)*dy)/lengthSquared,0.,1.);
            if(!(Math.hypot(x-ax-t*dx,y-ay-t*dy)+1e-9>=margin))return false;
        }
        return true;
    }
    private static boolean hasCapability(JsonNode values,String value) {
        for(var entry:values)if(value.equals(entry.asText()))return true;
        return false;
    }
    static boolean inside(JsonNode polygon,double x,double y) {
        var points=polygon.isObject()?polygon.path("points"):polygon;
        if(!points.isArray() || points.size()<3)return false;
        boolean inside=false;
        for(int i=0,j=points.size()-1;i<points.size();j=i++) {
            var a=points.get(i);var b=points.get(j);
            if(!a.isArray() || a.size()!=2 || !b.isArray() || b.size()!=2)return false;
            double ax=a.get(0).asDouble(),ay=a.get(1).asDouble(),bx=b.get(0).asDouble(),by=b.get(1).asDouble();
            if((ay>y)!=(by>y) && x<(bx-ax)*(y-ay)/(by-ay)+ax)inside=!inside;
        }
        return inside;
    }
}
