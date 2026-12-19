package com.mediassistrover.backend.mapping;

import com.mediassistrover.backend.dto.facility.MapPresentationContracts.Document;
import com.mediassistrover.backend.dto.facility.MapPresentationContracts.Feature;
import com.mediassistrover.backend.dto.facility.MapPresentationContracts.FeatureType;
import com.mediassistrover.backend.mapping.SosRouteGrid.Point;
import com.mediassistrover.backend.mapping.SosRouteGrid.Route;

import java.awt.BasicStroke;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.util.*;

/** A private walking surface for a single fall. All restrictions are additive to the verified scan. */
public final class FallWalkingMap {
    private FallWalkingMap() {}

    private record Gap(double start, double end) {}

    /** Drop grid stair-steps only when the entire replacement segment is still walkable. */
    public static Route simplify(SosRouteGrid grid, Route route) {
        var path = route.points();
        var result = new ArrayList<Point>();
        result.add(path.getFirst());
        double distance = 0;
        int last = path.size() - 1;
        for (int i = 0; i < last;) {
            Point start = path.get(i);
            int next = i + 1;
            // Grow the lookahead geometrically so a long clear corridor is linear work.
            int limit = Math.min(last, i + 2);
            while (next < limit && clear(grid, start, path.get(limit))) {
                next = limit;
                limit = Math.min(last, i + 2 * (limit - i));
            }
            while (next + 1 < limit) {
                int mid = (next + limit) / 2;
                if (clear(grid, start, path.get(mid))) next = mid;
                else limit = mid;
            }
            Point end = path.get(next);
            distance += Math.hypot(end.x() - start.x(), end.y() - start.y());
            result.add(end);
            i = next;
        }
        return new Route(List.copyOf(result), distance);
    }

    private static boolean clear(SosRouteGrid grid, Point a, Point b) {
        return grid.walkable(a) && grid.walkable(b)
                && (grid.cell(a) == grid.cell(b) || grid.hasClearView(a, b));
    }

    public static SosRouteGrid apply(SosRouteGrid scan, Document plan, List<Point> origins, Point patient) {
        var grid = new SosRouteGrid(scan.width(), scan.height(), scan.resolution(), scan.originX(),
                scan.originY(), scan.yaw(), scan.free().clone());
        var doors = plan.features().stream().filter(f -> f.type() == FeatureType.DOOR).toList();
        var halls = new BitSet();
        var terminalRooms = new BitSet();
        var terminals = new ArrayList<Integer>();
        for (Point origin : origins) if (scan.walkable(origin)) terminals.add(scan.cell(origin));
        int goal = scan.cell(patient);
        if (goal >= 0) terminals.add(goal);

        // Feature coordinates are already local metres, y up. The editor rotation is display-only.
        for (var feature : plan.features()) {
            switch (feature.type()) {
                case WALL -> barrier(grid, feature, doors, false);
                case CORRIDOR -> fill(halls, grid, polygon(feature, grid.resolution()));
                case ROOM -> {
                    var area = polygon(feature, grid.resolution());
                    // An endpoint can sit precisely on a room edge. Do not mask its cell as
                    // an unrelated room just because the polygon's far edge is half-open.
                    boolean terminal = terminals.stream()
                            .anyMatch(cell -> area.intersects(cell % grid.width(), cell / grid.width(), 1, 1));
                    if (terminal) fill(terminalRooms, grid, area);
                    // Legacy room outlines without thresholds are labels. Use the actual wall
                    // openings and scan for entry/exit, and avoid cutting through unrelated rooms.
                    if (hasDoor(feature, doors)) barrier(grid, feature, doors, true);
                    else if (!terminal) MapFloorPolygon.excludeCells(grid, area);
                }
                default -> { }
            }
        }
        if (!halls.isEmpty()) {
            halls.or(terminalRooms);
            // Only use a corridor network as a floor boundary when it covers both ends.
            // Some published drawings annotate just one wing of a larger scan.
            if (goal >= 0 && halls.get(goal) && origins.stream().filter(grid::walkable)
                    .anyMatch(p -> halls.get(grid.cell(p)))) {
                for (int cell = 0; cell < grid.free().length; cell++)
                    if (!halls.get(cell)) grid.free()[cell] = false;
            }
        }
        return grid;
    }

    private static Path2D polygon(Feature feature, double resolution) {
        var area = new Path2D.Double();
        var points = feature.points();
        area.moveTo(points.getFirst().x() / resolution, points.getFirst().y() / resolution);
        for (int i = 1; i < points.size(); i++)
            area.lineTo(points.get(i).x() / resolution, points.get(i).y() / resolution);
        area.closePath();
        return area;
    }

    private static void fill(BitSet cells, SosRouteGrid grid, Path2D area) {
        var bounds = area.getBounds();
        int right = Math.min(grid.width(), bounds.x + bounds.width);
        int top = Math.min(grid.height(), bounds.y + bounds.height);
        for (int y = Math.max(0, bounds.y); y < top; y++)
            for (int x = Math.max(0, bounds.x); x < right; x++)
                if (area.contains(x + .5, y + .5)) cells.set(y * grid.width() + x);
    }

    private static boolean hasDoor(Feature room, List<Feature> doors) {
        for (int i = 0; i < room.points().size(); i++)
            if (!openings(room, i, doors).isEmpty()) return true;
        return false;
    }

    private static List<Gap> openings(Feature feature, int index, List<Feature> doors) {
        var a = feature.points().get(index);
        var b = feature.points().get((index + 1) % feature.points().size());
        double dx = b.x() - a.x(), dy = b.y() - a.y(), length2 = dx * dx + dy * dy;
        if (length2 == 0 || doors.isEmpty()) return List.of();
        double length = Math.sqrt(length2);
        double tolerance = Math.max(1., length) * 1e-8;
        var gaps = new ArrayList<Gap>();
        for (var door : doors) {
            // Hinge and closed jamb define the threshold. The optional third point is the swing.
            var p = door.points().get(0);
            var q = door.points().get(1);
            if (Math.abs(dx * (p.y() - a.y()) - dy * (p.x() - a.x())) > tolerance * length
                    || Math.abs(dx * (q.y() - a.y()) - dy * (q.x() - a.x())) > tolerance * length) continue;
            double u = ((p.x() - a.x()) * dx + (p.y() - a.y()) * dy) / length2;
            double v = ((q.x() - a.x()) * dx + (q.y() - a.y()) * dy) / length2;
            double start = Math.max(0, Math.min(u, v)), end = Math.min(1, Math.max(u, v));
            if ((end - start) * length > tolerance) gaps.add(new Gap(start, end));
        }
        gaps.sort(Comparator.comparingDouble(Gap::start));
        return gaps;
    }

    private static void barrier(SosRouteGrid grid, Feature feature, List<Feature> doors, boolean closed) {
        var points = feature.points();
        double scale = 1 / grid.resolution();
        var stroke = new BasicStroke((float) (feature.lineWidthM() * scale), BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER);
        for (int i = 0; i < (closed ? points.size() : points.size() - 1); i++) {
            var a = points.get(i);
            var b = points.get((i + 1) % points.size());
            double x = a.x() * scale, y = a.y() * scale;
            double dx = (b.x() - a.x()) * scale, dy = (b.y() - a.y()) * scale;
            if (dx == 0 && dy == 0) continue;
            var gaps = openings(feature, i, doors);
            double from = 0;
            for (int j = 0; j <= gaps.size(); j++) {
                double to = j < gaps.size() ? gaps.get(j).start() : 1;
                if (to > from) {
                    var part = new Line2D.Double(x + dx * from, y + dy * from, x + dx * to, y + dy * to);
                    MapFloorPolygon.excludeCells(grid, stroke.createStrokedShape(part));
                }
                if (j < gaps.size()) from = Math.max(from, gaps.get(j).end());
            }
        }
    }
}
