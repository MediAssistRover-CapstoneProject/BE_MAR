package com.mediassistrover.backend.mapping;

import com.mediassistrover.backend.dto.facility.MapPresentationContracts;
import com.mediassistrover.backend.dto.facility.MapPresentationContracts.Document;
import com.mediassistrover.backend.dto.facility.MapPresentationContracts.Feature;
import com.mediassistrover.backend.dto.facility.MapPresentationContracts.FeatureType;
import com.mediassistrover.backend.mapping.SosRouteGrid.Point;
import com.mediassistrover.backend.mapping.SosRouteGrid.Route;
import org.junit.jupiter.api.Test;

import java.util.*;

import static com.mediassistrover.backend.dto.facility.MapPresentationContracts.FeatureType.*;
import static org.junit.jupiter.api.Assertions.*;

class SosFallWalkingMapTest {
    private static SosRouteGrid scan() {
        var floor = new boolean[80 * 60];
        Arrays.fill(floor, true);
        return new SosRouteGrid(80, 60, .1, 0, 0, 0, floor);
    }

    private static Feature feature(FeatureType type, double... xy) {
        var pts = new ArrayList<MapPresentationContracts.Point>();
        for (int i = 0; i < xy.length; i += 2)
            pts.add(new MapPresentationContracts.Point(xy[i], xy[i + 1]));
        return new Feature(UUID.randomUUID().toString(), type, "", "#333333", pts, .05, .2, null);
    }

    private static Route walk(SosRouteGrid grid, Point start, Point patient) {
        var raw = grid.shortest(List.of(start), patient).orElseThrow();
        var route = FallWalkingMap.simplify(grid, raw);
        assertEquals(start, route.points().getFirst());
        assertEquals(patient, route.points().getLast());
        assertTrue(route.distance() <= raw.distance() + 1e-8);
        double distance = 0;
        for (int i = 1; i < route.points().size(); i++) {
            var a = route.points().get(i - 1);
            var b = route.points().get(i);
            double length = Math.hypot(b.x() - a.x(), b.y() - a.y());
            distance += length;
            for (int k = 0; k <= 1000; k++) {
                var p = new Point(a.x() + k * (b.x() - a.x()) / 1000, a.y() + k * (b.y() - a.y()) / 1000);
                assertTrue(grid.walkable(p), () -> "Segment crosses blocked floor at " + p);
            }
        }
        assertEquals(distance, route.distance(), 1e-8);
        return route;
    }

    @Test void followsTheCorridorAndBothRoomDoorsInsteadOfCrossingTheUnmarkedMiddle() {
        var start = new Point(1.11, 1.75);
        var patient = new Point(6.83, 1.82);
        var drawing = new Document(1, "#ffffff", List.of(
                feature(ROOM, 0, 0, 2, 0, 2, 4, 0, 4),
                feature(ROOM, 6, 0, 8, 0, 8, 4, 6, 4),
                feature(CORRIDOR, 0, 4, 8, 4, 8, 5, 0, 5),
                feature(DOOR, .5, 4, 1.5, 4, .5, 3),
                feature(DOOR, 7.5, 4, 6.5, 4, 7.5, 5)));
        var floor = scan();
        var grid = FallWalkingMap.apply(floor, drawing, List.of(start), patient);
        var route = walk(grid, start, patient);
        assertFalse(grid.walkable(new Point(4, 2)));
        assertTrue(route.points().stream().anyMatch(p -> p.y() > 4));
        assertTrue(route.points().size() >= 4);
        assertTrue(floor.walkable(new Point(4, 2)));
    }

    @Test void neverCutsAcrossTheInsideCornerOfAnLShapedCorridorOnAnOpenScan() {
        var start = new Point(.45, 5.57);
        var patient = new Point(7.72, .36);
        var hall = feature(CORRIDOR, 0, 0, 8, 0, 8, 1, 1, 1, 1, 6, 0, 6);
        var grid = FallWalkingMap.apply(scan(), new Document(1, "#ffffff", List.of(hall)),
                List.of(start), patient);
        var route = walk(grid, start, patient);
        assertTrue(route.distance() > 11);
        assertTrue(route.points().stream().anyMatch(p -> p.x() <= 1 && p.y() <= 1));
    }

    @Test void partialDrawingKeepsTheRealExitAndATerminalOnTheRoomEdge() {
        var start = new Point(1.03, 1.21);
        var patient = new Point(7.22, 1.21);
        var drawing = new Document(1, "#ffffff", List.of(
                feature(ROOM, 0, 0, 1.03, 0, 1.03, 2, 0, 2),
                feature(CORRIDOR, 0, 5, 2, 5, 2, 6, 0, 6)));
        var grid = FallWalkingMap.apply(scan(), drawing, List.of(start), patient);
        assertEquals(6.19, walk(grid, start, patient).distance(), 1e-8);
    }

    @Test void wallAndThresholdRotateWithTheScanButNotWithTheDisplay() {
        var floor = new SosRouteGrid(80, 60, .1, 10, -3, Math.PI / 2, scan().free());
        var start = new Point(9, -2);
        var patient = new Point(9, 4);
        var drawing = new Document(1, "#ffffff", List.of(
                feature(WALL, 4, 0, 4, 3.5, 4, 6),
                feature(DOOR, 4, 4, 4, 3, 3, 4),
                feature(DOOR, 3, 1, 5, 1)), -72.);
        var grid = FallWalkingMap.apply(floor, drawing, List.of(start), patient);
        assertFalse(grid.walkable(new Point(9, 1))); // transverse door must not erase this wall
        var route = walk(grid, start, patient);
        assertTrue(route.points().stream().anyMatch(p -> p.x() < 7));
    }

    @Test void doorCannotReopenAnOccupiedScanOrACrossingWall() {
        var start = new Point(1, 1);
        var patient = new Point(7, 1);
        var wall = feature(WALL, 4, 0, 4, 6);
        var door = feature(DOOR, 4, 3, 4, 4);
        var floor = scan();
        for (int y = 30; y < 40; y++) floor.free()[y * 80 + 40] = false;
        var blocked = FallWalkingMap.apply(floor, new Document(1, "#ffffff", List.of(wall, door)),
                List.of(start), patient);
        assertTrue(blocked.shortest(List.of(start), patient).isEmpty());
        var closed = FallWalkingMap.apply(scan(), new Document(1, "#ffffff", List.of(wall)),
                List.of(start), patient);
        assertTrue(closed.shortest(List.of(start), patient).isEmpty());
        var crossed = FallWalkingMap.apply(scan(), new Document(1, "#ffffff",
                List.of(wall, door, feature(WALL, 1, 3.5, 7, 3.5))), List.of(start), patient);
        assertFalse(crossed.walkable(new Point(4, 3.5)));
    }

    @Test void anUnrelatedRoomIsNotAShortcutAndGapsInDrawnWallsRemainUsable() {
        var start = new Point(.5, 2);
        var patient = new Point(7, 2);
        var grid = FallWalkingMap.apply(scan(), new Document(1, "#ffffff", List.of(
                feature(ROOM, 2, 0, 4, 0, 4, 4, 2, 4),
                feature(WALL, 6, 0, 6, 4), feature(WALL, 6, 5, 6, 6))),
                List.of(start), patient);
        var route = walk(grid, start, patient);
        assertTrue(route.points().stream().anyMatch(p -> p.y() > 4));
    }

    @Test void simplificationKeepsBlockedCornersAndExactLastCoordinateInsideOneCell() {
        var grid = scan();
        grid.free()[1] = false;
        var start = new Point(.05, .05);
        var patient = new Point(.15, .15);
        assertEquals(3, walk(grid, start, patient).points().size());
        assertEquals(2, walk(grid, start, new Point(.073, .051)).points().size());
    }
}
