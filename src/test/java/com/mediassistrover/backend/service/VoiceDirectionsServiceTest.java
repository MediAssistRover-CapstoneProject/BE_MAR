package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.controller.pi.PiVoiceController;
import com.mediassistrover.backend.dto.facility.MapPresentationContracts;
import com.mediassistrover.backend.dto.facility.MapPresentationContracts.Feature;
import com.mediassistrover.backend.dto.facility.MapPresentationContracts.FeatureType;
import com.mediassistrover.backend.dto.pi.request.PiEnvelope;
import com.mediassistrover.backend.dto.voice.request.VoiceRequests.InteractionCompletionPayload;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.MapStatus;
import com.mediassistrover.backend.enums.VoiceInteractionStatus;
import com.mediassistrover.backend.enums.ZoneType;
import com.mediassistrover.backend.mapping.MapBundleService;
import com.mediassistrover.backend.mapping.SosRouteGrid;
import com.mediassistrover.backend.mapping.SosRouteGrid.Point;
import com.mediassistrover.backend.mapping.WalkingRoutePlanner;
import com.mediassistrover.backend.mqtt.NavigationLivePoseService;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.DevicePrincipal;
import com.mediassistrover.backend.service.VoiceDirectionsService.Answer;
import com.mediassistrover.backend.service.VoiceDirectionsService.Query;
import com.mediassistrover.backend.service.VoiceDirectionsService.Step;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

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
    final MapPresentationService presentations = mock(MapPresentationService.class);
    final Clock clock = mock(Clock.class);
    final VoiceDirectionsService service = new VoiceDirectionsService(admission, sessions, links, poses, endpoints,
            zones, catalog, maps, presentations, clock);
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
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
        when(clock.instant()).thenReturn(now);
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

    @Test void displayHttpContractAndNonRightAngleSpeech() throws Exception {
        var controller = new PiVoiceController(mock(VoiceService.class), catalog, service, admission,
                mock(VoiceInteractionLeaseService.class), mock(StaffVoiceQueryService.class));
        var mvc = MockMvcBuilders.standaloneSetup(controller)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver()).build();
        var current = "/api/v1/pi/voice/directions/current";
        var request = "/api/v1/pi/voice/interactions/" + interaction + "/directions";
        ((ObjectNode) sample.path("pose")).put("yawRad", Math.toRadians(35));
        var savedPath = json.createObjectNode().put("jobId", "existing");
        session.setPlannedPathJson(savedPath);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(device, null, device.authorities()));
        try {
            mvc.perform(get(current)).andExpect(status().isNoContent());
            var posted = mvc.perform(post(request).contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsBytes(query)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.steps[0].direction").value("RIGHT"))
                    .andExpect(jsonPath("$.steps[0].distanceCm").value(600))
                    .andExpect(jsonPath("$.steps[0].turnDegrees").doesNotHaveJsonPath())
                    .andReturn().getResponse().getContentAsByteArray();
            var displayed = mvc.perform(get(current)).andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.mapId").value(mapId.toString()))
                    .andExpect(jsonPath("$.roomId").value(roomId.toString()))
                    .andExpect(jsonPath("$.interactionId").value(interaction.toString()))
                    .andExpect(jsonPath("$.pathPoints[0].xM").value(.5))
                    .andExpect(jsonPath("$.pathPoints[1].xM").value(6.5))
                    .andExpect(jsonPath("$.pathPoints[1].yM").value(.5))
                    .andExpect(jsonPath("$.updatedAt").value(now.toString()))
                    .andExpect(jsonPath("$.expiresAt").value(now.plusSeconds(120).toString()))
                    .andReturn().getResponse().getContentAsByteArray();
            assertEquals(json.readTree(posted), json.readTree(displayed));
            mvc.perform(delete(request)).andExpect(status().isNoContent());
            mvc.perform(delete(request)).andExpect(status().isNoContent());
            mvc.perform(get(current)).andExpect(status().isNoContent());
            verify(maps, times(1)).walkingGrid(eq(mapId), anyList());
            assertSame(savedPath, session.getPlannedPathJson());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test void displayIsScopedToRobotAndCannotBeDismissedByAnotherSession() {
        var expected = route();
        var other = new DevicePrincipal(UUID.randomUUID(), "OTHER", 1, "test2", now.plusSeconds(60));
        assertTrue(service.current(other).isEmpty());
        service.clear(interaction, other);
        service.clear(UUID.randomUUID(), device);
        assertEquals(expected, service.current(device).orElseThrow());
        var next = service.route(interaction, new Query(nav,mapId,hash,1,null,alternate.getEndpointId()),device);
        assertEquals(alternate.getEndpointId(), next.endpointId());
        assertEquals(next, service.current(device).orElseThrow());
        Arrays.fill(grid.free(), false);
        assertEquals("ORIGIN_BLOCKED", route().status());
        assertTrue(service.current(device).isEmpty());
    }

    @Test void completingAnInteractionClearsOnlyItsOwnDisplay() {
        var voice = mock(VoiceService.class);
        var controller = new PiVoiceController(voice, catalog, service, admission,
                mock(VoiceInteractionLeaseService.class), mock(StaffVoiceQueryService.class));
        var payload = new InteractionCompletionPayload(VoiceInteractionStatus.COMPLETED, now, null, null, null);
        var completion = new PiEnvelope<>("1.0", UUID.randomUUID(), "end-voice", interaction, robot, null, null,
                "VOICE_INTERACTION_COMPLETED", now, link.getProducerSessionId(), 3, payload);
        route();
        controller.complete(interaction, completion, device);
        assertTrue(service.current(device).isEmpty());
        UUID next = UUID.randomUUID();
        when(admission.current(device, next)).thenReturn(
                new VoiceAdmissionService.Availability(true,true,null,"READY",null,45));
        service.route(next, query, device);
        controller.complete(interaction, completion, device);
        assertEquals(next, service.current(device).orElseThrow().interactionId());
        verify(voice, times(2)).completeInteraction(interaction, completion, device);
    }

    @Test void closingTheDisplayWhileCalculatingDoesNotBringItBack() {
        when(maps.walkingGrid(eq(mapId), anyList())).thenAnswer(call -> {
            service.clear(interaction, device);
            return grid;
        });
        assertEquals("FOUND", route().status());
        assertTrue(service.current(device).isEmpty());
    }

    @Test void displayEndsOnExpiryOrLossOfAdmissionLocalizationOrMap() {
        route();
        session.setInitializationRevision(2);
        assertTrue(service.current(device).isEmpty());
        session.setInitializationRevision(1);
        assertTrue(service.current(device).isEmpty());
        route();
        when(sessions.localized(robot, link)).thenReturn(false);
        assertTrue(service.current(device).isEmpty());
        when(sessions.localized(robot, link)).thenReturn(true);
        route();
        when(clock.instant()).thenReturn(now.plusSeconds(120));
        assertTrue(service.current(device).isEmpty());
        when(clock.instant()).thenReturn(now);
        route();
        when(admission.current(device, interaction)).thenReturn(
                new VoiceAdmissionService.Availability(false,false,null,"BLOCKED","VOICE_SESSION_ENDED",45));
        assertTrue(service.current(device).isEmpty());
    }

    private Feature drawing(FeatureType type, double... xy) {
        var points = new ArrayList<MapPresentationContracts.Point>();
        for (int i = 0; i < xy.length; i += 2)
            points.add(new MapPresentationContracts.Point(xy[i], xy[i + 1]));
        return new Feature(UUID.randomUUID().toString(), type, "", "#334455", points, .04, .1, null);
    }

    @Test void displayAndSpeechFollowBothDoorCentresAndTheMiddleOfTheHall() {
        var floor = new SosRouteGrid(80, 72, .05, 0, 0, 0, new boolean[80 * 72]);
        Arrays.fill(floor.free(), true);
        when(maps.walkingGrid(eq(mapId), anyList())).thenReturn(floor);
        var plan = new MapPresentationContracts.Document(1, "#ffffff", List.of(
                drawing(FeatureType.WALL, 0,.7, 4,.7),
                drawing(FeatureType.DOOR, .1,.7, 1,.7, .1,1.6),
                drawing(FeatureType.ROOM, .7,1.3, 1.55,1.3, 1.55,2.2, .7,2.2),
                drawing(FeatureType.ROOM, 2.15,1.3, 3,1.3, 3,2.2, 2.15,2.2),
                drawing(FeatureType.WALL, 0,2.8, 4,2.8),
                drawing(FeatureType.DOOR, 2.45,2.8, 1.75,2.8)));
        when(presentations.walkingFloorPlan(map)).thenReturn(Optional.of(plan));
        ((ObjectNode) sample.path("pose")).put("xM", .57).put("yM", .36);
        primary.setXM(BigDecimal.valueOf(2.12));
        primary.setYM(BigDecimal.valueOf(3.15));

        var answer = route();
        assertEquals("FOUND", answer.status());
        var points = answer.pathPoints().stream().map(p -> new Point(p.xM(), p.yM())).toList();
        assertEquals(new Point(.57,.36), points.getFirst());
        assertEquals(new Point(2.12,3.15), points.getLast());
        assertTrue(points.contains(new Point(.55,.7)));
        assertTrue(points.contains(new Point(2.1,2.8)));
        // Sample the rendered lines too. A shortcut around the bottom left wall
        // of the hall must not return the path to the corner of the pharmacy.
        for (double y : new double[]{1.30, 1.55, 1.85, 2.20}) {
            double x = Double.NaN;
            for (int i = 1; i < points.size(); i++) {
                var a = points.get(i - 1);
                var b = points.get(i);
                if (a.y() <= y && y < b.y()) x = a.x() + (b.x() - a.x()) * (y - a.y()) / (b.y() - a.y());
            }
            assertEquals(1.85, x, .08, points.toString());
        }
        assertEquals(List.of(new Step("LEFT", 34), new Step("RIGHT", 50), new Step("RIGHT", 65),
                new Step("LEFT", 39), new Step("LEFT", 191)), answer.steps());
        assertEquals(8, points.size(), "The doorway bends are still drawn");
        assertTrue(answer.steps().stream().allMatch(s -> s.distanceCm() >= 30), answer.steps().toString());
        assertEquals(answer.steps().stream().mapToLong(Step::distanceCm).sum(), answer.totalDistanceCm());
        assertEquals(answer, service.current(device).orElseThrow());
        assertNull(session.getPlannedPathJson());
        // A reverse fallback search must still obey published walls and blocked scan cells.
        for (int x = 0; x < floor.width(); x++) floor.free()[14 * floor.width() + x] = false;
        alternate.setYM(BigDecimal.valueOf(3.15));
        assertEquals("NO_PATH", route().status());
    }

    @Test void receptionToOrthopaedicsKeepsUnmarkedDoorCentresWhenSpeechIsShorter() {
        var scan = new SosRouteGrid(160, 144, .025, 0, 0, 0, new boolean[160 * 144]);
        Arrays.fill(scan.free(), true);
        // The scan supplied to voice already excludes the keep-out area west of the pharmacy.
        for (int row = 54; row < 90; row++) Arrays.fill(scan.free(), row * 160 + 5, row * 160 + 27, false);
        when(maps.walkingGrid(eq(mapId), anyList())).thenReturn(scan);
        // The reception threshold meets the side wall. The destination threshold
        // meets a partition at a T. Neither opening has a DOOR feature.
        var plan = new MapPresentationContracts.Document(1, "#ffffff", List.of(
                drawing(FeatureType.ROOM, .05,0, 1.1,0, 1.1,.72, .05,.72),
                drawing(FeatureType.WALL, .05,0, .05,3.6),
                drawing(FeatureType.WALL, 1.1,0, 1.1,.74, .75,.74),
                drawing(FeatureType.ROOM, .75,1.34, 1.575,1.34, 1.575,2.25, .75,2.25),
                drawing(FeatureType.ROOM, 2.225,1.34, 3.05,1.34, 3.05,2.25, 2.225,2.25),
                drawing(FeatureType.ROOM, 1.78,2.84, 2.88,2.84, 2.88,3.6, 1.78,3.6),
                drawing(FeatureType.WALL, 1.78,3.6, 1.78,2.84),
                drawing(FeatureType.WALL, 2.88,3.6, 2.88,2.84, 2.5,2.84)));
        when(presentations.walkingFloorPlan(map)).thenReturn(Optional.of(plan));
        when(catalog.primaryForDirections(room, mapId)).thenReturn(null);
        when(endpoints.findByMapMapIdOrderByEndpointCodeAsc(mapId)).thenReturn(List.of(primary));
        ((ObjectNode) sample.path("pose")).put("xM", .42).put("yM", .48).put("yawRad", Math.PI / 2);
        primary.setXM(BigDecimal.valueOf(2.15));
        primary.setYM(BigDecimal.valueOf(3.16));
        var answer = route();
        assertEquals("FOUND", answer.status());
        var path = answer.pathPoints().stream().map(p -> new Point(p.xM(), p.yM())).toList();
        assertEquals(new Point(.42,.48), path.getFirst());
        assertEquals(new Point(2.15,3.16), path.getLast());
        for (Point centre : List.of(new Point(.4,.74), new Point(2.14,2.84))) {
            double closest = Double.POSITIVE_INFINITY;
            for (int i = 1; i < path.size(); i++) {
                Point a = path.get(i - 1), b = path.get(i);
                closest = Math.min(closest, java.awt.geom.Line2D.ptSegDist(
                        a.x(), a.y(), b.x(), b.y(), centre.x(), centre.y()));
            }
            assertEquals(0, closest, 1e-7, path.toString());
        }
        assertTrue(answer.steps().stream().allMatch(s -> s.distanceCm() >= 30), answer.steps().toString());
        assertEquals(List.of(new Step("STRAIGHT", 57), new Step("RIGHT", 157), new Step("LEFT", 117),
                new Step("RIGHT", 35), new Step("LEFT", 53)), answer.steps());
        assertEquals(7, path.size(), "The display keeps the intermediate bend in the hall");
        assertEquals(answer.steps().stream().mapToLong(Step::distanceCm).sum(), answer.totalDistanceCm());
        assertEquals(answer, service.current(device).orElseThrow());
    }

    @Test void openFloorDoesNotInventExtraTurns() {
        var fine = new SosRouteGrid(100, 60, .05, 0, 0, 0, new boolean[6000]);
        Arrays.fill(fine.free(), true);
        var start = new Point(.5,1);
        var end = new Point(3.5,1);
        var planner = new WalkingRoutePlanner(fine, Optional.empty(), List.of(start), end);
        var corners = planner.route(List.of(start), end).orElseThrow().points();
        assertEquals(List.of(start, end), corners);
        assertEquals(List.of(new Step("STRAIGHT", 300)), WalkingDirections.steps(corners, 0, fine));
    }

    private static Point advance(Point from, int cm, int degrees) {
        double bearing = Math.toRadians(degrees);
        return new Point(from.x() + cm / 100.0 * Math.cos(bearing), from.y() + cm / 100.0 * Math.sin(bearing));
    }

    @ParameterizedTest
    @CsvSource({"54,104,74,210", "46,117,59,208"})
    void twoDoorCorrectionsStayInTheLastSpokenDistance(int first, int hall, int approach, int last) {
        // Reception to orthopaedics, rotated so the initial segment points east.
        var a = new Point(3, 5);
        var b = advance(a, first, 0);
        var c = advance(b, 146, -91);
        var d = advance(c, hall, -6);
        var e = advance(d, approach, -25);
        var f = advance(e, 32, -5);
        var path = List.of(a, b, c, d, e, f);
        assertEquals(List.of(new Step("STRAIGHT", first), new Step("RIGHT", 146), new Step("LEFT", last)),
                WalkingDirections.steps(path, Math.toRadians(-7), grid));
    }

    @Test void smallChangesThatAddUpToAMainTurnAreStillAnnounced() {
        var a = new Point(4, 4);
        var b = advance(a, 50, 0);
        var c = advance(b, 50, 20);
        var d = advance(c, 50, 40);
        assertEquals(List.of(new Step("STRAIGHT", 100), new Step("LEFT", 50)),
                WalkingDirections.steps(List.of(a, b, c, d), 0, grid));
    }

    @Test void wrappingAcrossPlusMinusPiAndReversingDoesNotLoseTheUTurn() {
        var a = new Point(4, 4);
        var b = advance(a, 50, 175);
        var c = advance(b, 50, -175);
        assertEquals(List.of(new Step("STRAIGHT", 100), new Step("UTURN", 50)),
                WalkingDirections.steps(List.of(a, b, b, c, b), Math.toRadians(175), grid));
    }

    @ParameterizedTest
    @CsvSource({"35,LEFT", "-35,RIGHT"})
    void aMainTurnIsKeptEvenWhenTheFollowingSegmentIsShort(int angle, String direction) {
        var a = new Point(4, 4);
        var b = advance(a, 50, 0);
        var c = advance(b, 15, angle);
        assertEquals(List.of(new Step("STRAIGHT", 50), new Step(direction, 15)),
                WalkingDirections.steps(List.of(a, b, c), 0, grid));
    }

    @Test void longShallowBendWithLargeLateralOffsetStillNeedsATurn() {
        var a = new Point(2, 2);
        var b = advance(a, 300, 90);
        var c = advance(b, 300, 105);
        assertEquals(List.of(new Step("LEFT", 300), new Step("LEFT", 300)),
                WalkingDirections.steps(List.of(a, b, c), 0, grid));
    }

    @Test void smallBendIsKeptIfEitherTheChordOrStraightAheadIsBlocked() {
        var fine = new SosRouteGrid(60, 40, .025, 0, 0, 0, new boolean[2400]);
        var a = new Point(.1, .4);
        var b = advance(a, 50, 0);
        var c = advance(b, 50, 20);
        var path = List.of(a, b, c);
        Arrays.fill(fine.free(), true);
        assertEquals(List.of(new Step("STRAIGHT", 100)), WalkingDirections.steps(path, 0, fine));
        for (var obstacle : List.of(new Point(.6, .49), new Point(.95, .4))) {
            int cell = fine.cell(obstacle);
            fine.free()[cell] = false;
            assertTrue(fine.hasClearView(a, b) && fine.hasClearView(b, c));
            assertEquals(List.of(new Step("STRAIGHT", 50), new Step("LEFT", 50)),
                    WalkingDirections.steps(path, 0, fine));
            fine.free()[cell] = true;
        }
    }

    @Test void evenAShortTurnCannotCrossBlockedCells() {
        var narrow = new SosRouteGrid(8, 3, .10, 0, 0, 0, new boolean[24]);
        for (int i : new int[]{0,1,2,3,11,19,20,21,22,23}) narrow.free()[i] = true;
        var start = new Point(.05,.05);
        var end = new Point(.75,.25);
        var planner = new WalkingRoutePlanner(narrow, Optional.empty(), List.of(start), end);
        var corners = planner.route(List.of(start), end).orElseThrow().points();
        assertEquals(List.of(new Step("STRAIGHT",30),new Step("LEFT",20),new Step("RIGHT",40)),
                WalkingDirections.steps(corners, 0, narrow));
        for (int i = 1; i < corners.size(); i++)
            assertTrue(narrow.hasClearView(corners.get(i-1), corners.get(i)));
    }

    @Test void preferredRoomPointWinsEvenIfFartherAndNoPlanIsWritten() {
        var result = route();
        assertEquals("FOUND", result.status());
        assertEquals(primary.getEndpointId(), result.endpointId());
        assertEquals(600, result.totalDistanceCm());
        assertEquals(List.of(new Step("STRAIGHT",600)), result.steps());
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
        route();
        primary.setXM(BigDecimal.valueOf(.6));
        assertEquals("AT_DESTINATION", route().status());
        assertTrue(route().steps().isEmpty());
        assertTrue(service.current(device).isEmpty());
    }

    @ParameterizedTest @CsvSource({"0,STRAIGHT","90,RIGHT","-90,LEFT","180,UTURN"})
    void firstTurnUsesRobotHeading(double degrees, String direction) {
        ((ObjectNode) sample.path("pose")).put("yawRad", Math.toRadians(degrees));
        assertEquals(direction, route().steps().getFirst().direction());
    }

    @Test void turnsUsePreviousWalkingDirection() {
        var corners = List.of(new Point(.5,.5),new Point(3.5,.5),new Point(3.5,2.5),new Point(7,2.5));
        assertEquals(List.of(new Step("STRAIGHT",300), new Step("LEFT",200), new Step("RIGHT",350)),
                WalkingDirections.steps(corners, 0, grid));
    }

    @Test void spokenRouteAroundTwoCornersHasThePiContract() throws Exception {
        // One-cell-wide corridor. A diagonal across either blocked corner is not walkable.
        Arrays.fill(grid.free(), false);
        for (int x = 0; x <= 3; x++) grid.free()[x] = true;
        for (int y = 0; y <= 2; y++) grid.free()[y * grid.width() + 3] = true;
        for (int x = 3; x <= 6; x++) grid.free()[2 * grid.width() + x] = true;
        primary.setYM(BigDecimal.valueOf(2.5));
        var answer = route();
        assertEquals(List.of(new Step("STRAIGHT",300), new Step("LEFT",200),
                new Step("RIGHT",300)), answer.steps());
        assertEquals(List.of(new NavigationSessionService.PlanPoint(.5,.5), new NavigationSessionService.PlanPoint(3.5,.5),
                new NavigationSessionService.PlanPoint(3.5,2.5), new NavigationSessionService.PlanPoint(6.5,2.5)),
                answer.pathPoints());
        assertEquals(answer, service.current(device).orElseThrow());
        var body = json.valueToTree(query);
        ((ObjectNode)body).remove("endpointId");
        assertEquals(query, json.treeToValue(body, Query.class));
        var response = json.readTree(json.writeValueAsBytes(answer));
        assertEquals(800, response.path("totalDistanceCm").asInt());
        assertFalse(response.toString().contains("turnDegrees"));
        assertEquals(mapId.toString(), response.path("mapId").asText());
        assertEquals(interaction.toString(), response.path("interactionId").asText());
        assertEquals(.5, response.at("/pathPoints/0/xM").asDouble());
        assertEquals(2.5, response.at("/pathPoints/3/yM").asDouble());
        assertEquals("LEFT", response.path("steps").get(1).path("direction").asText());
        if (Boolean.getBoolean("mar.voice.exportFixture")) {
            ((ObjectNode) sample.path("pose")).put("yawRad", Math.toRadians(35));
            var oblique = route();
            assertEquals("RIGHT", oblique.steps().getFirst().direction());
            var fixture = Map.of("interactionId", interaction, "robotId", robot, "query", body,
                    "response", response, "oblique", oblique);
            json.writeValue(new java.io.File("target/voice-directions-fixture.json"), fixture);
        }
    }
}
