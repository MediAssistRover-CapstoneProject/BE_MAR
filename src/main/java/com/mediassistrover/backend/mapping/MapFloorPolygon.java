package com.mediassistrover.backend.mapping;

import com.mediassistrover.backend.mapping.SosRouteGrid.Point;
import java.awt.Shape;
import java.awt.geom.Path2D;
import java.util.Arrays;
import java.util.List;

final class MapFloorPolygon {
    private MapFloorPolygon() {}

    /** Mask the interior and every cell intersecting an edge, including thin barriers. */
    static void exclude(SosRouteGrid grid, List<Point> vertices) {
        var path = new Path2D.Double();
        for (var vertex : vertices) {
            var p = grid.gridPoint(vertex);
            if (path.getCurrentPoint() == null) path.moveTo(p.x(), p.y());
            else path.lineTo(p.x(), p.y());
        }
        path.closePath();
        excludeCells(grid, path);
    }

    /** Coordinates in grid cells, including fractional cells. */
    static void excludeCells(SosRouteGrid grid, Shape path) {
        var bounds = path.getBounds2D();
        int x0 = Math.max(0, (int) Math.floor(bounds.getMinX()));
        int y0 = Math.max(0, (int) Math.floor(bounds.getMinY()));
        for (int y = y0; y < Math.min(grid.height(), bounds.getMaxY()); y++) {
            for (int x = x0; x < Math.min(grid.width(), bounds.getMaxX()); x++) {
                if (path.intersects(x, y, 1, 1)) grid.free()[y * grid.width() + x] = false;
            }
        }
    }

    static boolean fits(SosRouteGrid grid, List<Point> vertices) {
        if (vertices.size() < 3 || vertices.size() > 256 || !vertices.stream().allMatch(grid::walkable)) return false;
        List<Point> points = vertices.stream().map(grid::gridPoint).toList();
        int firstRow = grid.height(), lastRow = 0;
        for (int i = 0; i < points.size(); i++) {
            Point p = points.get(i), q = points.get((i + 1) % points.size());
            if (!freeEdge(grid, p, q)) return false;
            firstRow = Math.min(firstRow, (int) p.y());
            lastRow = Math.max(lastRow, (int) p.y());
        }
        // After checking the edges, check cell centres between pairs of crossings.
        // This catches obstacles completely enclosed by a concave or convex zone.
        double[] cuts = new double[points.size()];
        for (int row = firstRow; row <= lastRow; row++) {
            double y = row + 0.5;
            int count = 0;
            for (int i = 0; i < points.size(); i++) {
                Point a = points.get(i), b = points.get((i + 1) % points.size());
                if ((a.y() > y) != (b.y() > y)) cuts[count++] = xAt(a, b, y);
            }
            Arrays.sort(cuts, 0, count);
            for (int i = 0; i < count; i += 2) {
                int first = (int) Math.ceil(cuts[i] - 0.5), last = (int) Math.floor(cuts[i + 1] - 0.5);
                if (!freeSpan(grid, row, first, last)) return false;
            }
        }
        return true;
    }

    private static boolean freeEdge(SosRouteGrid grid, Point start, Point end) {
        Point a = start.y() <= end.y() ? start : end, b = start.y() <= end.y() ? end : start;
        for (int row = (int) a.y(); row <= (int) b.y(); row++) {
            double x1 = xAt(a, b, Math.max(row, a.y()));
            double x2 = a.y() == b.y() ? b.x() : xAt(a, b, Math.min(row + 1, b.y()));
            if (!freeSpan(grid, row, (int) Math.floor(Math.min(x1, x2)), (int) Math.floor(Math.max(x1, x2)))) return false;
        }
        return true;
    }

    private static double xAt(Point a, Point b, double y) {
        if (y == a.y()) return a.x();
        if (y == b.y()) return b.x();
        return a.x() + (b.x() - a.x()) * ((y - a.y()) / (b.y() - a.y()));
    }

    private static boolean freeSpan(SosRouteGrid grid, int row, int first, int last) {
        int offset = row * grid.width();
        for (int col = first; col <= last; col++) {
            if (!grid.free()[offset + col]) return false;
        }
        return true;
    }
}
