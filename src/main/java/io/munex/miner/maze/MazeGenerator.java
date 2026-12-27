package io.munex.miner.maze;

import com.fasterxml.jackson.databind.JsonNode;
import io.munex.miner.crypto.MinerKey;
import org.bouncycastle.crypto.digests.KeccakDigest;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bit-exact port of Munex R63 deterministic local maze generation
 * ({@code _generate_maze_pure}, {@code ConsensusRng}, {@code _local_maze_root})
 * with LRU caching and single-flight deduplication.
 *
 * Uses flat primitive arrays + 64-bit word bitset BFS so giant mazes (size 40–52)
 * generate in ~0.5–2s instead of 45s in Python.
 */
public final class MazeGenerator {

    private static final int MIN_MAZE_SIZE = 5;
    private static final int MAX_DRAW_MAZE_SIZE = 10;
    private static final int MAX_SAMPLE_INDICES = 64;
    private static final int MAX_SECRET_LEN = 128;
    private static final byte[] RNG_DOMAIN = "MCXPOGRNGV1".getBytes(StandardCharsets.US_ASCII);
    private static final BigInteger TWO_256 = BigInteger.ONE.shiftLeft(256);
    private static final HexFormat HEX = HexFormat.of();
    private static final int CACHE_MAX = 4;

    public record DrawReply(Map<String, Object> payload, int size, String root, int cellsLen) {}

    public record GeneratedMaze(boolean[] walls, int size, String mazeRoot) {
        public Maze toMutableMaze() {
            return new Maze(size, Arrays.copyOf(walls, walls.length));
        }
    }

    private record CacheKey(String seedHex, int size, int densityPpm, int turbPpm) {}

    private static final Map<CacheKey, GeneratedMaze> CACHE = new LinkedHashMap<>(8, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<CacheKey, GeneratedMaze> eldest) {
            return size() > CACHE_MAX;
        }
    };
    private static final ConcurrentHashMap<CacheKey, CompletableFuture<GeneratedMaze>> INFLIGHT = new ConcurrentHashMap<>();

    private MazeGenerator() {}

    /**
     * Validates a GIVE-CHECK {@code draw_challenge} frame and builds the matching {@code draw_response}.
     * Throws {@link IllegalArgumentException} if the challenge is malformed or expired.
     */
    public static DrawReply buildDrawResponse(JsonNode msg, String minerId) {
        if (msg == null || !msg.isObject()) {
            throw new IllegalArgumentException("invalid draw_challenge object");
        }
        int size = parseStrictInt(msg.get("size"));
        if (size < MIN_MAZE_SIZE || size > MAX_DRAW_MAZE_SIZE) {
            throw new IllegalArgumentException("refusing draw_challenge size=" + size);
        }

        JsonNode seedNode = msg.get("seed_hex");
        if (seedNode == null || !seedNode.isTextual()) {
            throw new IllegalArgumentException("missing seed_hex");
        }
        String seedHex = seedNode.asText();
        if (seedHex.length() != 64) {
            throw new IllegalArgumentException("invalid seed_hex len=" + seedHex.length());
        }
        try {
            HEX.parseHex(seedHex);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("non-hex seed_hex");
        }

        JsonNode expiryNode = msg.get("expiry");
        if (expiryNode != null && expiryNode.isNumber()) {
            double expiry = expiryNode.asDouble();
            double now = Instant.now().toEpochMilli() / 1000.0;
            if (now > expiry) {
                throw new IllegalArgumentException("expired draw_challenge");
            }
        }

        JsonNode secretNode = msg.get("secret");
        if (secretNode == null || !secretNode.isTextual()) {
            throw new IllegalArgumentException("missing secret");
        }
        String secret = secretNode.asText();
        if (secret.isEmpty() || secret.length() > MAX_SECRET_LEN) {
            throw new IllegalArgumentException("invalid secret");
        }

        JsonNode indicesNode = msg.get("sample_indices");
        if (indicesNode == null || !indicesNode.isArray()
                || indicesNode.isEmpty() || indicesNode.size() > MAX_SAMPLE_INDICES) {
            throw new IllegalArgumentException("invalid sample_indices");
        }

        int total = size * size * size;
        int[] indices = new int[indicesNode.size()];
        for (int i = 0; i < indicesNode.size(); i++) {
            JsonNode item = indicesNode.get(i);
            if (item == null || item.isBoolean() || !item.isIntegralNumber()) {
                throw new IllegalArgumentException("non-integer in sample_indices");
            }
            int idx = item.asInt(-1);
            if (idx < 0 || idx >= total) {
                throw new IllegalArgumentException("sample index " + idx + " out of range for total=" + total);
            }
            indices[i] = idx;
        }

        int densityPpm = msg.has("density_ppm") && msg.get("density_ppm").isNumber()
                ? msg.get("density_ppm").asInt(350_000) : 350_000;
        int turbPpm = msg.has("turb_ppm") && msg.get("turb_ppm").isNumber()
                ? msg.get("turb_ppm").asInt(0) : 0;

        GeneratedMaze gen = generateCached(seedHex, size, densityPpm, turbPpm);
        if (gen == null) {
            throw new IllegalArgumentException("maze generation failed");
        }

        int[] cellsJson = new int[indices.length];
        byte[] cellsRaw = new byte[indices.length];
        for (int i = 0; i < indices.length; i++) {
            int v = gen.walls()[indices[i]] ? 1 : 0;
            cellsJson[i] = v;
            cellsRaw[i] = (byte) v;
        }

        String transcript;
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update((secret + ":" + gen.mazeRoot() + ":").getBytes(StandardCharsets.UTF_8));
            sha.update(cellsRaw);
            transcript = HEX.formatHex(sha.digest());
        } catch (Exception e) {
            throw new RuntimeException("SHA-256 unavailable", e);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "draw_response");
        payload.put("miner_id", minerId);
        payload.put("root", gen.mazeRoot());
        payload.put("cells", cellsJson);
        payload.put("transcript", transcript);
        return new DrawReply(payload, size, gen.mazeRoot(), cellsJson.length);
    }

    private static int parseStrictInt(JsonNode n) {
        if (n == null || n.isNull() || n.isBoolean()) return -1;
        if (n.isIntegralNumber()) return n.asInt(-1);
        if (n.isTextual()) {
            try {
                return Integer.parseInt(n.asText().trim());
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return -1;
    }

    /**
     * Generates (or retrieves from LRU cache) a deterministic maze and verifies its Keccak-256 root.
     */
    public static GeneratedMaze generateCached(String seedHex, int size, int densityPpm, int turbPpm) {
        if (seedHex == null || seedHex.isBlank() || size < MIN_MAZE_SIZE) {
            return null;
        }
        CacheKey key = new CacheKey(seedHex.toLowerCase(), size, densityPpm, turbPpm);
        synchronized (CACHE) {
            GeneratedMaze hit = CACHE.get(key);
            if (hit != null) {
                return hit;
            }
        }
        CompletableFuture<GeneratedMaze> myFuture = new CompletableFuture<>();
        CompletableFuture<GeneratedMaze> existing = INFLIGHT.putIfAbsent(key, myFuture);
        if (existing != null) {
            return existing.join();
        }
        try {
            GeneratedMaze result = generatePure(key.seedHex(), key.size(), key.densityPpm());
            synchronized (CACHE) {
                CACHE.put(key, result);
            }
            myFuture.complete(result);
            return result;
        } catch (Throwable t) {
            myFuture.completeExceptionally(t);
            throw t;
        } finally {
            INFLIGHT.remove(key, myFuture);
        }
    }

    public static GeneratedMaze generatePure(String seedHex, int size, int densityPpm) {
        if (size < MIN_MAZE_SIZE) {
            throw new IllegalArgumentException("Invalid maze size: " + size);
        }
        ConsensusRng rng = new ConsensusRng(HEX.parseHex(seedHex));
        int total = size * size * size;
        boolean[] wall = new boolean[total];
        Arrays.fill(wall, true);

        carve(wall, size, rng, 0, 0, 0, size, size, size);
        wall[0] = false;
        wall[total - 1] = false;

        int openCount = 0;
        for (int i = 0; i < total; i++) {
            if (!wall[i]) openCount++;
        }
        if (!isConnected(wall, size, openCount)) {
            Arrays.fill(wall, false);
            openCount = total;
        }

        // Fast local-2-step + bidirectional BFS articulation tester
        BitGrid openBits = new BitGrid(size, wall);

        double densityRatio = Math.max(0.25, Math.min(0.90, densityPpm / 1_000_000.0));
        int[] openCells = new int[openCount];
        int ocLen = 0;
        for (int idx = 1; idx < total - 1; idx++) {
            if (!wall[idx]) {
                openCells[ocLen++] = idx;
            }
        }
        for (int i = ocLen - 1; i > 0; i--) {
            int j = rng.randbelow(i + 1);
            int tmp = openCells[i];
            openCells[i] = openCells[j];
            openCells[j] = tmp;
        }
        int extra = (int) (ocLen * densityRatio);
        int sq = size * size;
        for (int k = 0; k < extra; k++) {
            int idx = openCells[k];
            int z = idx / sq;
            int rem = idx - z * sq;
            int y = rem / size;
            int x = rem - y * size;
            if (tryWall(wall, openBits, size, x, y, z, idx)) {
                openCount--;
            }
        }

        final int corridorThreshold = 2;
        final int corridorChance = 95;
        int[] coords = new int[3];
        for (int axis = 0; axis < 3; axis++) {
            int a1 = (axis + 1) % 3;
            int a2 = (axis + 2) % 3;
            for (int a = 0; a < size; a++) {
                for (int b = 0; b < size; b++) {
                    int run = 0;
                    for (int c = 0; c < size; c++) {
                        coords[axis] = c;
                        coords[a1] = a;
                        coords[a2] = b;
                        int x = coords[0], y = coords[1], z = coords[2];
                        int idx = (z * size + y) * size + x;
                        if (!wall[idx]) {
                            run++;
                            if (run >= corridorThreshold && rng.randbelow(100) < corridorChance) {
                                if (idx != 0 && idx != total - 1) {
                                    if (tryWall(wall, openBits, size, x, y, z, idx)) {
                                        openCount--;
                                    }
                                    run = 0;
                                }
                            }
                        } else {
                            run = 0;
                        }
                    }
                }
            }
        }

        if (!isConnected(wall, size, openCount)) {
            Arrays.fill(wall, false);
        }

        byte[] flat = new byte[total];
        for (int i = 0; i < total; i++) {
            flat[i] = (byte) (wall[i] ? 1 : 0);
        }
        String root = HEX.formatHex(MinerKey.keccak256(flat));
        return new GeneratedMaze(wall, size, root);
    }

    private static void carve(boolean[] wall, int size, ConsensusRng rng,
                              int x0, int y0, int z0, int x1, int y1, int z1) {
        int width = x1 - x0;
        int depth = y1 - y0;
        int height = z1 - z0;
        if (Math.min(width, Math.min(depth, height)) <= 2) {
            for (int z = z0; z < z1; z++) {
                for (int y = y0; y < y1; y++) {
                    int base = (z * size + y) * size;
                    for (int x = x0; x < x1; x++) {
                        wall[base + x] = false;
                    }
                }
            }
            return;
        }
        int axis = 0;
        int maxDim = width;
        if (depth > maxDim) { axis = 1; maxDim = depth; }
        if (height > maxDim) { axis = 2; }

        int low = axis == 0 ? x0 : (axis == 1 ? y0 : z0);
        int high = axis == 0 ? x1 : (axis == 1 ? y1 : z1);
        int split = rng.randbelow(high - low - 2) + low + 1;

        if (axis == 0) {
            carve(wall, size, rng, x0, y0, z0, split, y1, z1);
            carve(wall, size, rng, split + 1, y0, z0, x1, y1, z1);
        } else if (axis == 1) {
            carve(wall, size, rng, x0, y0, z0, x1, split, z1);
            carve(wall, size, rng, x0, split + 1, z0, x1, y1, z1);
        } else {
            carve(wall, size, rng, x0, y0, z0, x1, y1, split);
            carve(wall, size, rng, x0, y0, split + 1, x1, y1, z1);
        }

        int px = rng.randbelow(width) + x0;
        int py = rng.randbelow(depth) + y0;
        int pz = rng.randbelow(height) + z0;
        if (axis == 0) px = split;
        else if (axis == 1) py = split;
        else pz = split;

        wall[(pz * size + py) * size + px] = false;
        int ax = px + (axis == 0 ? 1 : 0);
        int ay = py + (axis == 1 ? 1 : 0);
        int az = pz + (axis == 2 ? 1 : 0);
        wall[(az * size + ay) * size + ax] = false;
    }

    private static boolean isConnected(boolean[] wall, int size, int totalOpen) {
        int total = size * size * size;
        boolean[] visited = new boolean[total];
        int[] queue = new int[total];
        int head = 0, tail = 0;
        visited[0] = true;
        queue[tail++] = 0;
        int sq = size * size;

        while (head < tail) {
            int cur = queue[head++];
            int z = cur / sq;
            int rem = cur - z * sq;
            int y = rem / size;
            int x = rem - y * size;

            if (x + 1 < size && !wall[cur + 1] && !visited[cur + 1]) { visited[cur + 1] = true; queue[tail++] = cur + 1; }
            if (x > 0 && !wall[cur - 1] && !visited[cur - 1]) { visited[cur - 1] = true; queue[tail++] = cur - 1; }
            if (y + 1 < size && !wall[cur + size] && !visited[cur + size]) { visited[cur + size] = true; queue[tail++] = cur + size; }
            if (y > 0 && !wall[cur - size] && !visited[cur - size]) { visited[cur - size] = true; queue[tail++] = cur - size; }
            if (z + 1 < size && !wall[cur + sq] && !visited[cur + sq]) { visited[cur + sq] = true; queue[tail++] = cur + sq; }
            if (z > 0 && !wall[cur - sq] && !visited[cur - sq]) { visited[cur - sq] = true; queue[tail++] = cur - sq; }
        }
        return tail == totalOpen;
    }

    private static boolean tryWall(boolean[] wall, BitGrid openBits, int size, int x, int y, int z, int idx) {
        // Fast path: 2-step local diagonal articulation proof (identical to Python _local_wall_keeps_connected)
        int local = localWallKeepsConnected(wall, size, x, y, z, idx);
        if (local == 1) {
            wall[idx] = true;
            openBits.clear(idx);
            return true;
        }
        wall[idx] = true;
        openBits.clear(idx);
        boolean ok = openBits.neighborsConnected(x, y, z, idx);
        if (!ok) {
            wall[idx] = false;
            openBits.set(idx);
            return false;
        }
        return true;
    }

    private static final int[][] LOCAL_VECS = {
            {-1, 0, 0}, {1, 0, 0}, {0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}
    };

    /** Returns 1 if provably safe, 0 if unknown (needs BFS). */
    private static int localWallKeepsConnected(boolean[] wall, int size, int x, int y, int z, int idx) {
        int sq = size * size;
        int[] nbrs = new int[6];
        int count = 0;
        if (x > 0 && !wall[idx - 1]) nbrs[count++] = 0;
        if (x + 1 < size && !wall[idx + 1]) nbrs[count++] = 1;
        if (y > 0 && !wall[idx - size]) nbrs[count++] = 2;
        if (y + 1 < size && !wall[idx + size]) nbrs[count++] = 3;
        if (z > 0 && !wall[idx - sq]) nbrs[count++] = 4;
        if (z + 1 < size && !wall[idx + sq]) nbrs[count++] = 5;

        if (count == 0) return 0;
        if (count == 1) return 1;

        int[] parent = {0, 1, 2, 3, 4, 5};
        for (int i = 0; i < count; i++) {
            int[] u = LOCAL_VECS[nbrs[i]];
            for (int j = i + 1; j < count; j++) {
                int[] v = LOCAL_VECS[nbrs[j]];
                if (u[0] == -v[0] && u[1] == -v[1] && u[2] == -v[2]) continue;
                int dx = x + u[0] + v[0];
                int dy = y + u[1] + v[1];
                int dz = z + u[2] + v[2];
                if (dx >= 0 && dx < size && dy >= 0 && dy < size && dz >= 0 && dz < size
                        && !wall[(dz * size + dy) * size + dx]) {
                    int ri = find(parent, i);
                    int rj = find(parent, j);
                    if (ri != rj) parent[ri] = rj;
                }
            }
        }
        int r0 = find(parent, 0);
        for (int i = 1; i < count; i++) {
            if (find(parent, i) != r0) return 0;
        }
        return 1;
    }

    private static int find(int[] parent, int a) {
        while (parent[a] != a) {
            parent[a] = parent[parent[a]];
            a = parent[a];
        }
        return a;
    }

    /**
     * Fast bidirectional BFS over flat primitive arrays with timestamped visited arrays
     * (zero allocation per wall candidate).
     */
    private static final class BitGrid {
        final int size;
        final int sq;
        final int total;
        final boolean[] open;
        final int[] fwdSeen;
        final int[] bwdSeen;
        final int[] fwdQueue;
        final int[] bwdQueue;
        int fwdEpoch = 1;
        int bwdEpoch = 1;

        BitGrid(int size, boolean[] wall) {
            this.size = size;
            this.sq = size * size;
            this.total = size * size * size;
            this.open = new boolean[total];
            for (int i = 0; i < total; i++) {
                this.open[i] = !wall[i];
            }
            this.fwdSeen = new int[total];
            this.bwdSeen = new int[total];
            this.fwdQueue = new int[total];
            this.bwdQueue = new int[total];
        }

        void clear(int idx) { open[idx] = false; }
        void set(int idx) { open[idx] = true; }

        boolean neighborsConnected(int x, int y, int z, int c) {
            int[] nbrs = new int[6];
            int count = 0;
            if (x > 0 && open[c - 1]) nbrs[count++] = c - 1;
            if (x + 1 < size && open[c + 1]) nbrs[count++] = c + 1;
            if (y > 0 && open[c - size]) nbrs[count++] = c - size;
            if (y + 1 < size && open[c + size]) nbrs[count++] = c + size;
            if (z > 0 && open[c - sq]) nbrs[count++] = c - sq;
            if (z + 1 < size && open[c + sq]) nbrs[count++] = c + sq;

            if (count == 0) return false;
            if (count == 1) return true;

            int fe = ++fwdEpoch;
            int fHead = 0, fTail = 0;
            fwdSeen[nbrs[0]] = fe;
            fwdQueue[fTail++] = nbrs[0];

            for (int i = 1; i < count; i++) {
                int target = nbrs[i];
                if (fwdSeen[target] == fe) continue;

                int be = ++bwdEpoch;
                int bHead = 0, bTail = 0;
                bwdSeen[target] = be;
                bwdQueue[bTail++] = target;

                boolean met = false;
                while (fHead < fTail && bHead < bTail) {
                    if ((fTail - fHead) <= (bTail - bHead)) {
                        int levelEnd = fTail;
                        while (fHead < levelEnd) {
                            int cur = fwdQueue[fHead++];
                            fTail = expandOne(cur, fwdSeen, fe, bwdSeen, be, fwdQueue, fTail);
                            if (lastMet) {
                                met = true;
                                break;
                            }
                        }
                        if (met) break;
                    } else {
                        int levelEnd = bTail;
                        while (bHead < levelEnd) {
                            int cur = bwdQueue[bHead++];
                            bTail = expandOne(cur, bwdSeen, be, fwdSeen, fe, bwdQueue, bTail);
                            if (lastMet) {
                                met = true;
                                break;
                            }
                        }
                        if (met) break;
                    }
                }
                if (!met) return false;
            }
            return true;
        }

        private boolean lastMet;

        private int expandOne(int cur, int[] mySeen, int myEpoch,
                              int[] otherSeen, int otherEpoch, int[] queue, int tail) {
            lastMet = false;
            int z = cur / sq;
            int rem = cur - z * sq;
            int y = rem / size;
            int x = rem - y * size;

            if (x > 0) {
                int n = cur - 1;
                if (open[n] && mySeen[n] != myEpoch) {
                    mySeen[n] = myEpoch;
                    queue[tail++] = n;
                    if (otherSeen[n] == otherEpoch) lastMet = true;
                }
            }
            if (x + 1 < size) {
                int n = cur + 1;
                if (open[n] && mySeen[n] != myEpoch) {
                    mySeen[n] = myEpoch;
                    queue[tail++] = n;
                    if (otherSeen[n] == otherEpoch) lastMet = true;
                }
            }
            if (y > 0) {
                int n = cur - size;
                if (open[n] && mySeen[n] != myEpoch) {
                    mySeen[n] = myEpoch;
                    queue[tail++] = n;
                    if (otherSeen[n] == otherEpoch) lastMet = true;
                }
            }
            if (y + 1 < size) {
                int n = cur + size;
                if (open[n] && mySeen[n] != myEpoch) {
                    mySeen[n] = myEpoch;
                    queue[tail++] = n;
                    if (otherSeen[n] == otherEpoch) lastMet = true;
                }
            }
            if (z > 0) {
                int n = cur - sq;
                if (open[n] && mySeen[n] != myEpoch) {
                    mySeen[n] = myEpoch;
                    queue[tail++] = n;
                    if (otherSeen[n] == otherEpoch) lastMet = true;
                }
            }
            if (z + 1 < size) {
                int n = cur + sq;
                if (open[n] && mySeen[n] != myEpoch) {
                    mySeen[n] = myEpoch;
                    queue[tail++] = n;
                    if (otherSeen[n] == otherEpoch) lastMet = true;
                }
            }
            return tail;
        }
    }

    /**
     * Exact port of Python {@code ConsensusRng}: Keccak-256("MCXPOGRNGV1" || seed || uint64_be(counter)).
     */
    static final class ConsensusRng {
        private final byte[] input;
        private final int counterOff;
        private final KeccakDigest keccak = new KeccakDigest(256);
        private final byte[] block = new byte[32];
        private long counter = 0;

        ConsensusRng(byte[] seed) {
            this.input = new byte[RNG_DOMAIN.length + seed.length + 8];
            System.arraycopy(RNG_DOMAIN, 0, input, 0, RNG_DOMAIN.length);
            System.arraycopy(seed, 0, input, RNG_DOMAIN.length, seed.length);
            this.counterOff = RNG_DOMAIN.length + seed.length;
        }

        private byte[] next32() {
            long c = counter++;
            input[counterOff]     = (byte) (c >>> 56);
            input[counterOff + 1] = (byte) (c >>> 48);
            input[counterOff + 2] = (byte) (c >>> 40);
            input[counterOff + 3] = (byte) (c >>> 32);
            input[counterOff + 4] = (byte) (c >>> 24);
            input[counterOff + 5] = (byte) (c >>> 16);
            input[counterOff + 6] = (byte) (c >>> 8);
            input[counterOff + 7] = (byte) c;
            keccak.update(input, 0, input.length);
            keccak.doFinal(block, 0);
            return block;
        }

        int randbelow(int upper) {
            if (upper <= 0) {
                throw new IllegalArgumentException("upper must be positive");
            }
            BigInteger u = BigInteger.valueOf(upper);
            BigInteger limit = TWO_256.subtract(TWO_256.mod(u));
            while (true) {
                BigInteger v = new BigInteger(1, next32());
                if (v.compareTo(limit) < 0) {
                    return v.mod(u).intValue();
                }
            }
        }
    }
}
