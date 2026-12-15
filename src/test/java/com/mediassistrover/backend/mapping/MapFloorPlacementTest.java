package com.mediassistrover.backend.mapping;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mediassistrover.backend.enums.ZoneType;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.mapping.SosRouteGrid.Point;
import com.mediassistrover.backend.service.ZonePolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doReturn;

@ExtendWith(MockitoExtension.class)
class MapFloorPlacementTest {
    @Test void walkingGridBlocksUnknownCellsAndThinRestrictedBarriersWithoutMutatingSosGrid() throws Exception {
        UUID id = savedMap(0);
        var barrier = List.of(new Point(2.05, 0), new Point(2.15, 0), new Point(2.15, 6.99), new Point(2.05, 6.99));
        var grid = maps.walkingGrid(id, List.of(barrier));
        assertFalse(grid.walkable(new Point(.5, 6.5)));
        assertTrue(grid.shortest(List.of(new Point(1.5,.5)), new Point(4.5,.5)).isEmpty());
        assertTrue(maps.responseRouteGrid(id).walkable(new Point(2.5,.5)));
    }

    private final ObjectMapper json = new ObjectMapper();
    @Spy private MappingArchiveReader reader = new MappingArchiveReader(json, null, null);
    @Spy @InjectMocks private MapBundleService maps;

    // Top-to-bottom PGM with gray in the upper left and a one-cell interior wall.
    private UUID savedMap(double yaw) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("map.yaml"));
            zip.write(("image: map.pgm\nresolution: 1\norigin: [0, 0, " + yaw + "]\n"
                    + "negate: 0\noccupied_thresh: 0.65\nfree_thresh: 0.25\n").getBytes(StandardCharsets.US_ASCII));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("map.pgm"));
            zip.write("P5\n7 7\n255\n".getBytes(StandardCharsets.US_ASCII));
            for (int i = 0; i < 49; i++) zip.write(i == 0 ? 205 : i == 24 ? 0 : 254);
            zip.closeEntry();
        }
        UUID mapId = UUID.randomUUID();
        doReturn(bytes.toByteArray()).when(maps).bundle(mapId, null);
        return mapId;
    }

    @Test void endpointChecksTheOriginalScanAndItsStoredCoordinate() throws Exception {
        UUID mapId = savedMap(Math.PI / 2);
        maps.requireEndpointOnFloor(mapId, new BigDecimal("-0.5"), new BigDecimal("0.5"));
        assertThrows(BusinessRuleException.class, () -> maps.requireEndpointOnFloor(mapId, new BigDecimal("-6.5"), new BigDecimal("0.5")));
        assertThrows(BusinessRuleException.class, () -> maps.requireEndpointOnFloor(mapId, new BigDecimal("-3.5"), new BigDecimal("3.5")));
        assertThrows(BusinessRuleException.class, () -> maps.requireEndpointOnFloor(mapId, new BigDecimal("0.5"), new BigDecimal("0.5")));
        assertThrows(BusinessRuleException.class, () -> maps.requireEndpointOnFloor(mapId, new BigDecimal("-2.99999"), new BigDecimal("3.5")));
    }

    @Test void zoneChecksEdgesClosingSideInteriorAndConcaveCutouts() throws Exception {
        UUID mapId = savedMap(0);
        var enclosing = List.of(new Point(1.5,1.5), new Point(5.5,1.5), new Point(5.5,5.5), new Point(1.5,5.5));
        assertThrows(BusinessRuleException.class, () -> maps.requireZoneOnFloor(mapId, enclosing));
        assertThrows(BusinessRuleException.class, () -> maps.requireZoneOnFloor(mapId, enclosing.subList(0,3)));
        assertThrows(BusinessRuleException.class, () -> maps.requireZoneOnFloor(mapId,
                List.of(new Point(2,3.001), new Point(4,2.9991), new Point(4,1))));
        maps.requireZoneOnFloor(mapId, List.of(new Point(1.5,1.5), new Point(5.5,1.5), new Point(5.5,2.5),
                new Point(2.5,2.5), new Point(2.5,5.5), new Point(1.5,5.5)));
    }

    @Test void noStopZonesUseTheSamePolygonValidation() throws Exception {
        var malformed = json.readTree("{\"points\":[[0,0],[0,1]]}");
        assertThrows(BusinessRuleException.class, () -> ZonePolicy.validate(ZoneType.NO_STOP, malformed, null));
    }
}
