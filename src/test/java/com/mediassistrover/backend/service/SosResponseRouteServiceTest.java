package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mediassistrover.backend.dto.facility.MapPresentationContracts.*;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.exception.ResourceNotFoundException;
import com.mediassistrover.backend.mapping.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SosResponseRouteServiceTest {
    private final MapPresentationService presentations = mock(MapPresentationService.class);

    @Test void confirmedFallUsesPublishedDoorAndReportsTheWalkToTheExactPatientInCentimetres() {
        var incidents = mock(EmergencyIncidentRepository.class);
        var settings = mock(RuntimeSettingService.class);
        var rooms = mock(RoomRepository.class);
        var endpoints = mock(EndpointRepository.class);
        var maps = mock(MapBundleService.class);
        var rows = mock(MapPresentationRepository.class);
        var json = new ObjectMapper();
        var drawings = new MapPresentationService(rows, mock(FacilityMapRepository.class), endpoints, rooms,
                mock(SavedMapImageService.class), json, mock(jakarta.persistence.EntityManager.class),
                java.time.Clock.systemUTC(), mock(SosMonitoringRoomService.class));
        var service = new SosResponseRouteService(incidents, mock(StaffOperationalScopePolicy.class),
                settings, rooms, endpoints, maps, drawings);
        var floor = Floor.builder().floorId(UUID.randomUUID()).active(true).build();
        var map = FacilityMap.builder().mapId(UUID.randomUUID()).floor(floor).status(MapStatus.ACTIVE)
                .assetHash("recorded-scan").build();
        var room = Room.builder().roomId(UUID.randomUUID()).floor(floor).active(true).build();
        var origin = Endpoint.builder().map(map).room(room).active(true).accessible(true)
                .xM(BigDecimal.valueOf(.5)).yM(BigDecimal.valueOf(.5)).build();
        room.getEndpoints().add(origin);
        when(settings.getString(SosResponderRouting.MONITORING_ROOM_SETTING, "")).thenReturn(room.getRoomId().toString());
        when(rooms.findById(room.getRoomId())).thenReturn(Optional.of(room));
        when(endpoints.findByRoomRoomIdOrderByEndpointCodeAsc(room.getRoomId())).thenReturn(List.of(origin));
        var robot = Robot.builder().robotId(UUID.randomUUID()).build();
        var time = Instant.parse("2026-12-18T04:00:00Z");
        var data = json.createObjectNode().put("source", "CONTINUOUS_VISION_AI");
        data.putObject("patient_location").put("basis", "PATIENT_RGBD").put("x_m", 3.37).put("y_m", .52)
                .put("range_m", .82).put("captured_at", time.toString())
                .put("map_id", map.getMapId().toString()).put("map_asset_hash", map.getAssetHash());
        var detection = DetectionEvent.builder().robot(robot).map(map).detectedAt(time)
                .eventType(DetectionEventType.SUSPECTED_FALL).locationBasis(DetectionLocationBasis.OBJECT)
                .eventPayloadJson(data).build();
        var id = UUID.randomUUID();
        var incident = EmergencyIncident.builder().incidentId(id).map(map).robot(robot).detectionEvent(detection)
                .incidentType(EmergencyIncident.SUSPECTED_FALL_TYPE).status(EmergencyIncidentStatus.IN_PROGRESS)
                .xM(BigDecimal.valueOf(3.37)).yM(BigDecimal.valueOf(.52)).build();
        when(incidents.findById(id)).thenReturn(Optional.of(incident));
        var cells = new boolean[40 * 40];
        Arrays.fill(cells, true);
        when(maps.walkingGrid(map.getMapId(), List.of()))
                .thenReturn(new SosRouteGrid(40, 40, .1, 0, 0, 0, cells));
        var wall = new Feature("wall", FeatureType.WALL, "", "#334455",
                List.of(new Point(2., 0.), new Point(2., 4.)), .04, .1, null);
        var door = new Feature("door", FeatureType.DOOR, "", "#334455",
                List.of(new Point(2., 2.), new Point(2., 3.)), .02, .1, null);
        var row = new MapPresentation();
        row.setMapId(map.getMapId());
        row.setSourceAssetHash(map.getAssetHash());
        row.setDraftJson(json.valueToTree(new Document(1, "#ffffff", List.of(wall))));
        when(rows.findById(map.getMapId())).thenReturn(Optional.of(row));

        // A draft alone cannot block a route on a clear scan.
        assertEquals("FOUND", service.route(id, null).status());
        row.setPublishedJson(json.valueToTree(new Document(1, "#ffffff", List.of(wall, door))));
        var result = service.route(id, null);
        assertEquals("FOUND", result.status());
        assertEquals("PATIENT_RGBD", result.destinationBasis());
        assertEquals("cm", result.unit());
        assertEquals(result.origin(), result.points().getFirst());
        assertEquals(result.patientLocation(), result.points().getLast());
        assertEquals(result.patientLocation(), result.destination());
        assertEquals(337., result.destination().xCm(), 1e-9);
        assertEquals(52., result.destination().yCm(), 1e-9);
        assertTrue(result.points().contains(new SosResponseRouteService.Point(200, 250)),
                "The walk must pass through the published door centre");
        double cm = 0;
        for (int i = 1; i < result.points().size(); i++) {
            var a = result.points().get(i - 1);
            var b = result.points().get(i);
            cm += Math.hypot(a.xCm() - b.xCm(), a.yCm() - b.yCm());
        }
        assertTrue(cm > 400);
        assertEquals(cm, result.distanceCm(), 1e-8);
        row.setPublishedJson(row.getDraftJson());
        var closed = service.route(id, null);
        assertEquals("NO_PATH", closed.reason());
        assertTrue(closed.points().isEmpty());
        row.setSourceAssetHash("different-scan");
        assertEquals("MAP_DATA_UNAVAILABLE", service.route(id, null).reason());
    }

    @ParameterizedTest
    @EnumSource(value = EmergencyIncidentStatus.class, names = {"RESOLVED", "CLOSED", "FALSE_ALARM"})
    void pastFallsShowOnlyRecordedLocationsAndCannotRequestDirections(EmergencyIncidentStatus status) {
        var incidents = mock(EmergencyIncidentRepository.class);
        var scope = mock(StaffOperationalScopePolicy.class);
        var maps = mock(MapBundleService.class);
        var service = new SosResponseRouteService(incidents, scope, mock(RuntimeSettingService.class),
                mock(RoomRepository.class), mock(EndpointRepository.class), maps, presentations);
        var map = FacilityMap.builder().mapId(UUID.randomUUID()).assetHash("recorded-hash").build();
        var robot = Robot.builder().robotId(UUID.randomUUID()).build();
        var observed = Instant.parse("2026-12-18T03:40:15Z");
        var evidence = new ObjectMapper().createObjectNode().put("source", "CONTINUOUS_VISION_AI");
        evidence.putObject("robot_viewpoint").put("x_m", .25).put("y_m", .50)
                .put("captured_at", observed.toString()).put("map_asset_hash", map.getAssetHash());
        var detection = DetectionEvent.builder().robot(robot).map(map).detectedAt(observed)
                .eventType(DetectionEventType.SUSPECTED_FALL).locationBasis(DetectionLocationBasis.UNKNOWN)
                .eventPayloadJson(evidence).build();
        var id = UUID.randomUUID();
        var incident = EmergencyIncident.builder().incidentId(id).incidentType(EmergencyIncident.SUSPECTED_FALL_TYPE)
                .status(status).map(map).robot(robot).detectionEvent(detection).build();
        when(incidents.findById(id)).thenReturn(Optional.of(incident));

        var preview = service.preview(id, null);
        verify(scope).requireIncidentAccess(incident, null);
        assertEquals("PREVIEW", preview.status());
        assertEquals("ROBOT_VIEWPOINT", preview.destinationBasis());
        assertEquals(new SosResponseRouteService.Point(25, 50), preview.robotObservationLocation());
        assertNull(preview.patientLocation());
        assertNull(preview.estimatedPatientLocation());
        assertTrue(preview.points().isEmpty());
        assertThrows(BusinessRuleException.class, () -> service.route(id, null));
        verifyNoInteractions(maps);
    }

    @Test void previewStillRejectsOtherIncidentTypesAndArchivedFalls() {
        var incidents = mock(EmergencyIncidentRepository.class);
        var service = new SosResponseRouteService(incidents, mock(StaffOperationalScopePolicy.class),
                mock(RuntimeSettingService.class), mock(RoomRepository.class), mock(EndpointRepository.class),
                mock(MapBundleService.class), presentations);
        var id = UUID.randomUUID();
        var incident = EmergencyIncident.builder().incidentId(id).incidentType(EmergencyIncident.SOS_TYPE)
                .status(EmergencyIncidentStatus.CLOSED).build();
        when(incidents.findById(id)).thenReturn(Optional.of(incident));
        assertThrows(BusinessRuleException.class, () -> service.preview(id, null));
        incident.setIncidentType(EmergencyIncident.SUSPECTED_FALL_TYPE);
        incident.setArchivedAt(Instant.parse("2026-12-18T04:00:00Z"));
        assertThrows(ResourceNotFoundException.class, () -> service.preview(id, null));
    }

    @Test void kenEstimateIsVisibleOnPreviewAndRouteButNeverUsedForDirections() {
        var incidents = mock(EmergencyIncidentRepository.class);
        var settings = mock(RuntimeSettingService.class);
        var maps = mock(MapBundleService.class);
        var service = new SosResponseRouteService(incidents, mock(StaffOperationalScopePolicy.class),
                settings, mock(RoomRepository.class), mock(EndpointRepository.class), maps, presentations);
        var map = FacilityMap.builder().mapId(UUID.randomUUID()).status(MapStatus.ACTIVE).assetHash("test-hash").build();
        var robot = Robot.builder().robotId(UUID.randomUUID()).build();
        var observed = Instant.parse("2026-11-15T15:00:00Z");
        var evidence = new ObjectMapper().createObjectNode().put("source", "CONTINUOUS_VISION_AI");
        var viewpoint = evidence.putObject("robot_viewpoint").put("x_m", .15).put("y_m", .10)
                .put("captured_at", observed.toString()).put("map_asset_hash", map.getAssetHash());
        var estimate = evidence.putObject("patient_location_estimate").put("basis", "PATIENT_RGBD_ESTIMATE")
                .put("x_m", .85).put("y_m", .10).put("range_m", .7).put("method", "KEN_BOX_CLUSTER")
                .put("captured_at", observed.toString()).put("map_id", map.getMapId().toString())
                .put("map_asset_hash", map.getAssetHash());
        var detection = DetectionEvent.builder().robot(robot).map(map).detectedAt(observed)
                .eventType(DetectionEventType.SUSPECTED_FALL).locationBasis(DetectionLocationBasis.UNKNOWN)
                .eventPayloadJson(evidence).build();
        var id = UUID.randomUUID();
        var incident = EmergencyIncident.builder().incidentId(id).incidentType(EmergencyIncident.SUSPECTED_FALL_TYPE)
                .status(EmergencyIncidentStatus.OPEN).map(map).robot(robot).detectionEvent(detection).build();
        when(incidents.findById(id)).thenReturn(Optional.of(incident));
        var preview = service.preview(id, null);
        assertEquals("KEN_BOX_CLUSTER", preview.estimateMethod());
        assertEquals(.7, preview.estimatedRangeM());
        assertEquals(observed, preview.estimatedCapturedAt());
        assertEquals(85., preview.estimatedPatientLocation().xCm(), 1e-9);
        assertNull(preview.patientLocation());
        assertNull(preview.cameraRangeM());
        incident.setStatus(EmergencyIncidentStatus.IN_PROGRESS);
        var later = observed.plusSeconds(6);
        evidence.remove("robot_viewpoint");
        evidence.putObject("estimate_refinement").put("captured_at", later.toString())
                .set("robot_viewpoint", viewpoint.put("captured_at", later.toString()));
        estimate.put("captured_at", later.toString()).put("method", "KEN_JOINT_CLUSTER");
        var route = service.route(id, null);
        assertEquals("KEN_JOINT_CLUSTER", route.estimateMethod());
        assertEquals(later, route.estimatedCapturedAt());
        assertEquals("UNAVAILABLE", route.status());
        assertNull(route.patientLocation());
        assertNull(route.robotApproach());
        assertNull(route.destination());
        assertTrue(route.points().isEmpty());
        estimate.put("captured_at", observed.toString());
        assertNull(service.route(id, null).estimatedPatientLocation());
        estimate.put("captured_at", later.toString()).put("map_asset_hash", "different-map");
        assertNull(service.route(id, null).estimatedPatientLocation());
        verifyNoInteractions(settings, maps);
    }

    @Test void responseUsesCentimetresAndReportsMissingCoordinates() {
        var incidents = mock(EmergencyIncidentRepository.class);
        var scope = mock(StaffOperationalScopePolicy.class);
        var settings = mock(RuntimeSettingService.class);
        var rooms = mock(RoomRepository.class);
        var endpoints = mock(EndpointRepository.class);
        var maps = mock(MapBundleService.class);
        var service = new SosResponseRouteService(incidents,scope,settings,rooms,endpoints,maps,presentations);
        var floor = Floor.builder().floorId(UUID.randomUUID()).active(true).build();
        var map = FacilityMap.builder().mapId(UUID.randomUUID()).floor(floor).status(MapStatus.ACTIVE).assetHash("test-hash").build();
        var room = Room.builder().roomId(UUID.randomUUID()).floor(floor).active(true).build();
        room.getEndpoints().add(Endpoint.builder().map(map).room(room).active(true).build());
        var incident = EmergencyIncident.builder().incidentId(UUID.randomUUID()).incidentType("SOS")
                .status(EmergencyIncidentStatus.IN_PROGRESS).map(map)
                .xM(new BigDecimal(".25")).yM(new BigDecimal(".05")).build();
        when(incidents.findById(incident.getIncidentId())).thenReturn(Optional.of(incident));
        when(settings.getString(SosResponderRouting.MONITORING_ROOM_SETTING,"")).thenReturn(room.getRoomId().toString());
        when(rooms.findById(room.getRoomId())).thenReturn(Optional.of(room));
        when(endpoints.findByRoomRoomIdOrderByEndpointCodeAsc(room.getRoomId())).thenReturn(List.of(
                Endpoint.builder().map(map).active(true).accessible(true).xM(new BigDecimal(".05")).yM(new BigDecimal(".05")).build()));
        when(maps.responseRouteGrid(map.getMapId())).thenReturn(new SosRouteGrid(3,1,.1,0,0,0,new boolean[]{true,true,true}));
        var response = service.route(incident.getIncidentId(),null);
        assertEquals("FOUND",response.status());
        assertEquals("cm",response.unit());
        assertEquals(25,response.destination().xCm(),1e-9);
        assertEquals(20,response.distanceCm(),1e-9);
        verifyNoInteractions(presentations);
        verify(scope).requireIncidentAccess(incident,null);
        incident.setXM(null);
        assertEquals("SOS_POSITION_MISSING",service.route(incident.getIncidentId(),null).reason());

        var robot = Robot.builder().robotId(UUID.randomUUID()).build();
        var observedAt = Instant.parse("2026-11-12T03:00:00Z");
        var evidence = new ObjectMapper().createObjectNode().put("source", "PATROL_VISION_AI");
        var viewpoint = evidence.putObject("robot_viewpoint").put("x_m", new BigDecimal(".25"))
                .put("y_m", new BigDecimal(".05")).put("captured_at", observedAt.toString())
                .put("map_asset_hash", map.getAssetHash());
        incident.setIncidentType(EmergencyIncident.SUSPECTED_FALL_TYPE);
        incident.setRobot(robot);
        incident.setXM(new BigDecimal(".25"));
        incident.setDetectionEvent(DetectionEvent.builder().robot(robot).map(map).detectedAt(observedAt)
                .eventType(DetectionEventType.SUSPECTED_FALL).locationBasis(DetectionLocationBasis.ROBOT)
                .eventPayloadJson(evidence).build());
        incident.setStatus(EmergencyIncidentStatus.OPEN);
        assertThrows(BusinessRuleException.class, () -> service.route(incident.getIncidentId(), null));
        incident.setStatus(EmergencyIncidentStatus.IN_PROGRESS);
        var fallRoute = service.route(incident.getIncidentId(), null);
        assertEquals("UNAVAILABLE", fallRoute.status());
        assertEquals("PATIENT_LOCATION_UNAVAILABLE", fallRoute.reason());
        assertNull(fallRoute.destination());
        assertTrue(fallRoute.points().isEmpty());
        assertNotNull(fallRoute.robotObservationLocation());
        assertEquals(observedAt, fallRoute.destinationCapturedAt());

        // Continuous observations can carry a verified robot viewpoint without patient coordinates.
        evidence.put("source", "CONTINUOUS_VISION_AI");
        incident.getDetectionEvent().setLocationBasis(DetectionLocationBasis.UNKNOWN);
        incident.setXM(null);
        incident.setYM(null);
        var observedRoute = service.route(incident.getIncidentId(), null);
        assertEquals("UNAVAILABLE", observedRoute.status());
        assertEquals("PATIENT_LOCATION_UNAVAILABLE", observedRoute.reason());
        assertNotNull(observedRoute.robotObservationLocation());
        assertNull(observedRoute.destination());
        assertNull(observedRoute.patientLocation());

        viewpoint.put("captured_at", observedAt.minusSeconds(5).toString());
        assertNull(service.route(incident.getIncidentId(), null).robotObservationLocation());
        viewpoint.put("captured_at", observedAt.toString()).put("map_asset_hash", "changed");
        assertNull(service.route(incident.getIncidentId(), null).destination());
        viewpoint.remove("map_asset_hash");
        assertNull(service.route(incident.getIncidentId(), null).destination());
    }

    @Test void rgbdSeparatesPatientFromViewpointAndOnlyProposesVisibleStandOff() {
        var incidents = mock(EmergencyIncidentRepository.class);
        var settings = mock(RuntimeSettingService.class);
        var rooms = mock(RoomRepository.class);
        var endpoints = mock(EndpointRepository.class);
        var maps = mock(MapBundleService.class);
        var service = new SosResponseRouteService(incidents, mock(StaffOperationalScopePolicy.class),
                settings, rooms, endpoints, maps, presentations);
        var floor = Floor.builder().floorId(UUID.randomUUID()).active(true).build();
        var map = FacilityMap.builder().mapId(UUID.randomUUID()).floor(floor).status(MapStatus.ACTIVE).assetHash("depth-hash").build();
        var room = Room.builder().roomId(UUID.randomUUID()).floor(floor).active(true).build();
        room.getEndpoints().add(Endpoint.builder().map(map).room(room).active(true).build());
        var robot = Robot.builder().robotId(UUID.randomUUID()).build();
        var observedAt = Instant.parse("2026-11-15T15:00:00Z");
        var evidence = new ObjectMapper().createObjectNode().put("source", "PATROL_VISION_AI");
        var patient = evidence.putObject("patient_location").put("basis", "PATIENT_RGBD")
                .put("x_m", 2.15).put("y_m", .10).put("range_m", 1.9)
                .put("captured_at", observedAt.toString()).put("map_id", map.getMapId().toString())
                .put("map_asset_hash", map.getAssetHash());
        evidence.putObject("robot_viewpoint").put("x_m", .15).put("y_m", .10)
                .put("captured_at", observedAt.toString()).put("map_asset_hash", map.getAssetHash());
        var detection = DetectionEvent.builder().robot(robot).map(map).detectedAt(observedAt)
                .eventType(DetectionEventType.SUSPECTED_FALL).locationBasis(DetectionLocationBasis.OBJECT)
                .eventPayloadJson(evidence).build();
        var incident = EmergencyIncident.builder().incidentId(UUID.randomUUID()).incidentType(EmergencyIncident.SUSPECTED_FALL_TYPE)
                .status(EmergencyIncidentStatus.IN_PROGRESS).robot(robot).map(map).detectionEvent(detection)
                .xM(BigDecimal.valueOf(2.15)).yM(BigDecimal.valueOf(.10)).build();
        when(incidents.findById(incident.getIncidentId())).thenReturn(Optional.of(incident));
        when(settings.getString(SosResponderRouting.MONITORING_ROOM_SETTING, "")).thenReturn(room.getRoomId().toString());
        when(rooms.findById(room.getRoomId())).thenReturn(Optional.of(room));
        var origin = Endpoint.builder().map(map).active(true).accessible(true)
                .xM(BigDecimal.valueOf(.10)).yM(BigDecimal.valueOf(.10)).build();
        var approach = Endpoint.builder().endpointId(UUID.randomUUID()).endpointCode("APPROACH_A").map(map)
                .active(true).accessible(true).xM(BigDecimal.valueOf(.65)).yM(BigDecimal.valueOf(.10)).build();
        var tooClose = Endpoint.builder().endpointId(UUID.randomUUID()).map(map).active(true).accessible(true)
                .xM(BigDecimal.valueOf(1.9)).yM(BigDecimal.valueOf(.10)).build();
        when(endpoints.findByRoomRoomIdOrderByEndpointCodeAsc(room.getRoomId())).thenReturn(List.of(origin));
        when(endpoints.findByMapMapIdOrderByEndpointCodeAsc(map.getMapId())).thenReturn(List.of(tooClose, approach));
        var open = new boolean[12];
        Arrays.fill(open, true);
        when(maps.walkingGrid(map.getMapId(), List.of())).thenReturn(new SosRouteGrid(12, 1, .25, 0, 0, 0, open));

        incident.setStatus(EmergencyIncidentStatus.OPEN);
        var preview = service.preview(incident.getIncidentId(), null);
        assertEquals("PREVIEW", preview.status());
        assertEquals("PATIENT_RGBD", preview.destinationBasis());
        assertEquals(215, preview.patientLocation().xCm(), 1e-9);
        assertEquals(preview.patientLocation(), preview.destination());
        assertTrue(preview.points().isEmpty());
        assertNull(preview.origin());
        assertNull(preview.robotApproach());
        assertThrows(BusinessRuleException.class, () -> service.route(incident.getIncidentId(), null));
        incident.setStatus(EmergencyIncidentStatus.CLOSED);
        assertEquals(preview, service.preview(incident.getIncidentId(), null));
        verifyNoInteractions(maps);
        assertThrows(BusinessRuleException.class, () -> service.route(incident.getIncidentId(), null));
        incident.setStatus(EmergencyIncidentStatus.IN_PROGRESS);

        var direct = service.route(incident.getIncidentId(), null);
        assertEquals("PATIENT_RGBD", direct.destinationBasis());
        assertEquals(215, direct.patientLocation().xCm(), 1e-9);
        assertEquals(15, direct.robotObservationLocation().xCm(), 1e-9);
        assertEquals(1.9, direct.cameraRangeM(), 1e-9);
        assertEquals(approach.getEndpointId(), direct.robotApproach().endpointId());
        assertEquals(direct.patientLocation(), direct.destination());
        assertEquals(direct.patientLocation(), direct.points().getLast());
        assertEquals(205., direct.distanceCm(), 1e-9);
        evidence.put("source", "CONTINUOUS_VISION_AI");
        assertEquals("PATIENT_RGBD", service.route(incident.getIncidentId(), null).destinationBasis());

        var later = observedAt.plusSeconds(4);
        patient.put("captured_at", later.toString());
        assertNull(service.route(incident.getIncidentId(), null).patientLocation());
        var refinement = evidence.putObject("location_refinement").put("captured_at", later.toString());
        var refinedView = refinement.putObject("robot_viewpoint").put("x_m", .25).put("y_m", .10)
                .put("captured_at", later.toString()).put("map_asset_hash", map.getAssetHash());
        var enriched = service.route(incident.getIncidentId(), null);
        assertEquals("FOUND", enriched.status());
        assertEquals(later, enriched.destinationCapturedAt());
        assertEquals(25, enriched.robotObservationLocation().xCm(), 1e-9);
        assertEquals(215, enriched.patientLocation().xCm(), 1e-9);
        refinedView.put("captured_at", observedAt.toString());
        assertNull(service.route(incident.getIncidentId(), null).patientLocation());
        evidence.remove("location_refinement");
        patient.put("captured_at", observedAt.toString());

        open[8] = false;
        when(endpoints.findByMapMapIdOrderByEndpointCodeAsc(map.getMapId())).thenReturn(List.of());
        var nearby = service.route(incident.getIncidentId(), null);
        assertEquals("FOUND", nearby.status());
        assertEquals("PATIENT_RGBD_NEARBY_WALKABLE", nearby.destinationBasis());
        assertEquals(187.5, nearby.destination().xCm(), 1e-9);
        assertEquals(nearby.destination(), nearby.points().getLast());
        assertEquals(215, nearby.patientLocation().xCm(), 1e-9);
        assertNull(nearby.robotApproach());
        when(endpoints.findByRoomRoomIdOrderByEndpointCodeAsc(room.getRoomId())).thenReturn(List.of(
                Endpoint.builder().map(map).active(true).accessible(true)
                        .xM(BigDecimal.valueOf(2.9)).yM(BigDecimal.valueOf(.10)).build()));
        var blocked = service.route(incident.getIncidentId(), null);
        assertEquals("UNAVAILABLE", blocked.status());
        assertTrue(blocked.points().isEmpty());
        assertNull(blocked.robotApproach());
        assertEquals(215, blocked.patientLocation().xCm(), 1e-9);

        patient.put("map_asset_hash", "different-asset");
        assertNull(service.route(incident.getIncidentId(), null).patientLocation());
    }
}
