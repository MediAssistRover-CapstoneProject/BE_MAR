package com.mediassistrover.backend.service;

import com.mediassistrover.backend.mapping.SosRouteGrid.Point;
import com.mediassistrover.backend.service.VoiceDirectionsService.Step;
import java.util.*;

/** Positive yaw in the map frame is counterclockwise. Turn before walking each segment. */
final class WalkingDirections {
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
}
