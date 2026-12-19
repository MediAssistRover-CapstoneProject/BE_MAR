package com.mediassistrover.backend.mapping;

import com.mediassistrover.backend.dto.facility.MapPresentationContracts.Document;
import com.mediassistrover.backend.mapping.SosRouteGrid.Point;
import com.mediassistrover.backend.mapping.SosRouteGrid.Route;

import java.awt.geom.Line2D;
import java.util.*;

/** One walking surface per request, shared by the candidate searches and the final polyline. */
public final class WalkingRoutePlanner {
    private static final double OPEN_CLEARANCE_M = 1.50;
    private static final double COST_OFFSET_M = .20;
    private static final double MAX_DEVIATION_M = .30;
    private static final double SHORT_STEP_M = .30;

    private final SosRouteGrid grid;
    private final List<WalkingDoor> doors;
    private final float[] clearance;

    public WalkingRoutePlanner(SosRouteGrid scan, Optional<Document> plan, List<Point> starts, Point destination) {
        grid = plan.map(p -> WalkingFloorPlan.apply(scan, p, starts, destination)).orElse(scan);
        doors = plan.map(p -> WalkingDoor.thresholds(grid, p)).orElse(List.of());
        clearance = distances(grid);
    }

    public SosRouteGrid grid() { return grid; }

    public Optional<Route> route(List<Point> starts, Point destination) {
        return grid.shortest(starts, destination, this::weight).map(r -> simplify(r.points()));
    }

    public Optional<Route> routeToVisibleNeighbor(List<Point> starts, Point target, Point observation, double range) {
        return grid.visibleNeighbor(target, observation, range).flatMap(p -> route(starts, p));
    }

    // Two chamfer passes approximate distance to the nearest wall, obstacle or map edge in cells.
    // The field is computed after masking the scan. No radius is removed from a narrow passage.
    private static float[] distances(SosRouteGrid grid) {
        int width = grid.width(), height = grid.height();
        float[] d = new float[grid.free().length];
        float diagonal = (float) Math.sqrt(2);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int i = y * width + x;
                if (!grid.free()[i]) continue;
                if (x == 0 || y == 0 || x + 1 == width || y + 1 == height) {
                    d[i] = 1;
                    continue;
                }
                d[i] = Math.min(1 + Math.min(d[i - 1], d[i - width]),
                        diagonal + Math.min(d[i - width - 1], d[i - width + 1]));
            }
        }
        for (int y = height - 2; y > 0; y--) {
            for (int x = width - 2; x > 0; x--) {
                int i = y * width + x;
                d[i] = Math.min(d[i], Math.min(1 + Math.min(d[i + 1], d[i + width]),
                        diagonal + Math.min(d[i + width - 1], d[i + width + 1])));
            }
        }
        return d;
    }

    // Inverse clearance favours the middle of narrow and wide halls alike. The
    // offset bounds the cost even for a one-cell door. Open space costs one per metre.
    private double weight(int cell) {
        double metres = clearance[cell] * grid.resolution();
        double penalty = Math.max(0, 1 / (metres + COST_OFFSET_M) - 1 / (OPEN_CLEARANCE_M + COST_OFFSET_M));
        // The quadratic term discourages clipping the inside of a bend.
        return 1 + penalty + .25 * penalty * penalty;
    }

    /** Anchor crossed thresholds before reducing the path, keeping the actual start and end. */
    Route simplify(List<Point> raw) {
        if (raw.size() <= 2) return Route.along(raw);
        // A* connects exact coordinates via their cell centres. These short stubs
        // can cross a threshold twice when the endpoint lies right on the door.
        var path = new ArrayList<>(raw);
        if (grid.cell(path.getFirst()) == grid.cell(path.get(1)) && clear(path.getFirst(), path.get(2)))
            path.remove(1);
        int last = path.size() - 1;
        if (last > 1 && grid.cell(path.getLast()) == grid.cell(path.get(last - 1))
                && clear(path.get(last - 2), path.getLast())) path.remove(last - 1);
        var result = new ArrayList<Point>();
        var anchors = new HashSet<Point>();
        var leg = new ArrayList<Point>();
        leg.add(path.getFirst());
        result.add(path.getFirst());
        for (int i = 1; i < path.size(); i++) {
            Point a = path.get(i - 1), b = path.get(i);
            for (var door : doors) {
                if (!door.crosses(path, i)) continue;
                Point middle = door.middle();
                // A partially blocked threshold must retain its reachable opening.
                if (!clear(a, middle) || !clear(middle, b)) continue;
                anchors.add(middle);
                leg.add(middle);
                appendLeg(leg, result);
                leg.clear();
                leg.add(middle);
                break;
            }
            leg.add(b);
        }
        appendLeg(leg, result);
        return Route.along(mergeShortTurns(result, anchors));
    }

    // Reduce grid stair-steps. A shortcut must both stay on free cells and track the
    // high-clearance path more closely near walls than in a large open room.
    private void appendLeg(List<Point> path, List<Point> result) {
        // Give the line room to approach a snapped midpoint instead of retaining
        // the old off-centre crossing immediately before and after the door.
        int end = path.size() - 1;
        double entry = 2 * distance(path.getFirst(), path.get(1));
        double exit = 2 * distance(path.getLast(), path.get(end - 1));
        var pending = new ArrayDeque<Integer>();
        pending.push(end);
        int first = 0;
        while (!pending.isEmpty()) {
            int last = pending.pop();
            Point a = path.get(first), b = path.get(last);
            int split = (first + last) / 2;
            double worst = 0;
            for (int i = first + 1; i < last; i++) {
                Point p = path.get(i);
                if ((first == 0 && distance(a, p) < entry) || (last == end && distance(b, p) < exit))
                    continue;
                double gap = clearance[grid.cell(p)] * grid.resolution();
                double tolerance = Math.max(grid.resolution(), Math.min(MAX_DEVIATION_M, gap / 4));
                double error = Line2D.ptSegDist(a.x(), a.y(), b.x(), b.y(), p.x(), p.y()) / tolerance;
                if (error > worst) {
                    split = i;
                    worst = error;
                }
            }
            if (last > first + 1 && (worst > 1 || !clear(a, b))) {
                pending.push(last);
                pending.push(split);
            } else {
                appendPoint(result, b, path.getFirst());
                first = last;
            }
        }
    }

    // Merge tiny grid kinks within a leg. A door anchor can only be dropped if
    // the replacement line still passes exactly through the midpoint.
    private void appendPoint(List<Point> result, Point point, Point anchor) {
        Point corner = result.getLast();
        if (corner.equals(point)) return;
        if (result.size() >= 2) {
            Point prev = result.get(result.size() - 2);
            double tolerance = 1e-8;
            if (!corner.equals(anchor) && Math.min(distance(prev, corner), distance(corner, point)) <= SHORT_STEP_M)
                tolerance = Math.min(grid.resolution(), .05);
            if (Line2D.ptSegDist(prev.x(), prev.y(), point.x(), point.y(), corner.x(), corner.y()) < tolerance
                    && clear(prev, point)) result.removeLast();
        }
        result.add(point);
    }

    // Replace a short diagonal B-C by one turn at the intersection of A-B and C-D.
    // The replacement legs still have to pass through every anchored door.
    private List<Point> mergeShortTurns(List<Point> points, Set<Point> anchors) {
        if (points.size() < 4) return points;
        var merged = new ArrayList<Point>();
        merged.add(points.getFirst());
        for (int i = 1; i < points.size() - 1; i++) {
            Point b = points.get(i), c = points.get(i + 1);
            Point turn = i + 2 < points.size()
                    ? joinedTurn(merged.getLast(), b, c, points.get(i + 2), anchors) : null;
            merged.add(turn == null ? b : turn);
            if (turn != null) i++;
        }
        merged.add(points.getLast());
        return merged;
    }

    private Point joinedTurn(Point a, Point b, Point c, Point d, Set<Point> anchors) {
        boolean doorB = anchors.contains(b), doorC = anchors.contains(c);
        double span = distance(b, c);
        if (span > SHORT_STEP_M && !(doorB && distance(a, b) <= SHORT_STEP_M)
                && !(doorC && distance(c, d) <= SHORT_STEP_M)) return null;
        double ux = b.x() - a.x(), uy = b.y() - a.y();
        double vx = d.x() - c.x(), vy = d.y() - c.y();
        double det = ux * vy - uy * vx;
        if (Math.abs(det) < 1e-10) return null;
        double dx = c.x() - b.x(), dy = c.y() - b.y();
        double t = (dx * vy - dy * vx) / det;
        double s = (ux * dy - uy * dx) / det;
        // Usually both rays extend. A small correction on the approach to a
        // doorway may shorten the other leg, but cannot cut off its threshold.
        if (t <= -1 || s <= -1 || (t <= 0 && s <= 0)) return null;
        if (t < 0 && (!doorC || doorB)) return null;
        if (s < 0 && (!doorB || doorC)) return null;
        Point turn = new Point(b.x() + t * ux, b.y() + t * uy);
        double limit = Math.clamp(span, SHORT_STEP_M, 2 * SHORT_STEP_M);
        if (distance(b, turn) > limit || distance(c, turn) > limit
                || distance(b, turn) + distance(c, turn) > span + SHORT_STEP_M
                || distance(a, turn) < SHORT_STEP_M || distance(turn, d) < SHORT_STEP_M
                || !clear(a, turn) || !clear(turn, d)) return null;
        if (t < 0 && cutsOffDoor(turn, b, anchors) || s < 0 && cutsOffDoor(turn, c, anchors)) return null;
        // Avoid exchanging an easy-to-follow bend for a turn against a wall.
        double minimum = .75 * Math.min(clearance[grid.cell(b)], clearance[grid.cell(c)]);
        if (!keepsClearance(b, turn, minimum) || !keepsClearance(c, turn, minimum)) return null;
        return turn;
    }

    // A previous join can leave an earlier midpoint inside a straight segment.
    private static boolean cutsOffDoor(Point turn, Point end, Set<Point> anchors) {
        return anchors.stream().anyMatch(p ->
                Line2D.ptSegDist(turn.x(), turn.y(), end.x(), end.y(), p.x(), p.y()) < 1e-7);
    }

    private boolean keepsClearance(Point a, Point b, double minimum) {
        int steps = (int) Math.ceil(2 * distance(a, b) / grid.resolution());
        for (int i = 1; i <= steps; i++) {
            double t = (double) i / steps;
            int cell = grid.cell(new Point(a.x() + t * (b.x() - a.x()), a.y() + t * (b.y() - a.y())));
            if (cell < 0 || clearance[cell] < minimum) return false;
        }
        return true;
    }

    private static double distance(Point a, Point b) {
        return Math.hypot(b.x() - a.x(), b.y() - a.y());
    }

    private boolean clear(Point a, Point b) {
        return grid.walkable(a) && grid.walkable(b)
                && (grid.cell(a) == grid.cell(b) || grid.hasClearView(a, b));
    }
}
