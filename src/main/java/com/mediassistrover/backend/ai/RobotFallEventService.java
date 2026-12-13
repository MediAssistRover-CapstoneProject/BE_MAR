package com.mediassistrover.backend.ai;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.ai.PatrolFallEventService.DetectionKind;
import com.mediassistrover.backend.ai.PatrolFallEventService.PatientLocation;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.exception.ConflictException;
import com.mediassistrover.backend.mqtt.MqttSessionRegistry;
import com.mediassistrover.backend.mqtt.MqttWire;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.DevicePrincipal;
import com.mediassistrover.backend.service.*;
import com.mediassistrover.backend.validation.DeviceResourceScopePolicy;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Independent observations never complete, cancel or replace the current robot Job. */
@Service
@RequiredArgsConstructor
public class RobotFallEventService {
    public static final long LOCATION_WINDOW_SECONDS = 12;
    private static final String KEN_MODEL = "yolov8n-pose-ken-fall-v2";
    public enum EstimateMethod { KEN_JOINT_CLUSTER, KEN_BOX_CLUSTER }

    public record Request(@NotNull UUID eventId, @NotNull UUID monitoringSessionId, @NotNull Instant detectedAt,
                          @NotNull @DecimalMin("0") @DecimalMax("1") BigDecimal confidence,
                          @NotBlank @Size(max = 100) String algorithm, @NotNull DetectionKind detectionKind,
                          PatientLocation patientLocation, boolean visualReview, UUID observationId,
                          PatientLocation patientLocationEstimate, @PositiveOrZero Long trackId, UUID trackingRevision,
                          EstimateMethod estimateMethod) {
        public Request(UUID eventId, UUID monitoringSessionId, Instant detectedAt, BigDecimal confidence,
                       String algorithm, DetectionKind detectionKind, PatientLocation patientLocation,
                       boolean visualReview, UUID observationId, PatientLocation patientLocationEstimate,
                       Long trackId, UUID trackingRevision) {
            this(eventId, monitoringSessionId, detectedAt, confidence, algorithm, detectionKind, patientLocation,
                    visualReview, observationId, patientLocationEstimate, trackId, trackingRevision, null);
        }
        public Request(UUID eventId, UUID monitoringSessionId, Instant detectedAt, BigDecimal confidence,
                       String algorithm, DetectionKind detectionKind, PatientLocation patientLocation,
                       boolean visualReview, UUID observationId, PatientLocation patientLocationEstimate) {
            this(eventId, monitoringSessionId, detectedAt, confidence, algorithm, detectionKind, patientLocation,
                    visualReview, observationId, patientLocationEstimate, null, null);
        }
        public Request(UUID eventId, UUID monitoringSessionId, Instant detectedAt, BigDecimal confidence,
                       String algorithm, DetectionKind detectionKind, PatientLocation patientLocation,
                       boolean visualReview, UUID observationId) {
            this(eventId, monitoringSessionId, detectedAt, confidence, algorithm, detectionKind, patientLocation,
                    visualReview, observationId, null);
        }
        public Request(UUID eventId, UUID monitoringSessionId, Instant detectedAt, BigDecimal confidence,
                       String algorithm, DetectionKind detectionKind, PatientLocation patientLocation, boolean visualReview) {
            this(eventId, monitoringSessionId, detectedAt, confidence, algorithm, detectionKind, patientLocation, visualReview, null);
        }
        public Request(UUID eventId, UUID monitoringSessionId, Instant detectedAt, BigDecimal confidence,
                       String algorithm, DetectionKind detectionKind, PatientLocation patientLocation) {
            this(eventId, monitoringSessionId, detectedAt, confidence, algorithm, detectionKind, patientLocation, false, null);
        }
    }
    public record LocationUpdate(@NotNull UUID monitoringSessionId, @NotNull @PositiveOrZero Long trackId,
                                 @NotNull UUID trackingRevision, PatientLocation patientLocation,
                                 PatientLocation patientLocationEstimate, EstimateMethod estimateMethod) {
        public LocationUpdate(UUID monitoringSessionId, Long trackId, UUID trackingRevision, PatientLocation patientLocation) {
            this(monitoringSessionId, trackId, trackingRevision, patientLocation, null, null);
        }
    }
    public record Result(UUID detectionEventId, UUID incidentId, boolean duplicate, boolean locationPending,
                         EstimateMethod estimateMethod) {
        public Result(UUID event, UUID incident, boolean duplicate) {
            this(event, incident, duplicate, false, null);
        }
    }
    private final DeviceResourceScopePolicy scope;
    private final RobotRepository robots;
    private final RobotMqttSessionRepository links;
    private final MqttSessionRegistry registry;
    private final RobotNavigationSessionRepository sessions;
    private final NavigationSessionService navigation;
    private final PatrolFallEventService locationEvidence;
    private final DetectionEventRepository detections;
    private final EmergencyIncidentRepository incidents;
    private final MonitoringReceiptService receipts;
    private final EmergencyFlowService emergencies;
    private final RuntimeSettingService settings;
    private final MqttWire wire;
    private final Clock clock;
    @org.springframework.beans.factory.annotation.Autowired private FallObservationService observations;

    private Robot lockRobot(DevicePrincipal device) {
        var authenticated = scope.requireCurrentDevice(device);
        var robot = robots.findByIdForUpdate(authenticated.getRobotId())
                .orElseThrow(() -> new AccessDeniedException("Robot is unavailable"));
        if (robot.getDeviceSecretHash() == null || robot.getDeviceTokenVersion() != device.tokenVersion()
                || !robot.getRobotCode().equals(device.robotCode()))
            throw new AccessDeniedException("Device session is no longer valid");
        return robot;
    }

    private void requireLiveMonitor(Robot robot) {
        var link = links.findById(robot.getRobotId()).orElse(null);
        if (robot.getStatus() == RobotStatus.RETIRED || link == null || link.isClosed()
                || link.getHelloJson() == null || link.getHelloJson().path("simulation").asBoolean()
                || !registry.observationFresh(link) || !continuousCapable(link))
            throw new BusinessRuleException("Continuous fall observation requires a live opted-in Pi");
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result record(Request request, DevicePrincipal device, RequestMetadata metadata) {
        var robot = lockRobot(device);
        var payload = wire.object().put("source", "CONTINUOUS_VISION_AI")
                .put("event_id", request.eventId().toString())
                .put("monitoring_session_id", request.monitoringSessionId().toString())
                .put("detected_at", request.detectedAt().toString()).put("confidence", request.confidence())
                .put("algorithm", request.algorithm()).put("detection_kind", request.detectionKind().name());
        if (request.visualReview()) payload.put("visual_review", true);
        if ((request.trackId() == null) != (request.trackingRevision() == null))
            throw new BusinessRuleException("Fall track and tracking revision must be provided together");
        if (request.trackId() != null) payload.put("track_id", request.trackId())
                .put("tracking_revision", request.trackingRevision().toString());
        if (request.observationId() != null) payload.put("observation_id",request.observationId().toString());
        if (request.patientLocation() != null) payload.set("patient_location_candidate", PatrolFallEventService.patientPayload(request.patientLocation(), wire));
        if (request.patientLocationEstimate() != null)
            payload.set("patient_location_estimate_candidate", PatrolFallEventService.patientPayload(request.patientLocationEstimate(), wire));
        if (request.estimateMethod() != null) payload.put("estimate_method_candidate", request.estimateMethod().name());
        var replay = receipts.duplicateContinuousFall(request.eventId(), robot, payload);
        if (replay.isPresent()) {
            var value = replay.get();
            return new Result(UUID.fromString(value.path("detection_event_id").asText()),
                    UUID.fromString(value.path("incident_id").asText()), true, value.path("location_pending").asBoolean(),
                    value.hasNonNull("estimate_method") ? EstimateMethod.valueOf(value.path("estimate_method").asText()) : null);
        }
        var now = Instant.now(clock);
        if (request.detectedAt().isBefore(now.minusSeconds(15)) || request.detectedAt().isAfter(now.plusSeconds(2)))
            throw new BusinessRuleException("Fall observation timestamp must be fresh");
        requireLiveMonitor(robot);
        var map = robot.getCurrentMap();
        if (map == null) throw new BusinessRuleException("Fall observation requires an assigned robot map");

        boolean personOnFloor = request.detectionKind() == DetectionKind.PERSON_ON_FLOOR;
        boolean allowCameraReview = personOnFloor && request.visualReview();
        // A camera-only report may still have a verified robot viewpoint, independent of the patient position.
        var session = sessions.findById(robot.getRobotId()).orElse(null);
        PatrolFallEventService.Viewpoint viewpoint = null;
        PatientLocation patient = null;
        PatientLocation estimate = null;
        if (session != null && session.open(now) && map.getStatus() == MapStatus.ACTIVE
                && session.getMap().getMapId().equals(map.getMapId())) {
            try {
                navigation.requireReadyContext(robot.getRobotId(), session.getSessionId(), map.getMapId());
                viewpoint = locationEvidence.viewpoint(session, request.detectedAt());
                if (request.patientLocation() != null)
                    patient = PatrolFallEventService.verifiedPatientLocation(request.detectedAt(), request.patientLocation(),
                            session, map, viewpoint);
                // Optional estimate failures cannot suppress an otherwise valid visual SOS.
                boolean estimateAllowed = request.estimateMethod() == null
                        ? allowCameraReview && belowFloorEstimate(request.patientLocationEstimate())
                        : request.trackId() != null && request.patientLocation() == null
                          && kenEstimate(request.algorithm(), request.patientLocationEstimate());
                if (patient == null && estimateAllowed)
                    estimate = PatrolFallEventService.verifiedPatientLocation(request.detectedAt(), request.patientLocationEstimate(),
                            session, map, viewpoint);
            } catch (BusinessRuleException unavailable) {
                // The suspicion still reaches staff; invalid map data is not presented as a patient location.
            }
        }
        boolean cameraOnly = allowCameraReview && patient == null;
        if (!cameraOnly) PatrolFallEventService.requireFloorEvidence(request.detectionKind(), patient);

        var previous = incidents.findFirstByRobotRobotIdAndIncidentTypeAndArchivedAtIsNullOrderByOccurredAtDesc(
                robot.getRobotId(), EmergencyIncident.SUSPECTED_FALL_TYPE).orElse(null);
        long cooldown = settings.getLong("fall.continuous-alert-cooldown-seconds", 30, 1, 300);
        double distanceM = settings.getLong("fall.continuous-dedup-distance-cm", 100, 20, 300) / 100.;
        boolean sameObservation=request.observationId()==null || previous!=null && previous.getDetectionEvent()!=null
                && previous.getDetectionEvent().getEventPayloadJson()!=null
                && request.observationId().toString().equals(previous.getDetectionEvent().getEventPayloadJson().path("observation_id").asText());
        if (sameObservation && coalesces(previous, patient, map, now, cooldown, distanceM)) {
            var result = new Result(previous.getDetectionEvent().getDetectionEventId(), previous.getIncidentId(), true);
            remember(request, robot, payload, result);
            if(request.observationId()!=null)observations.incidentCommitted(request.observationId(),robot.getRobotId(),request.monitoringSessionId(),request.detectedAt(),previous);
            return result;
        }
        if (detections.existsById(request.eventId())) throw new ConflictException("Detection event ID already exists");
        var data = payload.deepCopy().put("staff_review_required", true);
        // Bind any later sample to the navigation revision at original ingestion.
        // Never let a map reload or a new tracking session rewrite this incident.
        if (request.trackId() != null && session != null && session.open(now) && session.getMap() != null
                && session.getSessionId() != null && session.getInitializationRevision() > 0
                && map.getMapId().equals(session.getMap().getMapId())
                && (session.getCreatedAt() == null || !request.detectedAt().isBefore(session.getCreatedAt()))) {
            data.putObject("location_context").put("navigation_session_id", session.getSessionId().toString())
                    .put("initialization_revision", session.getInitializationRevision())
                    .put("map_asset_hash", session.getMapAssetHash());
        }
        data.remove(List.of("patient_location_candidate", "patient_location_estimate_candidate", "estimate_method_candidate"));
        if (request.estimateMethod() != null && !data.has("location_context")) estimate = null;
        if (personOnFloor) data.put("floor_evidence", cameraOnly ? "CAMERA_ONLY" : "RGBD_VERIFIED");
        data.put("patient_location_status", patient != null ? "AVAILABLE"
                : estimate != null ? "ESTIMATED" : request.patientLocation() == null ? "UNAVAILABLE" : "REJECTED");
        if (viewpoint != null) data.putObject("robot_viewpoint").put("x_m", viewpoint.x()).put("y_m", viewpoint.y())
                .put("captured_at", viewpoint.capturedAt().toString()).put("map_asset_hash", session.getMapAssetHash());
        BigDecimal x = null, y = null;
        if (patient != null) {
            x = patient.xM().setScale(4, RoundingMode.HALF_UP);
            y = patient.yM().setScale(4, RoundingMode.HALF_UP);
            writePosition(data, patient, x, y);
        }
        if (estimate != null) writeEstimate(data, estimate, request.estimateMethod());
        var basis = patient == null ? DetectionLocationBasis.UNKNOWN : DetectionLocationBasis.OBJECT;
        data.put("location_basis", basis.name());
        var detection = detections.saveAndFlush(DetectionEvent.builder().detectionEventId(request.eventId())
                .robot(robot).map(map).eventType(DetectionEventType.SUSPECTED_FALL)
                .confidenceScore(request.confidence().setScale(4, RoundingMode.HALF_UP))
                .xM(x).yM(y).locationBasis(basis).modelVersion(request.algorithm())
                .eventPayloadJson(data.deepCopy()).detectedAt(request.detectedAt()).receivedAt(now).build());
        String description = cameraOnly
                ? "Camera robot phát hiện người có tư thế nghi nằm trên sàn. Vui lòng xác minh qua camera."
                : personOnFloor ? "Robot phát hiện người có tư thế nằm gần sàn. Vui lòng xác minh qua camera."
                : "Robot phát hiện người nghi té ngã. Vui lòng xác minh qua camera.";
        var incident = emergencies.createForStaffReview(new EmergencyFlowService.Command(
                "CONTINUOUS_FALL:" + request.eventId(), robot, map, null, detection,
                EmergencyIncident.SUSPECTED_FALL_TYPE, EmergencyIncidentSeverity.WARNING, description,
                x, y, request.detectedAt(), RequestSourceType.DETECTOR, data, "CONTINUOUS_FALL_REVIEW_REQUESTED", metadata));
        // The submitted pose can race the last navigation heartbeat. Acknowledge
        // the alert immediately and tell this track if a subsequent fix is useful.
        var result = new Result(request.eventId(), incident.incident().getIncidentId(), false,
                patient == null && data.has("location_context"), estimate == null ? null : request.estimateMethod());
        remember(request, robot, payload, result);
        if(request.observationId()!=null)observations.incidentCommitted(request.observationId(),robot.getRobotId(),request.monitoringSessionId(),request.detectedAt(),incident.incident());
        return result;
    }

    static void writePosition(ObjectNode data, PatientLocation patient, BigDecimal x, BigDecimal y) {
        var position = data.putObject("patient_location").put("basis", "PATIENT_RGBD")
                .put("x_m", x).put("y_m", y).put("range_m", patient.rangeM())
                .put("captured_at", patient.capturedAt().toString()).put("map_id", patient.mapId().toString())
                .put("map_asset_hash", patient.mapAssetHash())
                .put("navigation_session_id", patient.navigationSessionId().toString())
                .put("initialization_revision", patient.initializationRevision())
                .put("depth_skew_ms", patient.depthSkewMs());
        if (patient.floorHeightM() != null) position.put("floor_height_m", patient.floorHeightM());
    }

    static boolean kenModel(String model) {
        return KEN_MODEL.equals(model) || (KEN_MODEL + "-base-fallback").equals(model);
    }

    static boolean kenEstimate(String model, PatientLocation estimate) {
        if (!kenModel(model)
                || estimate == null || estimate.floorHeightM() == null || estimate.rangeM() == null) return false;
        double height = estimate.floorHeightM().doubleValue();
        return height >= -.06 && height <= .12 && estimate.rangeM().doubleValue() <= 4.;
    }

    static void writeEstimate(ObjectNode data, PatientLocation estimate, EstimateMethod method) {
        var position = data.putObject("patient_location_estimate").put("basis", "PATIENT_RGBD_ESTIMATE")
                .put("x_m", estimate.xM()).put("y_m", estimate.yM()).put("range_m", estimate.rangeM())
                .put("captured_at", estimate.capturedAt().toString()).put("map_id", estimate.mapId().toString())
                .put("map_asset_hash", estimate.mapAssetHash()).put("floor_height_m", estimate.floorHeightM());
        if (method != null) position.put("method", method.name()).put("depth_skew_ms", estimate.depthSkewMs())
                .put("navigation_session_id", estimate.navigationSessionId().toString())
                .put("initialization_revision", estimate.initializationRevision());
    }

    /** Only upgrade evidence on the same incident. Estimates never populate routing coordinates. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result updateLocation(UUID eventId, LocationUpdate input, DevicePrincipal device) {
        var robot = lockRobot(device);
        var incident = incidents.lockByRobotAndDetection(robot.getRobotId(), eventId)
                .orElseThrow(() -> new AccessDeniedException("Fall event is outside this device scope"));
        var detection = incident.getDetectionEvent();
        if (!incident.isSuspectedFall() || detection == null || !eventId.equals(detection.getDetectionEventId())
                || detection.getEventType() != DetectionEventType.SUSPECTED_FALL
                || !robot.getRobotId().equals(detection.getRobot().getRobotId())
                || !(detection.getEventPayloadJson() instanceof ObjectNode original)
                || !"CONTINUOUS_VISION_AI".equals(original.path("source").asText())
                || !input.monitoringSessionId().toString().equals(original.path("monitoring_session_id").asText())
                || !input.trackingRevision().toString().equals(original.path("tracking_revision").asText())
                || input.trackId() != original.path("track_id").asLong(-1))
            throw new AccessDeniedException("Location does not belong to this fall track");

        boolean estimated = input.estimateMethod() != null;
        if (estimated != (input.patientLocationEstimate() != null) || estimated == (input.patientLocation() != null))
            throw new BusinessRuleException("Submit one verified location or one estimate with its method");
        var candidate = estimated ? input.patientLocationEstimate() : input.patientLocation();
        var captured = candidate.capturedAt();
        var payload = PatrolFallEventService.patientPayload(candidate, wire);
        if (estimated) payload.put("estimateMethod", input.estimateMethod().name());
        String hash = wire.canonicalHash(payload);
        String record = estimated ? "estimate_refinement" : "location_refinement";
        if (hash.equals(original.path(record).path("payload_hash").asText())) {
            boolean pending = estimated && !original.has("patient_location");
            return new Result(eventId, incident.getIncidentId(), true, pending, pending ? input.estimateMethod() : null);
        }
        if (incident.getArchivedAt() != null || incident.getClosedAt() != null || incident.getResolvedAt() != null
                || !List.of(EmergencyIncidentStatus.OPEN, EmergencyIncidentStatus.ACKNOWLEDGED,
                            EmergencyIncidentStatus.IN_PROGRESS).contains(incident.getStatus()))
            throw new BusinessRuleException("Fall incident is no longer active");
        if (incident.getXM() != null || incident.getYM() != null || detection.getXM() != null || detection.getYM() != null
                || detection.getLocationBasis() != DetectionLocationBasis.UNKNOWN || original.has("patient_location"))
            throw new ConflictException("Fall incident already has a verified location");

        var now = clock.instant();
        if (captured == null || !captured.isAfter(detection.getDetectedAt())
                || captured.isAfter(detection.getDetectedAt().plusSeconds(LOCATION_WINDOW_SECONDS))
                || captured.isBefore(now.minusSeconds(5)) || captured.isAfter(now.plusSeconds(2)))
            throw new BusinessRuleException("Fall depth sample is outside the refinement window");
        requireLiveMonitor(robot);
        var map = robot.getCurrentMap();
        var session = sessions.findById(robot.getRobotId()).orElse(null);
        var context = original.path("location_context");
        if (map == null || map.getStatus() != MapStatus.ACTIVE || incident.getMap() == null || detection.getMap() == null
                || !map.getMapId().equals(incident.getMap().getMapId())
                || !map.getMapId().equals(detection.getMap().getMapId())
                || session == null || !session.open(now) || session.getMap() == null || !map.getMapId().equals(session.getMap().getMapId())
                || !session.getSessionId().toString().equals(context.path("navigation_session_id").asText())
                || session.getInitializationRevision() != context.path("initialization_revision").asLong(-1)
                || !context.path("map_asset_hash").asText().equals(map.getAssetHash()))
            throw new BusinessRuleException("Fall navigation context changed");
        navigation.requireReadyContext(robot.getRobotId(), session.getSessionId(), map.getMapId());
        var viewpoint = locationEvidence.viewpoint(session, captured);
        var patient = PatrolFallEventService.verifiedPatientLocation(captured, candidate, session, map, viewpoint);
        PatrolFallEventService.requireFloorEvidence(DetectionKind.PERSON_ON_FLOOR, patient);
        var existing = original.path("patient_location_estimate");
        if (estimated) {
            if (!kenEstimate(detection.getModelVersion(), patient))
                throw new BusinessRuleException("Invalid Ken depth estimate");
            if (!existing.isMissingNode() && (input.estimateMethod() != EstimateMethod.KEN_JOINT_CLUSTER
                    || !EstimateMethod.KEN_BOX_CLUSTER.name().equals(existing.path("method").asText())))
                throw new ConflictException("Incident already has an estimate of equal or higher quality");
        }
        if (existing.hasNonNull("captured_at") && !captured.isAfter(Instant.parse(existing.path("captured_at").asText())))
            throw new BusinessRuleException("Fall evidence must be newer than the previous estimate");
        var data = original.deepCopy();
        var refinement = data.putObject(record).put("payload_hash", hash)
                .put("received_at", now.toString()).put("captured_at", captured.toString())
                .put("original_status", original.path("patient_location_status").asText());
        refinement.putObject("robot_viewpoint").put("x_m", viewpoint.x()).put("y_m", viewpoint.y())
                .put("captured_at", viewpoint.capturedAt().toString()).put("map_asset_hash", session.getMapAssetHash());
        if (estimated) {
            writeEstimate(data, patient, input.estimateMethod());
            data.put("patient_location_status", "ESTIMATED");
            detection.setEventPayloadJson(data);
            // No incident fields change on an estimate. Refresh the staff poller's version
            // in this transaction, under the same incident row lock, exactly once.
            incidents.advanceLocationVersion(incident.getIncidentId());
            return new Result(eventId, incident.getIncidentId(), false, true, input.estimateMethod());
        }
        var x = patient.xM().setScale(4, RoundingMode.HALF_UP);
        var y = patient.yM().setScale(4, RoundingMode.HALF_UP);
        writePosition(data, patient, x, y);
        data.put("location_basis", DetectionLocationBasis.OBJECT.name()).put("patient_location_status", "AVAILABLE");
        detection.setEventPayloadJson(data);
        detection.setLocationBasis(DetectionLocationBasis.OBJECT);
        detection.setXM(x);
        detection.setYM(y);
        incident.setXM(x);
        incident.setYM(y);
        return new Result(eventId, incident.getIncidentId(), false);
    }

    private static boolean belowFloorEstimate(PatientLocation location) {
        if (location == null || location.floorHeightM() == null || location.rangeM() == null) return false;
        double height = location.floorHeightM().doubleValue();
        return height >= -.45 && height <= -.15 && location.rangeM().doubleValue() <= 4.;
    }

    static boolean coalesces(EmergencyIncident previous, PatientLocation patient, FacilityMap map,
                              Instant now, long cooldown, double maximumDistanceM) {
        if (previous == null || previous.getDetectionEvent() == null || previous.getMap() == null
                || previous.getStatus()!=EmergencyIncidentStatus.OPEN && previous.getStatus()!=EmergencyIncidentStatus.ACKNOWLEDGED
                    && previous.getStatus()!=EmergencyIncidentStatus.IN_PROGRESS
                || !map.getMapId().equals(previous.getMap().getMapId()) || previous.getOccurredAt() == null
                || !previous.getOccurredAt().isAfter(now.minusSeconds(cooldown))) return false;
        // A review may remain OPEN for hours; that must not hide a later patient in another location.
        var detected = previous.getDetectionEvent();
        if (patient == null || detected.getLocationBasis() != DetectionLocationBasis.OBJECT
                || detected.getXM() == null || detected.getYM() == null) return true;
        return Math.hypot(patient.xM().subtract(detected.getXM()).doubleValue(),
                patient.yM().subtract(detected.getYM()).doubleValue()) <= maximumDistanceM;
    }

    private void remember(Request request, Robot robot, ObjectNode payload, Result result) {
        var receipt = wire.object().put("transport", "HTTPS")
                .put("detection_event_id", result.detectionEventId().toString())
                .put("incident_id", result.incidentId().toString())
                .put("location_pending", result.locationPending());
        if (result.estimateMethod() != null) receipt.put("estimate_method", result.estimateMethod().name());
        receipts.recordContinuousFall(request.eventId(), robot, payload, receipt);
    }

    private static boolean continuousCapable(RobotMqttSession link) {
        for (var item : link.getHelloJson().path("capabilities"))
            if ("continuous-fall-v1".equals(item.asText())) return true;
        return false;
    }
}
