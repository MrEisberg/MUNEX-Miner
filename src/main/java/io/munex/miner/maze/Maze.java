package io.munex.miner.maze;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.BitSet;

/**
 * Compact flat-array 3D maze representation supporting both dense 3D JSON arrays and
 * R54 sparse {@code {"open": [[x,y,z], ...], "size": N}} wire format, plus sealed/known walls.
 */
public final class Maze {

    private final int size;
    private final int totalCells;
    private final boolean[] walls;
    private final BitSet sealed;
    private final BitSet knownWalls;
    private long mutationVersion;

    public Maze(int size, boolean[] walls) {
        this.size = size;
        this.totalCells = size * size * size;
        if (walls.length != totalCells) {
            throw new IllegalArgumentException("Expected " + totalCells + " cells, got " + walls.length);
        }
        this.walls = walls;
        this.sealed = new BitSet(totalCells);
        this.knownWalls = new BitSet(totalCells);
        this.mutationVersion = 1;
    }

    public static Maze fromWire(JsonNode node, int fallbackSize) {
        if (node == null || node.isNull()) {
            return null;
        }
        // R54 SPARSE-WIRE-1: {"open": [[x,y,z], ...], "size": N}
        if (node.isObject() && node.has("open") && node.get("open").isArray()) {
            int n = node.has("size") ? node.get("size").asInt(fallbackSize) : fallbackSize;
            if (n <= 0) return null;
            boolean[] walls = new boolean[n * n * n];
            Arrays.fill(walls, true);
            for (JsonNode cell : node.get("open")) {
                if (cell.isArray() && cell.size() == 3) {
                    int x = cell.get(0).asInt(-1);
                    int y = cell.get(1).asInt(-1);
                    int z = cell.get(2).asInt(-1);
                    if (x >= 0 && x < n && y >= 0 && y < n && z >= 0 && z < n) {
                        walls[(z * n + y) * n + x] = false;
                    }
                }
            }
            return new Maze(n, walls);
        }
        // Legacy dense 3D array: maze[z][y][x] (1/true = wall, 0/false = open)
        if (node.isArray() && !node.isEmpty()) {
            int n = node.size();
            boolean[] walls = new boolean[n * n * n];
            for (int z = 0; z < n; z++) {
                JsonNode plane = node.get(z);
                if (plane == null || !plane.isArray()) return null;
                for (int y = 0; y < n; y++) {
                    JsonNode row = plane.get(y);
                    if (row == null || !row.isArray()) return null;
                    int base = (z * n + y) * n;
                    for (int x = 0; x < n; x++) {
                        JsonNode cell = row.get(x);
                        walls[base + x] = cell.isBoolean() ? cell.booleanValue() : cell.asInt(0) != 0;
                    }
                }
            }
            return new Maze(n, walls);
        }
        return null;
    }

    public int size() { return size; }
    public int totalCells() { return totalCells; }
    public long mutationVersion() { return mutationVersion; }

    /** Compact '1' (wall) / '0' (open) flat string in (z,y,x) order for on-demand client-side visualization. */
    public String encodeWallsString() {
        char[] chars = new char[totalCells];
        for (int i = 0; i < totalCells; i++) {
            chars[i] = isOpenIndex(i) ? '0' : '1';
        }
        return new String(chars);
    }

    public boolean inBounds(int x, int y, int z) {
        return x >= 0 && x < size && y >= 0 && y < size && z >= 0 && z < size;
    }

    public boolean isOpen(int x, int y, int z) {
        if (!inBounds(x, y, z)) return false;
        int idx = (z * size + y) * size + x;
        return !walls[idx] && !sealed.get(idx) && !knownWalls.get(idx);
    }

    public boolean isOpenIndex(int idx) {
        return !walls[idx] && !sealed.get(idx) && !knownWalls.get(idx);
    }

    public void markWall(Point3 p) {
        if (p != null && inBounds(p.x(), p.y(), p.z())) {
            int idx = p.toIndex(size);
            if (!knownWalls.get(idx)) {
                knownWalls.set(idx);
                walls[idx] = true;
                mutationVersion++;
            }
        }
    }

    public void applySealed(JsonNode sealedNode) {
        if (sealedNode == null || !sealedNode.isArray()) return;
        boolean changed = false;
        for (JsonNode item : sealedNode) {
            Point3 p = Point3.fromJson(item);
            if (p != null && inBounds(p.x(), p.y(), p.z())) {
                int idx = p.toIndex(size);
                if (!sealed.get(idx)) {
                    sealed.set(idx);
                    changed = true;
                }
            }
        }
        if (changed) mutationVersion++;
    }

    public void applyOpened(JsonNode openedNode) {
        if (openedNode == null || !openedNode.isArray()) return;
        boolean changed = false;
        for (JsonNode item : openedNode) {
            Point3 p = Point3.fromJson(item);
            if (p != null && inBounds(p.x(), p.y(), p.z())) {
                int idx = p.toIndex(size);
                if (sealed.get(idx) || knownWalls.get(idx)) {
                    sealed.clear(idx);
                    knownWalls.clear(idx);
                    walls[idx] = false;
                    changed = true;
                }
            }
        }
        if (changed) mutationVersion++;
    }

    /** Copy of the base walls (flat z,y,x), without sealed/known overlays. */
    public boolean[] baseWallsSnapshot() {
        return walls.clone();
    }

    /**
     * Forgets walls learned from wall hits. Mutation closures revert every
     * epoch, so learned walls must not outlive the epoch they were hit in;
     * otherwise the local maze accumulates false walls forever.
     */
    public void clearKnownWalls() {
        if (!knownWalls.isEmpty()) {
            // markWall also sets walls[]; restore those cells to open. Cells
            // that were base walls are never in knownWalls as learned hits
            // on an already-walled cell do not change state, but a cell can
            // be both if sealed/opened churn touched it - reopening is the
            // safe direction (planner re-learns on the next hit).
            knownWalls.stream().forEach(idx -> walls[idx] = false);
            knownWalls.clear();
            mutationVersion++;
        }
    }

    /** Copies sealed-wall state from another maze of the same size. */
    public void copySealedFrom(Maze other) {
        if (other != null && other.size == size) {
            int before = sealed.cardinality();
            sealed.or(other.sealed);
            if (sealed.cardinality() != before) mutationVersion++;
        }
    }

    /** Copies wall-hit-learned walls from another maze of the same size. */
    public void copyKnownFrom(Maze other) {
        if (other != null && other.size == size) {
            other.knownWalls.stream().forEach(idx -> {
                if (idx < walls.length && !knownWalls.get(idx)) {
                    knownWalls.set(idx);
                    walls[idx] = true;
                    mutationVersion++;
                }
            });
        }
    }

    /** Forces every base wall of {@code other} closed in this maze. */
    public void copyBaseWallsFrom(Maze other) {
        if (other != null && other.size == size) {
            for (int i = 0; i < walls.length; i++) {
                if (other.walls[i] && !walls[i]) {
                    walls[i] = true;
                    mutationVersion++;
                }
            }
        }
    }

    public boolean isBaseWall(Point3 p) {
        return p != null && inBounds(p.x(), p.y(), p.z()) && walls[p.toIndex(size)];
    }

    public boolean isSealed(Point3 p) {
        return p != null && inBounds(p.x(), p.y(), p.z()) && sealed.get(p.toIndex(size));
    }

    public int knownWallCount() {
        return knownWalls.cardinality();
    }
}
