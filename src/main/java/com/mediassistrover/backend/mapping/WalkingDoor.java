package com.mediassistrover.backend.mapping;

import com.mediassistrover.backend.dto.facility.MapPresentationContracts.Document;
import com.mediassistrover.backend.dto.facility.MapPresentationContracts.FeatureType;
import com.mediassistrover.backend.mapping.SosRouteGrid.Point;

import java.awt.geom.Line2D;
import java.util.ArrayList;
import java.util.List;

/** Crossing hints only. Inferred openings must never cut holes in a wall or the scan. */
record WalkingDoor(Point a, Point b) {
    static List<WalkingDoor> thresholds(SosRouteGrid grid, Document plan) {
        var doors = new ArrayList<WalkingDoor>();
        var walls = new ArrayList<Line2D.Double>();
        var edges = new ArrayList<Line2D.Double>();
        var tips = new ArrayList<Tip>();
        for (var feature : plan.features()) {
            var type = feature.type();
            if (type != FeatureType.WALL && type != FeatureType.ROOM && type != FeatureType.DOOR) continue;
            var points = feature.points();
            if (type == FeatureType.DOOR) {
                // An optional third point describes the swing.
                var p = points.get(0);
                var q = points.get(1);
                doors.add(new WalkingDoor(grid.mapPoint(p.x(), p.y()), grid.mapPoint(q.x(), q.y())));
                continue;
            }
            int count = type == FeatureType.ROOM ? points.size() : points.size() - 1;
            for (int i = 0; i < count; i++) {
                var p = points.get(i);
                var q = points.get((i + 1) % points.size());
                if (p.equals(q)) continue;
                var segment = new Line2D.Double(p.x(), p.y(), q.x(), q.y());
                if (type == FeatureType.ROOM) edges.add(segment);
                else {
                    walls.add(segment);
                    if (i == 0) tips.add(new Tip(segment, p.x(), p.y(), p.x() - q.x(), p.y() - q.y()));
                    if (i == count - 1) tips.add(new Tip(segment, q.x(), q.y(), q.x() - p.x(), q.y() - p.y()));
                }
            }
        }
        // Room outlines and walls can be a cell apart. Use local metres throughout,
        // then transform exactly like a drawn door, independent of display rotation.
        double tolerance = Math.min(.05, Math.max(.01, 1.5 * grid.resolution()));
        for (var tip : tips) {
            if (walls.stream().anyMatch(w -> w != tip.wall && w.ptSegDist(tip.x, tip.y) <= tolerance)) continue;
            Point end = tip.opposite(walls, edges, tolerance);
            if (end == null) continue;
            var door = new WalkingDoor(grid.mapPoint(tip.x, tip.y), grid.mapPoint(end.x(), end.y()));
            if (doors.stream().noneMatch(d -> d.overlaps(door, tolerance))) doors.add(door);
        }
        return doors;
    }

    private record Tip(Line2D.Double wall, double x, double y, double dx, double dy) {
        Point opposite(List<Line2D.Double> walls, List<Line2D.Double> edges, double tolerance) {
            Point end = firstWall(walls, dx, dy, tolerance, edges.isEmpty());
            if (edges.isEmpty()) return end;
            // Both jambs must lie on the same room side. A gap between two rooms
            // is a corridor, even when walls on either side happen to line up.
            for (var edge : edges) {
                if (edge.ptSegDist(x, y) > tolerance) continue;
                if (end != null && edge.ptSegDist(end.x(), end.y()) <= tolerance) return end;
                // An angled entrance can occupy a whole side between two corners.
                boolean atStart = Math.hypot(x - edge.x1, y - edge.y1) <= tolerance;
                if (!atStart && Math.hypot(x - edge.x2, y - edge.y2) > tolerance) continue;
                double ex = (atStart ? edge.x2 : edge.x1) - x;
                double ey = (atStart ? edge.y2 : edge.y1) - y;
                if (ex * dx + ey * dy <= 0) continue;
                Point other = firstWall(walls, ex, ey, tolerance, false);
                if (other != null && edge.ptSegDist(other.x(), other.y()) <= tolerance) return other;
            }
            return null;
        }

        // Project wall ends along and across the opening. Without a room outline
        // only two opposed, aligned wall segments can establish a threshold.
        private Point firstWall(List<Line2D.Double> walls, double vx, double vy, double tol, boolean alignedOnly) {
            double length = Math.hypot(vx, vy);
            double ux = vx / length, uy = vy / length;
            double nearest = Double.POSITIVE_INFINITY;
            Point jamb = null;
            for (var w : walls) {
                if (w == wall) continue;
                double u = (w.x1 - x) * ux + (w.y1 - y) * uy;
                double v = (w.x2 - x) * ux + (w.y2 - y) * uy;
                if (Math.max(u, v) <= 0 || Math.min(u, v) >= nearest) continue;
                double h = ux * (w.y1 - y) - uy * (w.x1 - x);
                double k = ux * (w.y2 - y) - uy * (w.x2 - x);
                if (Math.abs(h) <= tol && Math.abs(k) <= tol) {
                    nearest = Math.min(u, v);
                    jamb = u < v ? new Point(w.x1, w.y1) : new Point(w.x2, w.y2);
                } else {
                    // A side wall may meet the opening partway along the wall or at its tip.
                    double t;
                    if (h * k <= 0) t = u + (v - u) * h / (h - k);
                    else if (Math.abs(h) <= tol) t = u;
                    else if (Math.abs(k) <= tol) t = v;
                    else continue;
                    if (t <= 0 || t >= nearest) continue;
                    nearest = t;
                    jamb = alignedOnly ? null : new Point(x + ux * t, y + uy * t);
                }
            }
            return jamb;
        }
    }

    private boolean overlaps(WalkingDoor other, double tolerance) {
        var mid = other.middle();
        return Line2D.ptSegDist(a.x(), a.y(), b.x(), b.y(), mid.x(), mid.y()) <= tolerance
                || Line2D.ptSegDist(other.a.x(), other.a.y(), other.b.x(), other.b.y(),
                        middle().x(), middle().y()) <= tolerance;
    }

    private int side(Point p) {
        double cross = (b.x() - a.x()) * (p.y() - a.y()) - (b.y() - a.y()) * (p.x() - a.x());
        return Math.abs(cross) < 1e-9 ? 0 : cross < 0 ? -1 : 1;
    }

    boolean crosses(List<Point> path, int i) {
        Point from = path.get(i - 1), to = path.get(i);
        int before = side(from);
        if (before == 0 || !Line2D.linesIntersect(from.x(), from.y(), to.x(), to.y(),
                a.x(), a.y(), b.x(), b.y())) return false;
        // Touching a threshold, or finishing on it, is not a traversal.
        while (i < path.size() && side(path.get(i)) == 0) i++;
        return i < path.size() && side(path.get(i)) != before;
    }

    Point middle() {
        return new Point((a.x() + b.x()) / 2, (a.y() + b.y()) / 2);
    }
}
