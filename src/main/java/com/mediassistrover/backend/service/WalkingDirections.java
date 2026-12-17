package com.mediassistrover.backend.service;

import com.mediassistrover.backend.mapping.SosRouteGrid;
import com.mediassistrover.backend.mapping.SosRouteGrid.Point;
import com.mediassistrover.backend.service.VoiceDirectionsService.Step;
import java.awt.geom.Line2D;
import java.util.*;

/** Positive yaw in the map frame is counterclockwise. Turn before walking each segment. */
final class WalkingDirections {
    private static final double SHORT_SEGMENT_M = 0.30;

    private WalkingDirections() {}

    static List<Step> steps(List<Point> corners, double heading) {
        List<Step> steps = new ArrayList<>();
        for (int i = 1; i < corners.size(); i++) {
            Point a = corners.get(i - 1), b = corners.get(i);
            double dx = b.x() - a.x(), dy = b.y() - a.y();
            long cm = Math.round(Math.hypot(dx, dy) * 100);
            if (cm == 0) continue;
            double bearing = Math.atan2(dy, dx);
            double delta = bearing - heading;
            double turn = Math.toDegrees(Math.atan2(Math.sin(delta), Math.cos(delta)));
            long angle = Math.round(Math.abs(turn));
            // Small real bends that survived the visibility check may skirt a wall.
            // Only tolerate initial heading noise, never merge across those bends.
            boolean straight = angle == 0 || steps.isEmpty() && angle < 10 && cm * Math.sin(Math.abs(delta)) < 15;
            String direction = straight ? "STRAIGHT" : angle >= 175 ? "UTURN" : turn > 0 ? "LEFT" : "RIGHT";
            steps.add(new Step(direction, cm));
            heading = bearing;
        }
        return List.copyOf(steps);
    }

    // Keep the same corners for the display and speech. A shortcut must be clear on the walking grid.
    static List<Point> simplify(SosRouteGrid grid, List<Point> path) {
        var result = new ArrayList<Point>();
        var pending = new ArrayDeque<Integer>();
        pending.push(path.size() - 1);
        result.add(path.getFirst());
        int first = 0;
        while (!pending.isEmpty()) {
            int last = pending.pop();
            Point a = path.get(first), b = path.get(last);
            int split = (first + last) / 2;
            double error = 0;
            for (int i = first + 1; i < last; i++) {
                Point p = path.get(i);
                double deviation = Line2D.ptSegDist(a.x(), a.y(), b.x(), b.y(), p.x(), p.y());
                if (deviation > error) {
                    split = i;
                    error = deviation;
                }
            }
            if (last > first + 1 && (error > Math.max(grid.resolution(), SHORT_SEGMENT_M)
                    || !clear(grid, a, b))) {
                pending.push(last);
                pending.push(split);
            } else {
                // A split around one blocked cell can leave a tiny segment on either side.
                while (result.size() >= 2) {
                    Point prev = result.get(result.size() - 2), corner = result.getLast();
                    if (distance(prev, corner) > SHORT_SEGMENT_M && distance(corner, b) > SHORT_SEGMENT_M) break;
                    if (!clear(grid, prev, b)) break;
                    result.removeLast();
                }
                if (!b.equals(result.getLast())) result.add(b);
                first = last;
            }
        }
        return result;
    }

    private static boolean clear(SosRouteGrid grid, Point a, Point b) {
        return grid.walkable(a) && grid.walkable(b)
                && (grid.cell(a) == grid.cell(b) || grid.hasClearView(a, b));
    }

    private static double distance(Point a, Point b) {
        return Math.hypot(a.x() - b.x(), a.y() - b.y());
    }
}
