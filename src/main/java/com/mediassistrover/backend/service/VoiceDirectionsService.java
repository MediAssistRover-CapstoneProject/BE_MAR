package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.MapStatus;
import com.mediassistrover.backend.enums.ZoneType;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.exception.ResourceNotFoundException;
import com.mediassistrover.backend.mapping.MapBundleService;
import com.mediassistrover.backend.mapping.SosRouteGrid;
import com.mediassistrover.backend.mapping.SosRouteGrid.Point;
import com.mediassistrover.backend.mapping.WalkingRoutePlanner;
import com.mediassistrover.backend.mqtt.NavigationLivePoseService;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.DevicePrincipal;
import com.mediassistrover.backend.service.NavigationSessionService.PlanPoint;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** The walking route is transient display data, separate from the robot's navigation plan. */
@Service
@RequiredArgsConstructor
public class VoiceDirectionsService {
    private final VoiceAdmissionService admission;
    private final NavigationSessionService sessions;
    private final RobotMqttSessionRepository links;
    private final NavigationLivePoseService poses;
    private final EndpointRepository endpoints;
    private final ZoneRepository zones;
    private final VoiceNavigationService catalog;
    private final MapBundleService maps;
    private final MapPresentationService presentations;
    private final Clock clock;
    private static final long DISPLAY_SECONDS = 120;
    private final ConcurrentHashMap<UUID, Display> displays = new ConcurrentHashMap<>();

    // One slot per robot. Replacing or closing a slot detaches any still-running calculation.
    @RequiredArgsConstructor
    private static final class Display {
        final UUID interactionId;
        final Query query;
        final Instant updatedAt;
        volatile Answer answer;
        Instant expiresAt() { return updatedAt.plusSeconds(DISPLAY_SECONDS); }
    }

    public record Query(@NotNull UUID navigationSessionId, @NotNull UUID mapId,
                        @NotBlank @Pattern(regexp = "[0-9a-fA-F]{64}") String mapAssetHash,
                        @Positive long initializationRevision, UUID roomId, UUID endpointId) {}
    // Both existing clients speak/display an angle if turnDegrees is present. Keep it internal.
    public record Step(String direction, long distanceCm) {}
    public record Answer(String status, UUID endpointId, String destination, long totalDistanceCm, List<Step> steps,
                         UUID interactionId, UUID mapId, UUID roomId, List<PlanPoint> pathPoints,
                         Instant updatedAt, Instant expiresAt) {
        static Answer unavailable(String reason) {
            return new Answer(reason, null, null, 0, List.of(), null, null, null, List.of(), null, null);
        }
    }

    @Transactional(readOnly = true)
    public Optional<Answer> current(DevicePrincipal device) {
        UUID robot = device.robotId();
        Display display = displays.get(robot);
        if (display == null || display.answer == null) return Optional.empty();
        // Polling must not renew a voice lease or recompute A* from a different pose.
        if (!display.expiresAt().isAfter(clock.instant())
                || !admission.current(device, display.interactionId).conversationReady()
                || !matchesMap(sessions.current(robot), display.query)
                || localizedLink(robot) == null) {
            displays.remove(robot, display);
            return Optional.empty();
        }
        return displays.get(robot) == display ? Optional.of(display.answer) : Optional.empty();
    }

    public void clear(UUID interactionId, DevicePrincipal device) {
        displays.computeIfPresent(device.robotId(), (id, display) ->
                display.interactionId.equals(interactionId) ? null : display);
    }

    @Scheduled(fixedDelay = 60_000)
    public void expireDisplays() {
        Instant now = clock.instant();
        displays.values().removeIf(display -> !display.expiresAt().isAfter(now));
    }

    @Transactional(readOnly = true)
    public Answer route(UUID interactionId, Query query, DevicePrincipal device) {
        if ((query.roomId() == null) == (query.endpointId() == null))
            throw new BusinessRuleException("Specify exactly one roomId or endpointId");
        // Checks device ownership, active interaction/lease, confirmed idle and patrol suspension.
        var availability = admission.current(device, interactionId);
        if (!availability.conversationReady()) {
            clear(interactionId, device);
            return Answer.unavailable("NOT_READY");
        }
        UUID robot = device.robotId();
        Display display = new Display(interactionId, query, clock.instant());
        displays.put(robot, display);
        try {
            Answer answer = calculate(robot, display);
            if ("FOUND".equals(answer.status())) display.answer = answer;
            return answer;
        } finally {
            if (display.answer == null) displays.remove(robot, display);
        }
    }

    private static boolean matchesMap(RobotNavigationSession session, Query query) {
        return session != null && query.navigationSessionId().equals(session.getSessionId())
                && query.mapId().equals(session.getMap().getMapId())
                && session.getMap().getStatus() == MapStatus.ACTIVE
                && query.mapAssetHash().equals(session.getMapAssetHash())
                && query.mapAssetHash().equals(session.getMap().getAssetHash())
                && query.initializationRevision() == session.getInitializationRevision();
    }

    private RobotMqttSession localizedLink(UUID robot) {
        var link = links.findById(robot).orElse(null);
        return link != null && !link.isClosed() && sessions.localized(robot, link) ? link : null;
    }

    private Answer calculate(UUID robot, Display display) {
        Query query = display.query;
        var session = sessions.current(robot);
        if (!matchesMap(session, query)) return Answer.unavailable("MAP_CHANGED");
        var candidates = endpoints.findByMapMapIdOrderByEndpointCodeAsc(query.mapId()).stream()
                .filter(VoiceDirectionsService::publicDestination)
                .filter(e -> query.endpointId() != null ? query.endpointId().equals(e.getEndpointId())
                        : e.getRoom() != null && query.roomId().equals(e.getRoom().getRoomId()))
                .toList();
        if (candidates.isEmpty()) return Answer.unavailable("DESTINATION_UNAVAILABLE");
        var link = localizedLink(robot);
        if (link == null) return Answer.unavailable("NOT_LOCALIZED");
        var pose = currentPose(robot, query, link);
        if (pose == null) return Answer.unavailable("NOT_LOCALIZED");
        Point origin = new Point(pose.get("xM").asDouble(), pose.get("yM").asDouble());
        WalkingRoutePlanner walking;
        try {
            var restricted = zones.findByMapMapIdOrderByZoneCodeAsc(query.mapId()).stream()
                    .filter(z -> z.isActive() && z.getZoneType() == ZoneType.KEEP_OUT)
                    .map(z -> ZonePolicy.validate(z.getZoneType(), z.getPolygonJson(), z.getSpeedLimitMps()))
                    .toList();
            var scan = maps.walkingGrid(query.mapId(), restricted);
            var terminals = candidates.stream().map(VoiceDirectionsService::position).toList();
            walking = new WalkingRoutePlanner(scan, presentations.walkingFloorPlan(session.getMap()), terminals, origin);
        } catch (BusinessRuleException | ResourceNotFoundException e) {
            return Answer.unavailable("MAP_UNAVAILABLE");
        }
        if (!walking.grid().walkable(origin)) return Answer.unavailable("ORIGIN_BLOCKED");
        UUID primary = query.roomId() == null ? query.endpointId()
                : catalog.primaryForDirections(candidates.getFirst().getRoom(), query.mapId());
        var preferred = candidates.stream().filter(e -> e.getEndpointId().equals(primary)).findFirst();
        if (preferred.isPresent()) {
            var route = walking.route(List.of(origin), position(preferred.get()));
            if (route.isPresent()) return describe(route.get().points(), pose, preferred.get(), display, walking.grid());
        }
        // One reverse multi-source search for all remaining public points of this room.
        var alternatives = candidates.stream().filter(e -> !e.getEndpointId().equals(primary)).toList();
        if (alternatives.isEmpty()) return Answer.unavailable("NO_PATH");
        var targets = alternatives.stream().map(VoiceDirectionsService::position).toList();
        var route = walking.route(targets, origin);
        if (route.isEmpty()) return Answer.unavailable("NO_PATH");
        var points = route.get().points().reversed();
        return describe(points, pose, alternatives.get(targets.indexOf(points.getLast())), display, walking.grid());
    }

    static boolean publicDestination(Endpoint endpoint) {
        var map = endpoint.getMap();
        var room = endpoint.getRoom();
        var zone = endpoint.getZone();
        return endpoint.isPublicVisible() && endpoint.isActive() && endpoint.isAccessible()
                && endpoint.getXM() != null && endpoint.getYM() != null
                && map != null && map.getStatus() == MapStatus.ACTIVE && map.getFloor().isActive()
                && (room == null || room.isPublicVisible() && room.isOperationalOn(map))
                && (zone == null || !zone.isActive() || zone.getZoneType() != ZoneType.KEEP_OUT);
    }

    private JsonNode currentPose(UUID robot, Query query, RobotMqttSession link) {
        var sample = poses.latest(robot);
        if (sample == null || !robot.toString().equals(sample.path("robotId").asText())
                || !query.navigationSessionId().toString().equals(sample.path("navigationSessionId").asText())
                || !query.mapId().toString().equals(sample.path("mapId").asText())
                || !query.mapAssetHash().equals(sample.path("mapAssetHash").asText())
                || query.initializationRevision() != sample.path("initializationRevision").asLong(-1)
                || !link.getTransportSessionId().toString().equals(sample.path("transportSessionId").asText())
                || !link.getProducerSessionId().toString().equals(sample.path("producerSessionId").asText()))
            return null;
        try {
            var now = clock.instant();
            var time = Instant.parse(sample.path("capturedAt").asText());
            if (time.isBefore(now.minusSeconds(2)) || time.isAfter(now.plusSeconds(1))) return null;
        } catch (DateTimeParseException e) {
            return null;
        }
        var pose = sample.path("pose");
        for (var field : List.of("xM", "yM", "yawRad")) {
            if (!pose.path(field).isNumber() || !Double.isFinite(pose.get(field).asDouble())) return null;
        }
        return pose;
    }

    private static Point position(Endpoint endpoint) {
        return new Point(endpoint.getXM().doubleValue(), endpoint.getYM().doubleValue());
    }

    private static Answer describe(List<Point> corners, JsonNode pose, Endpoint target, Display display,
                                   SosRouteGrid grid) {
        Query query = display.query;
        String name = query.roomId() != null ? target.getRoom().getRoomName() : target.getEndpointName();
        var steps = WalkingDirections.steps(corners, pose.get("yawRad").asDouble(), grid);
        long distance = steps.stream().mapToLong(Step::distanceCm).sum();
        if (distance <= 25) return new Answer("AT_DESTINATION", target.getEndpointId(), name, 0, List.of(),
                display.interactionId, query.mapId(), query.roomId(), List.of(), null, null);
        var points = corners.stream().map(p -> new PlanPoint(p.x(), p.y())).toList();
        return new Answer("FOUND", target.getEndpointId(), name, distance, steps, display.interactionId,
                query.mapId(), query.roomId(), points, display.updatedAt, display.expiresAt());
    }
}
