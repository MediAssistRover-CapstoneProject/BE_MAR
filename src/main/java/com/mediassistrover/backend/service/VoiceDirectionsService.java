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
import com.mediassistrover.backend.mqtt.NavigationLivePoseService;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.DevicePrincipal;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;

/** Read-only walking directions. The caller selects a place, never an origin or a path. */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class VoiceDirectionsService {
    private final VoiceAdmissionService admission;
    private final NavigationSessionService sessions;
    private final RobotMqttSessionRepository links;
    private final NavigationLivePoseService poses;
    private final EndpointRepository endpoints;
    private final ZoneRepository zones;
    private final VoiceNavigationService catalog;
    private final MapBundleService maps;
    private final Clock clock;

    public record Query(@NotNull UUID navigationSessionId, @NotNull UUID mapId,
                        @NotBlank @Pattern(regexp = "[0-9a-fA-F]{64}") String mapAssetHash,
                        @Positive long initializationRevision, UUID roomId, UUID endpointId) {}
    public record Step(String direction, long distanceCm, long turnDegrees) {}
    public record Answer(String status, UUID endpointId, String destination, long totalDistanceCm, List<Step> steps) {
        static Answer unavailable(String reason) {
            return new Answer(reason, null, null, 0, List.of());
        }
    }

    public Answer route(UUID interactionId, Query query, DevicePrincipal device) {
        if ((query.roomId() == null) == (query.endpointId() == null))
            throw new BusinessRuleException("Specify exactly one roomId or endpointId");
        // Checks device ownership, active interaction/lease, confirmed idle and patrol suspension.
        var availability = admission.current(device, interactionId);
        if (!availability.conversationReady()) return Answer.unavailable("NOT_READY");
        UUID robot = device.robotId();
        var session = sessions.current(robot);
        if (session == null || !query.navigationSessionId().equals(session.getSessionId())
                || !query.mapId().equals(session.getMap().getMapId())
                || !query.mapAssetHash().equals(session.getMapAssetHash())
                || !query.mapAssetHash().equals(session.getMap().getAssetHash())
                || query.initializationRevision() != session.getInitializationRevision())
            return Answer.unavailable("MAP_CHANGED");
        var candidates = endpoints.findByMapMapIdOrderByEndpointCodeAsc(query.mapId()).stream()
                .filter(VoiceDirectionsService::publicDestination)
                .filter(e -> query.endpointId() != null ? query.endpointId().equals(e.getEndpointId())
                        : e.getRoom() != null && query.roomId().equals(e.getRoom().getRoomId()))
                .toList();
        if (candidates.isEmpty()) return Answer.unavailable("DESTINATION_UNAVAILABLE");
        var link = links.findById(robot).orElse(null);
        if (link == null || link.isClosed() || !sessions.localized(robot, link))
            return Answer.unavailable("NOT_LOCALIZED");
        SosRouteGrid grid;
        try {
            var restricted = zones.findByMapMapIdOrderByZoneCodeAsc(query.mapId()).stream()
                    .filter(z -> z.isActive() && z.getZoneType() == ZoneType.KEEP_OUT)
                    .map(z -> ZonePolicy.validate(z.getZoneType(), z.getPolygonJson(), z.getSpeedLimitMps()))
                    .toList();
            grid = maps.walkingGrid(query.mapId(), restricted);
        } catch (BusinessRuleException | ResourceNotFoundException e) {
            return Answer.unavailable("MAP_UNAVAILABLE");
        }
        var pose = currentPose(robot, query, link);
        if (pose == null) return Answer.unavailable("NOT_LOCALIZED");
        Point origin = new Point(pose.get("xM").asDouble(), pose.get("yM").asDouble());
        if (!grid.walkable(origin)) return Answer.unavailable("ORIGIN_BLOCKED");
        UUID primary = query.roomId() == null ? query.endpointId()
                : catalog.primaryForDirections(candidates.getFirst().getRoom(), query.mapId());
        var preferred = candidates.stream().filter(e -> e.getEndpointId().equals(primary)).findFirst();
        if (preferred.isPresent()) {
            var route = grid.shortest(List.of(origin), position(preferred.get()));
            if (route.isPresent()) return describe(grid, route.get().points(), pose, preferred.get(), query);
        }
        // One reverse multi-source search for all remaining public points of this room.
        var alternatives = candidates.stream().filter(e -> !e.getEndpointId().equals(primary)).toList();
        if (alternatives.isEmpty()) return Answer.unavailable("NO_PATH");
        var targets = alternatives.stream().map(VoiceDirectionsService::position).toList();
        var route = grid.shortest(targets, origin);
        if (route.isEmpty()) return Answer.unavailable("NO_PATH");
        var points = route.get().points().reversed();
        return describe(grid, points, pose, alternatives.get(targets.indexOf(points.getLast())), query);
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

    private static Answer describe(SosRouteGrid grid, List<Point> path, JsonNode pose, Endpoint target, Query query) {
        String name = query.roomId() != null ? target.getRoom().getRoomName() : target.getEndpointName();
        var steps = WalkingDirections.steps(grid, path, pose.get("yawRad").asDouble());
        long distance = steps.stream().mapToLong(Step::distanceCm).sum();
        if (distance <= 25) return new Answer("AT_DESTINATION", target.getEndpointId(), name, 0, List.of());
        return new Answer("FOUND", target.getEndpointId(), name, distance, steps);
    }
}
