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
        var planner = new WalkingRoutePlanner(grid, Optional.empty(), List.of(start), patient);
        var route = planner.simplify(raw.points());
        assertTrue(route.distance() <= raw.distance() + 1e-8);
        return checkRoute(grid, start, patient, route);
    }

    private static Route checkRoute(SosRouteGrid grid, Point start, Point patient, Route route) {
        assertEquals(start, route.points().getFirst());
        assertEquals(patient, route.points().getLast());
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
        var planner = new WalkingRoutePlanner(floor, Optional.of(drawing), List.of(start), patient);
        var grid = planner.grid();
        var route = checkRoute(grid, start, patient, planner.route(List.of(start), patient).orElseThrow());
        assertFalse(grid.walkable(new Point(4, 2)));
        assertTrue(route.points().containsAll(List.of(new Point(1,4), new Point(7,4))));
        for (double x : new double[]{2, 4, 6}) assertEquals(4.5, yAt(route, x), .06);
        assertTrue(floor.walkable(new Point(4, 2)));
    }

    private static double yAt(Route route, double x) {
        var pts = route.points();
        for (int i = 1; i < pts.size(); i++) {
            Point a = pts.get(i - 1), b = pts.get(i);
            if (a.x() <= x && x < b.x()) return a.y() + (x - a.x()) * (b.y() - a.y()) / (b.x() - a.x());
        }
        throw new AssertionError("Route does not cross x=" + x + ": " + route);
    }

    @Test void aGapBetweenWallSegmentsCentresTheWalkInBothDirectionsWithoutADoorFeature() {
        var drawing = new Document(1, "#ffffff", List.of(
                feature(WALL, 4,2, 4,1, 4,0), feature(WALL, 4,6, 4,3)));
        var start = new Point(1.05, .85);
        var end = new Point(6.85, 1.65);
        var planner = new WalkingRoutePlanner(scan(), Optional.of(drawing), List.of(start), end);
        var forward = checkRoute(planner.grid(), start, end, planner.route(List.of(start), end).orElseThrow());
        var reverse = checkRoute(planner.grid(), end, start, planner.route(List.of(end), start).orElseThrow());
        assertEquals(2.5, yAt(forward, 4), 1e-8);
        assertEquals(2.5, yAt(new Route(reverse.points().reversed(), reverse.distance()), 4), 1e-8);
    }

    @Test void inferredSideWallAndAngledEntrancesFollowMapYawAndIgnoreDisplayRotation() {
        var grid = new SosRouteGrid(80, 60, .1, 10, -3, Math.PI / 2, scan().free());
        var drawing = new Document(1, "#ffffff", List.of(
                feature(ROOM, 1,1, 3,1, 3,2.02, 1,2.02),
                feature(WALL, 1,0, 1,5), feature(WALL, 3,2, 1.8,2),
                feature(ROOM, 5,1, 7,1, 7,3, 5.5,3, 5,2.5),
                feature(WALL, 5,1, 5,2.5), feature(WALL, 5.5,3, 7,3)), -48.);
        var doors = WalkingDoor.thresholds(grid, drawing);
        assertEquals(2, doors.size());
        for (Point mid : List.of(grid.mapPoint(1.4, 2), grid.mapPoint(5.25, 2.75)))
            assertTrue(doors.stream().map(WalkingDoor::middle)
                    .anyMatch(p -> Math.hypot(p.x() - mid.x(), p.y() - mid.y()) < 1e-8));
    }

    @Test void nearbyWallsOfDifferentRoomsDoNotCreateADoorAcrossTheHall() {
        var drawing = new Document(1, "#ffffff", List.of(
                feature(ROOM, 1,1, 3,1, 3,3, 1,3), feature(WALL, 1,1, 3,1),
                feature(ROOM, 4,1, 6,1, 6,3, 4,3), feature(WALL, 4,1, 6,1)));
        assertTrue(WalkingDoor.thresholds(scan(), drawing).isEmpty());
    }

    @Test void explicitThresholdWinsAndAClosedScanStaysClosedEvenWithAnInferredGap() {
        var lower = feature(WALL, 4,0, 4,2);
        var upper = feature(WALL, 4,3, 4,6);
        var drawn = new Document(1, "#ffffff", List.of(lower, upper, feature(DOOR, 4,2.1, 4,2.7)));
        var doors = WalkingDoor.thresholds(scan(), drawn);
        assertEquals(1, doors.size());
        assertEquals(2.4, doors.getFirst().middle().y(), 1e-8);
        var gap = new Document(1, "#ffffff", List.of(lower, upper));
        var floor = scan();
        var start = new Point(1,1);
        var end = new Point(7,1);
        for (int row = 20; row < 30; row++) floor.free()[row * floor.width() + 40] = row == 27;
        var planner = new WalkingRoutePlanner(floor, Optional.of(gap), List.of(start), end);
        var route = checkRoute(planner.grid(), start, end, planner.route(List.of(start), end).orElseThrow());
        assertEquals(2.75, yAt(route, 4.05), .05);
        floor.free()[27 * floor.width() + 40] = false;
        var closed = new WalkingRoutePlanner(floor, Optional.of(gap), List.of(start), end);
        assertTrue(closed.route(List.of(start), end).isEmpty());
    }

    @Test void scanAlonePullsBothDirectionsAwayFromTheWallButKeepsTheEndpoints() {
        var grid = scan();
        for (int i = 0; i < grid.free().length; i++) {
            int row = i / grid.width();
            grid.free()[i] = row >= 10 && row < 19;
        }
        var from = new Point(.55, 1.05);
        var to = new Point(7.45, 1.05);
        var planner = new WalkingRoutePlanner(grid, Optional.empty(), List.of(from), to);
        for (boolean reverse : List.of(false, true)) {
            Point a = reverse ? to : from, b = reverse ? from : to;
            var route = checkRoute(grid, a, b, planner.route(List.of(a), b).orElseThrow());
            if (reverse) route = new Route(route.points().reversed(), route.distance());
            for (double x : new double[]{2, 4, 6}) assertEquals(1.45, yAt(route, x), .06);
        }
    }

    @Test void aWideHallAlsoUsesItsCentreWhenTheDirectLineIsFree() {
        var scan = new SosRouteGrid(160, 60, .05, 0, 0, 0, new boolean[160 * 60]);
        Arrays.fill(scan.free(), true);
        var from = new Point(.5, .6);
        var to = new Point(5.5, .6);
        var planner = new WalkingRoutePlanner(scan, Optional.empty(), List.of(from), to);
        var route = checkRoute(scan, from, to, planner.route(List.of(from), to).orElseThrow());
        assertEquals(1.5, yAt(route, 3), .06);
    }

    @Test void aBlockedDoorMiddleStillAllowsTheOnlyFreeCellAndNeverReopensTheScan() {
        var grid = scan();
        var from = new Point(1.05, 2.05);
        var to = new Point(6.95, 2.05);
        var drawing = new Document(1, "#ffffff", List.of(
                feature(WALL, 4,0, 4,6), feature(DOOR, 4,2, 4,3)));
        for (int row = 20; row < 30; row++) grid.free()[row * grid.width() + 40] = row == 27;
        var planner = new WalkingRoutePlanner(grid, Optional.of(drawing), List.of(from), to);
        var route = checkRoute(planner.grid(), from, to, planner.route(List.of(from), to).orElseThrow());
        assertEquals(2.75, yAt(route, 4.05), .05);
        assertFalse(grid.walkable(new Point(4,2.5)));
    }

    @Test void crossingAStandaloneDoorUsesItsMiddleWithoutBacktrackingOrAddingAStraightInstruction() {
        var drawing = new Document(1, "#ffffff", List.of(feature(DOOR, 4,2, 4,3)));
        var start = new Point(.5, 2.12);
        var middle = new Point(4, 2.5);
        var end = new Point(7.5, 2.12);
        var planner = new WalkingRoutePlanner(scan(), Optional.of(drawing), List.of(start), end);
        assertEquals(List.of(start, middle, end), planner.route(List.of(start), end).orElseThrow().points());
        var onDoor = new Point(4, 2.12);
        assertEquals(List.of(start, onDoor), planner.route(List.of(start), onDoor).orElseThrow().points());
        var a = new Point(.5,2.5);
        var b = new Point(7.5,2.5);
        assertEquals(List.of(a,b), planner.route(List.of(a), b).orElseThrow().points());
    }

    @Test void shortDiagonalsMergeAtTheTurnUnlessTheExtendedCornerIsBlocked() {
        for (double cm : new double[]{18, 24}) {
            var grid = new SosRouteGrid(100, 100, .025, 0, 0, 0, new boolean[10000]);
            Arrays.fill(grid.free(), true);
            Point start = new Point(.1, .2), target = new Point(1.4, 1.6);
            double offset = cm / (100 * Math.sqrt(2));
            var path = List.of(start, new Point(.15, .2), new Point(1.4 - offset, .2),
                    new Point(1.4, .2 + offset), new Point(1.4, 1.55), target);
            var planner = new WalkingRoutePlanner(grid, Optional.empty(), List.of(start), target);
            var route = checkRoute(grid, start, target, planner.simplify(path));
            assertEquals(3, route.points().size());
            assertEquals(1.4, route.points().get(1).x(), 1e-8);
            assertEquals(.2, route.points().get(1).y(), 1e-8);
            grid.free()[grid.cell(new Point(1.4, .2))] = false;
            var blocked = new WalkingRoutePlanner(grid, Optional.empty(), List.of(start), target);
            var detour = checkRoute(grid, start, target, blocked.simplify(path));
            assertTrue(detour.points().size() >= 4);
        }
    }

    @Test void shortZigzagsBecomeOneSegmentWhenLineOfSightIsClear() {
        var fine = new SosRouteGrid(100, 60, .05, 0, 0, 0, new boolean[6000]);
        Arrays.fill(fine.free(), true);
        var path = List.of(new Point(.5,1), new Point(.68,1.1), new Point(1.5,1.1),
                new Point(1.57,1.17), new Point(1.67,1.17), new Point(3.5,1));
        var planner = new WalkingRoutePlanner(fine, Optional.empty(), List.of(path.getFirst()), path.getLast());
        assertEquals(List.of(path.getFirst(), path.getLast()), planner.simplify(path).points());
    }

    @Test void neverCutsAcrossTheInsideCornerOfAnLShapedCorridorOnAnOpenScan() {
        var start = new Point(.45, 5.57);
        var patient = new Point(7.72, .36);
        var hall = feature(CORRIDOR, 0, 0, 8, 0, 8, 1, 1, 1, 1, 6, 0, 6);
        var planner = new WalkingRoutePlanner(scan(), Optional.of(new Document(1, "#ffffff", List.of(hall))),
                List.of(start), patient);
        var route = checkRoute(planner.grid(), start, patient, planner.route(List.of(start), patient).orElseThrow());
        assertTrue(route.distance() > 11);
        assertEquals(.5, yAt(route, 4), .12);
        for (int i = 1; i < route.points().size(); i++) {
            var a = route.points().get(i - 1);
            var b = route.points().get(i);
            assertTrue(java.awt.geom.Line2D.ptSegDist(a.x(), a.y(), b.x(), b.y(), 1, 1) >= .30);
        }
    }

    @Test void partialDrawingKeepsTheRealExitAndATerminalOnTheRoomEdge() {
        var start = new Point(1.03, 1.21);
        var patient = new Point(7.22, 1.21);
        var drawing = new Document(1, "#ffffff", List.of(
                feature(ROOM, 0, 0, 1.03, 0, 1.03, 2, 0, 2),
                feature(CORRIDOR, 0, 5, 2, 5, 2, 6, 0, 6)));
        var grid = WalkingFloorPlan.apply(scan(), drawing, List.of(start), patient);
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
        var planner = new WalkingRoutePlanner(floor, Optional.of(drawing), List.of(start), patient);
        var grid = planner.grid();
        assertFalse(grid.walkable(new Point(9, 1))); // transverse door must not erase this wall
        var route = checkRoute(grid, start, patient, planner.route(List.of(start), patient).orElseThrow());
        assertTrue(route.points().stream().anyMatch(p -> Math.abs(p.x() - 6.5) < 1e-8 && Math.abs(p.y() - 1) < 1e-8));
    }

    @Test void doorCannotReopenAnOccupiedScanOrACrossingWall() {
        var start = new Point(1, 1);
        var patient = new Point(7, 1);
        var wall = feature(WALL, 4, 0, 4, 6);
        var door = feature(DOOR, 4, 3, 4, 4);
        var floor = scan();
        for (int y = 30; y < 40; y++) floor.free()[y * 80 + 40] = false;
        var blocked = WalkingFloorPlan.apply(floor, new Document(1, "#ffffff", List.of(wall, door)),
                List.of(start), patient);
        assertTrue(blocked.shortest(List.of(start), patient).isEmpty());
        var closed = WalkingFloorPlan.apply(scan(), new Document(1, "#ffffff", List.of(wall)),
                List.of(start), patient);
        assertTrue(closed.shortest(List.of(start), patient).isEmpty());
        var crossed = WalkingFloorPlan.apply(scan(), new Document(1, "#ffffff",
                List.of(wall, door, feature(WALL, 1, 3.5, 7, 3.5))), List.of(start), patient);
        assertFalse(crossed.walkable(new Point(4, 3.5)));
    }

    @Test void anUnrelatedRoomIsNotAShortcutAndGapsInDrawnWallsRemainUsable() {
        var start = new Point(.5, 2);
        var patient = new Point(7, 2);
        var grid = WalkingFloorPlan.apply(scan(), new Document(1, "#ffffff", List.of(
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
