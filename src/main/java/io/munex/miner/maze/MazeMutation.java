package io.munex.miner.maze;

import io.munex.miner.crypto.MinerKey;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HexFormat;

/**
 * MUTATION-13800 frozen epoch maze: exact Java port of the node's
 * {@code _mut_frozen_maze} (node.py / node.rs). From activation the host
 * validates moves against a deterministic mutated copy of the base maze,
 * frozen for {@link #EPOCH_MOVES} accepted moves
 * (epoch = movenonce / EPOCH_MOVES). The miner's z level at epoch start
 * (protected_z) never mutates; every other level toggles by a seeded
 * xorshift64* stream keyed by maze seed, a recent block hash (entropy),
 * epoch, growthcount and protected_z, so the miner rebuilds the exact
 * frozen maze from the attested mut_* fields in node acks/state.
 *
 * <p>Formula (shared with node, do not change without a new activation):
 * seed64 = u64be(keccak("MCXMUTV1" + seed + entropy_hash + epoch u64be +
 * growthcount u64be + protected_z u32be)[:8]), xorshift64* stream,
 * rand_ppm = out % 1_000_000, cells iterated z,y,x skipping
 * protected_z/start/goal with no draw for skipped cells; a wall cell with
 * rand &lt; {@link #P_OPEN_PPM} opens, an open cell with
 * rand &lt; {@link #P_CLOSE_PPM} closes if locally articulation-safe;
 * all closures revert if start-&gt;goal becomes unreachable.
 */
public final class MazeMutation {

    public static final int EPOCH_MOVES = 16;
    public static final int P_OPEN_PPM = 20_000;
    public static final int P_CLOSE_PPM = 36_000;

    private static final HexFormat HEX = HexFormat.of();
    private static final int[][] DIRS = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};

    private MazeMutation() {}

    /** Attested epoch state from the node's mut_* fields. */
    public record EpochState(long epoch, long entropyHeight, String entropyHash,
                             int protectedZ, Point3 startPos) {}

    /**
     * Builds the frozen maze for one epoch from the base maze walls.
     *
     * @param baseWalls flat (z,y,x) base-maze walls, length size^3; not modified
     * @param seedHex   maze seed hex (64 chars, optional 0x); invalid -&gt; zeros, as node
     * @param state     attested epoch state
     * @param growthCount maze growthcount bound into the stream key
     * @return a new Maze holding the frozen walls
     */
    public static Maze frozenMaze(boolean[] baseWalls, int size, String seedHex,
                                  EpochState state, long growthCount) {
        boolean[] walls = baseWalls.clone();
        int goalIdx = walls.length - 1;
        Point3 start = state.startPos();
        int startIdx = (start != null && inBounds(start.x(), start.y(), start.z(), size))
                ? start.toIndex(size) : -1;

        byte[] seed = hex32(seedHex);
        byte[] entropy = hex32(state.entropyHash());
        byte[] key = new byte[8 + 32 + 32 + 8 + 8 + 4];
        System.arraycopy("MCXMUTV1".getBytes(StandardCharsets.US_ASCII), 0, key, 0, 8);
        System.arraycopy(seed, 0, key, 8, 32);
        System.arraycopy(entropy, 0, key, 40, 32);
        putU64be(key, 72, state.epoch());
        putU64be(key, 80, growthCount);
        putU32be(key, 88, state.protectedZ());
        byte[] digest = MinerKey.keccak256(key);
        long rng = 0;
        for (int i = 0; i < 8; i++) {
            rng = (rng << 8) | (digest[i] & 0xFFL);
        }
        if (rng == 0) {
            rng = 0x9e3779b97f4a7c15L;
        }

        int[] closures = new int[walls.length];
        int closureCount = 0;
        for (int z = 0; z < size; z++) {
            if (z == state.protectedZ()) {
                continue;
            }
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) {
                    int idx = (z * size + y) * size + x;
                    if (idx == startIdx || idx == goalIdx) {
                        continue;
                    }
                    rng ^= rng >>> 12;
                    rng ^= rng << 25;
                    rng ^= rng >>> 27;
                    long randPpm = Long.remainderUnsigned(rng * 2685821657736338717L, 1_000_000L);
                    if (walls[idx]) {
                        if (randPpm < P_OPEN_PPM) {
                            walls[idx] = false;
                        }
                    } else if (randPpm < P_CLOSE_PPM && localKeepsConnected(walls, size, x, y, z)) {
                        walls[idx] = true;
                        closures[closureCount++] = idx;
                    }
                }
            }
        }
        if (closureCount > 0 && !bfsReachable(walls, size, startIdx, goalIdx)) {
            for (int i = 0; i < closureCount; i++) {
                walls[closures[i]] = false;
            }
        }
        return new Maze(size, walls);
    }

    /** True iff the open neighbours of (x,y,z) stay connected within 2 steps avoiding it. */
    private static boolean localKeepsConnected(boolean[] walls, int size, int x, int y, int z) {
        int[] nbrs = new int[6];
        int nCount = 0;
        for (int[] d : DIRS) {
            int nx = x + d[0], ny = y + d[1], nz = z + d[2];
            if (inBounds(nx, ny, nz, size) && !walls[(nz * size + ny) * size + nx]) {
                nbrs[nCount++] = (nz * size + ny) * size + nx;
            }
        }
        if (nCount <= 1) {
            return true;
        }
        boolean[] seen = new boolean[walls.length];
        ArrayDeque<int[]> queue = new ArrayDeque<>();
        seen[nbrs[0]] = true;
        queue.add(new int[]{nbrs[0], 0});
        int selfIdx = (z * size + y) * size + x;
        while (!queue.isEmpty()) {
            int[] cur = queue.poll();
            int idx = cur[0], dist = cur[1];
            if (dist >= 2) {
                continue;
            }
            int cx = idx % size, cy = (idx / size) % size, cz = idx / (size * size);
            for (int[] d : DIRS) {
                int nx = cx + d[0], ny = cy + d[1], nz = cz + d[2];
                if (!inBounds(nx, ny, nz, size)) {
                    continue;
                }
                int nIdx = (nz * size + ny) * size + nx;
                if (nIdx == selfIdx || seen[nIdx] || walls[nIdx]) {
                    continue;
                }
                seen[nIdx] = true;
                queue.add(new int[]{nIdx, dist + 1});
            }
        }
        for (int i = 0; i < nCount; i++) {
            if (!seen[nbrs[i]]) {
                return false;
            }
        }
        return true;
    }

    private static boolean bfsReachable(boolean[] walls, int size, int startIdx, int goalIdx) {
        // Stale epoch state (ghost shrink) can carry a start pos from a
        // larger maze; treat as unreachable so closures revert instead of
        // crashing the session (matches node.rs inb(start) check).
        if (startIdx < 0 || startIdx >= walls.length || goalIdx < 0 || goalIdx >= walls.length) {
            return false;
        }
        if (startIdx == goalIdx) {
            return true;
        }
        boolean[] seen = new boolean[walls.length];
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        seen[startIdx] = true;
        queue.add(startIdx);
        while (!queue.isEmpty()) {
            int idx = queue.poll();
            int cx = idx % size, cy = (idx / size) % size, cz = idx / (size * size);
            for (int[] d : DIRS) {
                int nx = cx + d[0], ny = cy + d[1], nz = cz + d[2];
                if (!inBounds(nx, ny, nz, size)) {
                    continue;
                }
                int nIdx = (nz * size + ny) * size + nx;
                if (nIdx == goalIdx) {
                    return true;
                }
                if (!seen[nIdx] && !walls[nIdx]) {
                    seen[nIdx] = true;
                    queue.add(nIdx);
                }
            }
        }
        return false;
    }

    private static boolean inBounds(int x, int y, int z, int size) {
        return x >= 0 && x < size && y >= 0 && y < size && z >= 0 && z < size;
    }

    /** Normalize a 32-byte hex string (optional 0x); invalid -&gt; zeros, matching node. */
    private static byte[] hex32(String value) {
        if (value != null) {
            String h = value.strip().toLowerCase();
            if (h.startsWith("0x")) {
                h = h.substring(2);
            }
            if (h.length() == 64) {
                try {
                    return HEX.parseHex(h);
                } catch (IllegalArgumentException ignored) {
                    // fall through to zeros
                }
            }
        }
        return new byte[32];
    }

    private static void putU64be(byte[] buf, int off, long v) {
        for (int i = 7; i >= 0; i--) {
            buf[off + i] = (byte) v;
            v >>>= 8;
        }
    }

    private static void putU32be(byte[] buf, int off, int v) {
        for (int i = 3; i >= 0; i--) {
            buf[off + i] = (byte) v;
            v >>>= 8;
        }
    }
}
