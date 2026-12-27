package io.munex.miner.maze;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 3D integer coordinate in the Munex maze plus direction constants matching the node's tie-break order.
 */
public record Point3(int x, int y, int z) implements Comparable<Point3> {

    public static final String[] DIR_NAMES = {"east", "west", "north", "south", "up", "down"};
    public static final int[][] DIR_OFFSETS = {
            {1, 0, 0}, {-1, 0, 0},
            {0, 1, 0}, {0, -1, 0},
            {0, 0, 1}, {0, 0, -1}
    };

    public int toIndex(int size) {
        return (z * size + y) * size + x;
    }

    public static Point3 fromIndex(int idx, int size) {
        int sq = size * size;
        int z = idx / sq;
        int rem = idx - z * sq;
        int y = rem / size;
        int x = rem - y * size;
        return new Point3(x, y, z);
    }

    public static Point3 fromJson(JsonNode node) {
        if (node == null || !node.isArray() || node.size() != 3) {
            return null;
        }
        return new Point3(node.get(0).asInt(), node.get(1).asInt(), node.get(2).asInt());
    }

    public int manhattan(Point3 other) {
        return Math.abs(x - other.x) + Math.abs(y - other.y) + Math.abs(z - other.z);
    }

    public static int dirIndex(Point3 from, Point3 to) {
        int dx = to.x - from.x;
        int dy = to.y - from.y;
        int dz = to.z - from.z;
        for (int i = 0; i < DIR_OFFSETS.length; i++) {
            if (DIR_OFFSETS[i][0] == dx && DIR_OFFSETS[i][1] == dy && DIR_OFFSETS[i][2] == dz) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public int compareTo(Point3 o) {
        int c = Integer.compare(x, o.x);
        if (c != 0) return c;
        c = Integer.compare(y, o.y);
        if (c != 0) return c;
        return Integer.compare(z, o.z);
    }

    @Override
    public String toString() {
        return "(" + x + "," + y + "," + z + ")";
    }
}
