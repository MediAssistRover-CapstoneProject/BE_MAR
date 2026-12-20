package com.mediassistrover.backend.service;

import com.mediassistrover.backend.mapping.SosRouteGrid;
import com.mediassistrover.backend.mapping.SosRouteGrid.Point;
import com.mediassistrover.backend.service.VoiceDirectionsService.Step;

import java.awt.geom.Line2D;
import java.util.ArrayList;
import java.util.List;

/** Group spoken instructions only. The display keeps every original corner and door centre. */
final class WalkingDirections {
    private static final int MAIN_TURN_DEGREES = 35;
    private static final double MAX_DEVIATION_M = .20;
    private static final double INITIAL_TOLERANCE_M = .15;

    private WalkingDirections() {}

    static List<Step> steps(List<Point> corners, double yaw, SosRouteGrid grid) {
        List<Step> steps = new ArrayList<>();
        int start = 0;
        double heading = yaw, firstBearing = yaw;
        long distanceCm = 0;
        String direction = "STRAIGHT";
        for (int i = 1; i < corners.size(); i++) {
            Point a = corners.get(i - 1), b = corners.get(i);
            double dx = b.x() - a.x(), dy = b.y() - a.y();
            long cm = Math.round(Math.hypot(dx, dy) * 100);
            if (cm == 0) continue;
            double bearing = Math.atan2(dy, dx);
            long turn = turnDegrees(heading, bearing);
            // Check the local bend and the accumulated change along a gradual curve.
            boolean initialStraight = steps.isEmpty() && direction.equals("STRAIGHT");
            boolean combine = distanceCm > 0 && Math.abs(turn) < MAIN_TURN_DEGREES
                    && Math.abs(turnDegrees(firstBearing, bearing)) < MAIN_TURN_DEGREES
                    && canCombine(corners, start, i, grid)
                    && (!initialStraight || straightAhead(grid, corners.get(start), b, yaw, distanceCm + cm,
                            INITIAL_TOLERANCE_M + MAX_DEVIATION_M));
            if (!combine) {
                if (distanceCm > 0) steps.add(new Step(direction, distanceCm));
                boolean aligned = steps.isEmpty() && Math.abs(turn) < MAIN_TURN_DEGREES
                        && straightAhead(grid, a, b, yaw, cm, INITIAL_TOLERANCE_M);
                direction = aligned ? "STRAIGHT" : direction(turn);
                start = i - 1;
                firstBearing = bearing;
                distanceCm = 0;
            }
            // Keep the exact sum of the original rounded distances, never the chord length.
            distanceCm += cm;
            heading = bearing;
        }
        if (distanceCm > 0) steps.add(new Step(direction, distanceCm));
        return List.copyOf(steps);
    }

    private static long turnDegrees(double from, double to) {
        double angle = Math.toDegrees(Math.atan2(Math.sin(to - from), Math.cos(to - from)));
        return Math.round(Math.abs(angle)) * (angle < 0 ? -1 : 1);
    }

    private static String direction(long turn) {
        if (Math.abs(turn) >= 175) return "UTURN";
        if (turn == 0) return "STRAIGHT";
        return turn > 0 ? "LEFT" : "RIGHT";
    }

    // The first "straight" is relative to the robot, not the chord between two corners.
    private static boolean straightAhead(SosRouteGrid grid, Point a, Point b, double yaw, long cm, double tolerance) {
        double metres = cm / 100.0;
        Point ahead = new Point(a.x() + metres * Math.cos(yaw), a.y() + metres * Math.sin(yaw));
        return Math.hypot(ahead.x() - b.x(), ahead.y() - b.y()) <= tolerance
                && clear(grid, a, ahead);
    }

    private static boolean clear(SosRouteGrid grid, Point a, Point b) {
        return grid.walkable(a) && grid.walkable(b)
                && (grid.cell(a) == grid.cell(b) || grid.hasClearView(a, b));
    }

    private static boolean canCombine(List<Point> corners, int start, int end, SosRouteGrid grid) {
        Point a = corners.get(start), b = corners.get(end);
        // A single instruction must not suggest walking across a wall or a keep-out cell.
        if (!clear(grid, a, b)) return false;
        for (int i = start + 1; i < end; i++) {
            Point p = corners.get(i);
            if (Line2D.ptSegDist(a.x(), a.y(), b.x(), b.y(), p.x(), p.y()) > MAX_DEVIATION_M)
                return false;
        }
        return true;
    }
}
