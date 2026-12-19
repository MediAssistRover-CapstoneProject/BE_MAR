package com.mediassistrover.backend.mapping;

import java.util.*;
import java.util.function.IntToDoubleFunction;

/** Eight-connected A* over verified free cells. Coordinates use the map frame in metres. */
public record SosRouteGrid(int width, int height, double resolution, double originX,
                           double originY, double yaw, boolean[] free) {
    public record Point(double x, double y) { }
    public record Route(List<Point> points, double distance) {
        static Route along(List<Point> points) {
            double metres = 0;
            for (int i = 1; i < points.size(); i++)
                metres += SosRouteGrid.distance(points.get(i - 1), points.get(i));
            return new Route(List.copyOf(points), metres);
        }
    }
    private record Visit(int cell, double cost, double estimate) { }

    Point gridPoint(Point point) {
        double dx = point.x() - originX, dy = point.y() - originY;
        return new Point((Math.cos(yaw) * dx + Math.sin(yaw) * dy) / resolution,
                (-Math.sin(yaw) * dx + Math.cos(yaw) * dy) / resolution);
    }

    public int cell(Point point) {
        Point grid = gridPoint(point);
        double x = grid.x(), y = grid.y();
        if (!(x >= 0 && x < width && y >= 0 && y < height)) return -1;
        return (int) Math.floor(y) * width + (int) Math.floor(x);
    }

    public boolean walkable(Point point) {
        int cell = cell(point);
        return cell >= 0 && free[cell];
    }

    /** Visibility on the saved map. The observed person's own cell may be occupied. */
    public boolean hasClearView(Point from, Point observed) {
        int previous = cell(from), end = cell(observed);
        if (previous < 0 || end < 0 || !free[previous] || previous == end) return false;
        int samples = Math.max(1, (int) Math.ceil(distance(from, observed) / (.25 * resolution)));
        if (samples > 10_000) return false;
        for (int sample = 1; sample <= samples; sample++) {
            double fraction = (double) sample / samples;
            int next = sample == samples ? end : cell(new Point(from.x() + fraction * (observed.x() - from.x()),
                    from.y() + fraction * (observed.y() - from.y())));
            if (next == previous) continue;
            if (next < 0 || (next != end && !free[next])) return false;
            int x = previous % width, y = previous / width, nx = next % width, ny = next / width;
            if (x != nx && y != ny && (!free[y * width + nx] || !free[ny * width + x])) return false;
            previous = next;
        }
        return true;
    }

    /** A blocking cell can be approached from the observed side without routing through it. */
    public Optional<Route> shortestToVisibleNeighbor(List<Point> origins, Point target, Point observation,
                                                     double maximumDistance) {
        return visibleNeighbor(target, observation, maximumDistance).flatMap(p -> shortest(origins, p));
    }

    Optional<Point> visibleNeighbor(Point target, Point observation, double maximumDistance) {
        int blocked = cell(target);
        if (blocked < 0 || free[blocked] || observation == null || !hasClearView(observation, target))
            return Optional.empty();
        int samples = (int) Math.ceil(distance(observation, target) / (.25 * resolution));
        int observedSide = cell(observation);
        for (int sample = 1; sample < samples; sample++) {
            double fraction = (double) sample / samples;
            int index = cell(new Point(target.x() + fraction * (observation.x() - target.x()),
                    target.y() + fraction * (observation.y() - target.y())));
            if (index != blocked) {
                observedSide = index;
                break;
            }
        }
        if (observedSide < 0 || !free[observedSide]) return Optional.empty();
        Point anchor = centre(observedSide);
        Point candidate = distance(anchor, target) <= maximumDistance && hasClearView(anchor, target) ? anchor : null;
        double bestDistance = candidate == null ? maximumDistance : distance(candidate, target);
        int radius = (int) Math.ceil(Math.min(Math.max(width, height), maximumDistance / resolution));
        int x = blocked % width, y = blocked / width;
        for (int row = Math.max(0, y - radius); row <= Math.min(height - 1, y + radius); row++) {
            for (int column = Math.max(0, x - radius); column <= Math.min(width - 1, x + radius); column++) {
                int index = row * width + column;
                if (!free[index] || index == observedSide) continue;
                Point point = centre(index);
                double offset = distance(point, target);
                if (offset > bestDistance || (candidate != null && offset == bestDistance)
                        || !hasClearView(point, target) || !hasClearView(point, anchor)) continue;
                candidate = point;
                bestDistance = offset;
            }
        }
        // Every candidate is connected to the same known-free anchor. If the chosen one cannot
        // be reached from the SOS room, choosing another nearby cell would not restore access.
        return Optional.ofNullable(candidate);
    }

    private Point centre(int cell) {
        return mapPoint((cell % width + .5) * resolution, (cell / width + .5) * resolution);
    }

    Point mapPoint(double x, double y) {
        return new Point(originX + Math.cos(yaw) * x - Math.sin(yaw) * y,
                originY + Math.sin(yaw) * x + Math.cos(yaw) * y);
    }

    private double heuristic(int cell, int destination) {
        int dx = Math.abs(cell % width - destination % width);
        int dy = Math.abs(cell / width - destination / width);
        return resolution * (Math.max(dx, dy) + (Math.sqrt(2) - 1) * Math.min(dx, dy));
    }

    /** Multi-source search selects the shortest reachable monitoring-room origin. */
    public Optional<Route> shortest(List<Point> origins, Point destination) {
        return shortest(origins, destination, cell -> 1);
    }

    /** Optional walking weights are >= 1, so the distance heuristic remains admissible. */
    Optional<Route> shortest(List<Point> origins, Point destination, IntToDoubleFunction weight) {
        if (!walkable(destination)) return Optional.empty();
        int goal = cell(destination), count = free.length;
        double[] costs = new double[count];
        Arrays.fill(costs, Double.POSITIVE_INFINITY);
        int[] previous = new int[count], source = new int[count];
        Arrays.fill(previous, -1);
        Arrays.fill(source, -1);
        var queue = new PriorityQueue<Visit>(Comparator.comparingDouble(Visit::estimate)
                .thenComparingInt(Visit::cell));
        Route sameCell = null;
        for (int i = 0; i < origins.size(); i++) {
            Point origin = origins.get(i);
            if (!walkable(origin)) continue;
            int start = cell(origin);
            if (start == goal) {
                double distance = distance(origin, destination);
                if (sameCell == null || distance < sameCell.distance())
                    sameCell = new Route(List.of(origin, destination), distance);
            }
            double cost = distance(origin, centre(start)) * weight.applyAsDouble(start);
            if (cost < costs[start]) {
                costs[start] = cost;
                source[start] = i;
                queue.add(new Visit(start, cost, cost + heuristic(start, goal)));
            }
        }
        while (!queue.isEmpty()) {
            Visit visit = queue.remove();
            int current = visit.cell();
            if (visit.cost() > costs[current]) continue;
            if (current == goal) {
                List<Point> points = new ArrayList<>();
                for (int cursor = goal; cursor >= 0; cursor = previous[cursor])
                    points.add(centre(cursor));
                Collections.reverse(points);
                points.addFirst(origins.get(source[goal]));
                points.add(destination);
                var route = Route.along(points);
                if (sameCell != null && sameCell.distance() <= route.distance()) return Optional.of(sameCell);
                return Optional.of(route);
            }
            int x = current % width, y = current / width;
            double currentWeight = weight.applyAsDouble(current);
            for (int dy = -1; dy <= 1; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if (dx == 0 && dy == 0) continue;
                    int nx = x + dx, ny = y + dy;
                    if (nx < 0 || ny < 0 || nx >= width || ny >= height) continue;
                    int next = ny * width + nx;
                    if (!free[next]) continue;
                    if (dx != 0 && dy != 0 && (!free[y * width + nx] || !free[ny * width + x])) continue;
                    double multiplier = (currentWeight + weight.applyAsDouble(next)) * .5;
                    double cost = costs[current] + resolution * Math.hypot(dx, dy) * multiplier;
                    if (cost >= costs[next]) continue;
                    costs[next] = cost;
                    previous[next] = current;
                    source[next] = source[current];
                    queue.add(new Visit(next, cost, cost + heuristic(next, goal)));
                }
            }
        }
        return Optional.ofNullable(sameCell);
    }

    private static double distance(Point a, Point b) {
        return Math.hypot(a.x() - b.x(), a.y() - b.y());
    }
}
