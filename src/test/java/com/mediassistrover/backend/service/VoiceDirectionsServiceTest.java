package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.MapStatus;
import com.mediassistrover.backend.enums.ZoneType;
import com.mediassistrover.backend.mapping.MapBundleService;
import com.mediassistrover.backend.mapping.SosRouteGrid;
import com.mediassistrover.backend.mapping.SosRouteGrid.Point;
import com.mediassistrover.backend.mqtt.NavigationLivePoseService;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.DevicePrincipal;
import com.mediassistrover.backend.service.VoiceDirectionsService.Answer;
import com.mediassistrover.backend.service.VoiceDirectionsService.Query;
import com.mediassistrover.backend.service.VoiceDirectionsService.Step;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VoiceDirectionsServiceTest {
    final UUID robot = UUID.randomUUID(), interaction = UUID.randomUUID(), nav = UUID.randomUUID();
    final UUID mapId = UUID.randomUUID(), roomId = UUID.randomUUID();
    final String hash = "a".repeat(64);
    final Instant now = Instant.parse("2026-12-14T01:00:00Z");
    final DevicePrincipal device = new DevicePrincipal(robot, "MAR", 1, "test", now.plusSeconds(60));
    final VoiceAdmissionService admission = mock(VoiceAdmissionService.class);
    final NavigationSessionService sessions = mock(NavigationSessionService.class);
    final RobotMqttSessionRepository links = mock(RobotMqttSessionRepository.class);
    final NavigationLivePoseService poses = mock(NavigationLivePoseService.class);
    final EndpointRepository endpoints = mock(EndpointRepository.class);
    final ZoneRepository zones = mock(ZoneRepository.class);
    final VoiceNavigationService catalog = mock(VoiceNavigationService.class);
    final MapBundleService maps = mock(MapBundleService.class);
    final VoiceDirectionsService service = new VoiceDirectionsService(admission, sessions, links, poses, endpoints,
            zones, catalog, maps, Clock.fixed(now, ZoneOffset.UTC));
    final Query query = new Query(nav, mapId, hash, 1, roomId, null);
    final RobotNavigationSession session = new RobotNavigationSession();
    final RobotMqttSession link = new RobotMqttSession();
    final ObjectNode sample = new ObjectMapper().createObjectNode();
    final Floor floor = Floor.builder().floorId(UUID.randomUUID()).active(true).build();
    final FacilityMap map = FacilityMap.builder().mapId(mapId).assetHash(hash).status(MapStatus.ACTIVE).floor(floor).build();
    final Room room = Room.builder().roomId(roomId).roomName("Xét nghiệm").active(true).publicVisible(true).floor(floor).build();
    final SosRouteGrid grid = new SosRouteGrid(12, 12, 1, 0, 0, 0, new boolean[144]);
    final Endpoint primary = point(6.5), alternate = point(2.5);

    Endpoint point(double x) {
        return Endpoint.builder().endpointId(UUID.randomUUID()).room(room).map(map).active(true).accessible(true)
                .publicVisible(true).endpointName("Cửa XN").xM(BigDecimal.valueOf(x)).yM(BigDecimal.valueOf(.5)).build();
    }

    @BeforeEach void setup() {
        Arrays.fill(grid.free(), true);
        room.setEndpoints(List.of(primary, alternate));
        session.setSessionId(nav);
        session.setMap(map);
        session.setMapAssetHash(hash);
        session.setInitializationRevision(1);
        link.setProducerSessionId(UUID.randomUUID());
        link.setTransportSessionId(UUID.randomUUID());
        sample.put("robotId", robot.toString()).put("mapId", mapId.toString()).put("navigationSessionId", nav.toString())
                .put("producerSessionId", link.getProducerSessionId().toString())
                .put("transportSessionId", link.getTransportSessionId().toString()).put("initializationRevision", 1)
                .put("mapAssetHash", hash).put("capturedAt", now.toString())
                .putObject("pose").put("xM", .5).put("yM", .5).put("yawRad", 0);
        when(admission.current(device, interaction)).thenReturn(new VoiceAdmissionService.Availability(true,true,null,"READY",null,45));
        when(sessions.current(robot)).thenReturn(session);
        when(links.findById(robot)).thenReturn(Optional.of(link));
        when(poses.latest(robot)).thenReturn(sample);
        when(sessions.localized(robot, link)).thenReturn(true);
        when(endpoints.findByMapMapIdOrderByEndpointCodeAsc(mapId)).thenReturn(List.of(alternate, primary));
        when(catalog.primaryForDirections(room,mapId)).thenReturn(primary.getEndpointId());
        when(maps.walkingGrid(eq(mapId), anyList())).thenReturn(grid);
    }

    Answer route() { return service.route(interaction, query, device); }

    @Test void preferredRoomPointWinsEvenIfFartherAndNoPlanIsWritten() {
        var result = route();
        assertEquals("FOUND", result.status());
        assertEquals(primary.getEndpointId(), result.endpointId());
        assertEquals(600, result.totalDistanceCm());
        assertEquals(List.of(new Step("STRAIGHT",600,0)), result.steps());
        assertNull(session.getPlannedPathJson());
        verify(catalog).primaryForDirections(room, mapId);
        verifyNoMoreInteractions(catalog);
    }

    @Test void unreachablePrimaryFallsBackInSameRoomButExplicitPointNeverChanges() {
        for (int y = 0; y < grid.height(); y++) grid.free()[y * grid.width() + 4] = false;
        var result = route();
        assertEquals(alternate.getEndpointId(), result.endpointId());
        assertEquals(200, result.totalDistanceCm());
        assertEquals("NO_PATH", service.route(interaction,
                new Query(nav, mapId, hash, 1, null, primary.getEndpointId()), device).status());
        alternate.setPublicVisible(false);
        assertEquals("NO_PATH", route().status());
    }

    @Test void rejectsPrivateInactiveOrRestrictedDestinations() {
        room.setPublicVisible(false);
        assertEquals("DESTINATION_UNAVAILABLE", route().status());
        room.setPublicVisible(true);
        primary.setZone(Zone.builder().active(true).zoneType(ZoneType.KEEP_OUT).build());
        alternate.setAccessible(false);
        assertEquals("DESTINATION_UNAVAILABLE", route().status());
        verifyNoInteractions(maps);
    }

    @Test void requiresTheAdmittedInteractionAndMatchingMap() {
        when(admission.current(device, interaction)).thenReturn(new VoiceAdmissionService.Availability(false,false,null,"BLOCKED","VOICE_SESSION_ENDED",45));
        assertEquals("NOT_READY", route().status());
        verifyNoInteractions(poses, maps);
    }

    @Test void changedInitializationInvalidatesDirections() {
        session.setInitializationRevision(2);
        assertEquals("MAP_CHANGED", route().status());
        verifyNoInteractions(maps);
    }

    @Test void requiresFreshPoseWithYawAndMatchingProducer() {
        sample.put("capturedAt", now.minusMillis(2001).toString());
        assertEquals("NOT_LOCALIZED", route().status());
        sample.put("capturedAt", now.toString()).put("producerSessionId", UUID.randomUUID().toString());
        assertEquals("NOT_LOCALIZED", route().status());
        sample.put("producerSessionId", link.getProducerSessionId().toString());
        ((ObjectNode) sample.path("pose")).remove("yawRad");
        assertEquals("NOT_LOCALIZED", route().status());
    }

    @Test void alreadyAtDestinationDoesNotInventATurn() {
        primary.setXM(BigDecimal.valueOf(.6));
        assertEquals("AT_DESTINATION", route().status());
        assertTrue(route().steps().isEmpty());
    }

    @ParameterizedTest @CsvSource({"0,STRAIGHT","90,RIGHT","-90,LEFT","180,UTURN"})
    void firstTurnUsesRobotHeading(double degrees, String direction) {
        ((ObjectNode) sample.path("pose")).put("yawRad", Math.toRadians(degrees));
        assertEquals(direction, route().steps().getFirst().direction());
    }

    @Test void turnsUsePreviousWalkingDirection() {
        var steps = WalkingDirections.steps(grid, List.of(new Point(.5,.5),new Point(1.5,.5),
                new Point(3.5,.5),new Point(3.5,2.5),new Point(7,2.5)),0);
        assertEquals(List.of(new Step("STRAIGHT",300,0), new Step("LEFT",200,90), new Step("RIGHT",350,90)), steps);
    }

    @Test void spokenRouteAroundTwoCornersHasThePiContract() throws Exception {
        // One-cell-wide corridor. A diagonal across either blocked corner is not walkable.
        Arrays.fill(grid.free(), false);
        for (int x = 0; x <= 3; x++) grid.free()[x] = true;
        for (int y = 0; y <= 2; y++) grid.free()[y * grid.width() + 3] = true;
        for (int x = 3; x <= 6; x++) grid.free()[2 * grid.width() + x] = true;
        primary.setYM(BigDecimal.valueOf(2.5));
        var answer = route();
        assertEquals(List.of(new Step("STRAIGHT",300,0), new Step("LEFT",200,90),
                new Step("RIGHT",300,90)), answer.steps());
        var json = new ObjectMapper();
        var body = json.valueToTree(query);
        ((ObjectNode)body).remove("endpointId");
        assertEquals(query, json.treeToValue(body, Query.class));
        var response = json.readTree(json.writeValueAsBytes(answer));
        assertEquals(800, response.path("totalDistanceCm").asInt());
        assertEquals("LEFT", response.path("steps").get(1).path("direction").asText());
        if (Boolean.getBoolean("mar.voice.exportFixture")) {
            var fixture = Map.of("interactionId", interaction, "robotId", robot, "query", body, "response", response);
            json.writeValue(new java.io.File("target/voice-directions-fixture.json"), fixture);
        }
    }
}
