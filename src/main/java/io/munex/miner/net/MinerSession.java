package io.munex.miner.net;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.munex.miner.crypto.CanonicalJson;
import io.munex.miner.crypto.MinerKey;
import io.munex.miner.crypto.PoWSolver;
import io.munex.miner.maze.Maze;
import io.munex.miner.maze.MazeGenerator;
import io.munex.miner.maze.MazeMutation;
import io.munex.miner.maze.Point3;
import io.munex.miner.maze.SmartPlanner;
import io.munex.miner.util.AnsiLog;
import io.munex.miner.web.DashboardServer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single WebSocket mining session implementing the full Munex PoG MOVEV1 wire protocol:
 * registration, memory challenge, R63 local maze gen, sparse/dense mazes, exact-ghost lookahead,
 * adaptive pacing, wall-hit PoW, block signing, and periodic telemetry.
 */
public final class MinerSession {

    private static final String MOVE_DOMAIN = "MCXPOGMOVEV1";
    private static final String MOVE_DOMAIN_V2 = "MCXPOGMOVEV2";
    private static final Set<String> EXCLUDED_BLOCK_FIELDS = Set.of("hash", "signature", "pqc_signature", "finalized");
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true))
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final HexFormat HEX = HexFormat.of();

    public record Options(
            int chainId,
            int powThreads,
            double targetRps,
            boolean localGenEnabled,
            boolean quietMoves
    ) {}

    private final String nodeUrl;
    private final MinerKey key;      // identity key (wallet + register signature)
    private final MinerKey mazeKey;  // distinct per-worker maze/move/block signing key
    private final Options options;
    private final DashboardServer dashboard;
    private final String shortTag;

    private final AdaptivePacer pacer;
    private final SmartPlanner planner = new SmartPlanner();
    private final BlockingQueue<String> incoming = new LinkedBlockingQueue<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Object sendLock = new Object();

    private WebSocket ws;
    private long sessionStartMs;
    private boolean registered;

    // Live maze state
    private Maze maze;
    private String mazeRoot;
    private int size;
    private long growthCount;
    private long moveNonce;
    private Point3 current;
    private Point3 goal;
    private Point3 ghost;
    private Point3 pendingPos;
    private String lastDir = "?";
    private String lastMethod = "";
    private boolean busy;
    private boolean awaitingSync;
    private long lastMoveAtMs;
    private long lastSyncAtMs;
    private int rejectsInRow;

    // MUTATION-13800 frozen epoch maze state (attested via mut_* fields)
    private String seedHex;
    private MazeMutation.EpochState mutState;
    private Maze frozenMaze;
    private String frozenKey;
    private long knownWallsEpoch = -1;
    private String untrustedFrozenKey;

    // Stats
    private int accepted;
    private int attempts;
    private int wallsSolved;
    private int goalsReached;
    private int blocksSigned;
    private long balanceSubs;
    private double difficulty;
    private String blockId = "?";
    private final Deque<long[]> mEvents = new ArrayDeque<>();
    private long mStartedMs;

    private double lastPaceSec;

    public MinerSession(String nodeUrl, MinerKey key, MinerKey mazeKey, Options options, DashboardServer dashboard) {
        this.nodeUrl = nodeUrl;
        this.key = key;
        this.mazeKey = mazeKey != null ? mazeKey : key;
        this.options = options;
        this.dashboard = dashboard;
        this.pacer = new AdaptivePacer(options.targetRps());
        String id = key.minerId();
        this.shortTag = id.length() > 8 ? id.substring(id.length() - 8) : id;
        if (dashboard != null) {
            dashboard.registerMazeSupplier(this.shortTag, this::buildMazeView);
        }
    }

    private DashboardServer.MazeView buildMazeView(String clientRoot) {
        Maze m = effectiveMaze();
        Point3 c = this.current;
        Point3 g = this.goal;
        Point3 gh = this.ghost;
        if (m == null || c == null || g == null) {
            return null;
        }
        String rootKey = (mazeRoot != null ? mazeRoot : "") + ":" + m.mutationVersion();
        boolean needWalls = clientRoot == null || !clientRoot.equals(rootKey);
        return new DashboardServer.MazeView(
                shortTag,
                m.size(),
                growthCount,
                rootKey,
                new int[]{c.x(), c.y(), c.z()},
                new int[]{g.x(), g.y(), g.z()},
                gh != null ? new int[]{gh.x(), gh.y(), gh.z()} : null,
                needWalls ? m.encodeWallsString() : null
        );
    }

    private void publishSnapshot(String state) {
        if (dashboard == null) return;
        long w = size > 5 ? ((long) size * size * size - 125L) : 0L;
        dashboard.updateWorker(new DashboardServer.WorkerSnapshot(
                key.minerId(),
                shortTag,
                nodeUrl,
                state,
                size,
                growthCount,
                moveNonce,
                accepted,
                attempts,
                goalsReached,
                blocksSigned,
                wallsSolved,
                balanceSubs,
                mRate(),
                w,
                current != null ? current.toString() : "—",
                goal != null ? goal.toString() : "—",
                ghost != null ? ghost.toString() : "none",
                lastMethod,
                lastPaceSec,
                System.currentTimeMillis()
        ));
    }

    public void run() throws Exception {
        sessionStartMs = System.currentTimeMillis();
        lastMoveAtMs = sessionStartMs;

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build();

        StringBuilder frameBuf = new StringBuilder();
        ws = client.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .buildAsync(URI.create(nodeUrl), new WebSocket.Listener() {
                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        frameBuf.append(data);
                        if (last) {
                            incoming.offer(frameBuf.toString());
                            frameBuf.setLength(0);
                        }
                        webSocket.request(1);
                        return null;
                    }

                    @Override
                    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                        closed.set(true);
                        incoming.offer("__CLOSED__:" + statusCode + ":" + reason);
                        return null;
                    }

                    @Override
                    public void onError(WebSocket webSocket, Throwable error) {
                        closed.set(true);
                        incoming.offer("__ERROR__:" + error.getMessage());
                    }
                })
                .get(20, TimeUnit.SECONDS);

        AnsiLog.info("connected to %s", nodeUrl);
        publishSnapshot("registering");
        sendRegister();

        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1, r -> {
            Thread t = new Thread(r, "munex-heartbeat");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleAtFixedRate(this::sendHeartbeat, 25, 25, TimeUnit.SECONDS);
        scheduler.scheduleAtFixedRate(this::sendBalanceRequest, 30, 30, TimeUnit.SECONDS);
        scheduler.scheduleAtFixedRate(this::printStatusBox, 300, 300, TimeUnit.SECONDS);

        try {
            while (!closed.get()) {
                String raw = incoming.poll(5, TimeUnit.SECONDS);
                if (raw == null) {
                    if (busy && (System.currentTimeMillis() - lastMoveAtMs) > 35_000L) {
                        AnsiLog.warn("move ack timeout — requesting state sync");
                        busy = false;
                        requestStateSync();
                    } else if (awaitingSync && (System.currentTimeMillis() - lastSyncAtMs) > 5_000L) {
                        awaitingSync = false;
                    }
                    continue;
                }
                if (raw.startsWith("__CLOSED__:") || raw.startsWith("__ERROR__:")) {
                    throw new RuntimeException(raw);
                }
                handleMessage(MAPPER.readTree(raw));
                if (maze != null && !busy && !awaitingSync) {
                    sendNextMove();
                }
            }
        } catch (Exception e) {
            StringBuilder sb = new StringBuilder();
            for (StackTraceElement el : e.getStackTrace()) {
                sb.append(el).append(" <- ");
                if (sb.length() > 400) break;
            }
            AnsiLog.err("[%s] session crash %s: %s", shortTag, e, sb);
            throw e;
        } finally {
            publishSnapshot("reconnecting");
            scheduler.shutdownNow();
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(2, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                ws.abort();
            }
        }
    }

    private void handleMessage(JsonNode msg) throws Exception {
        String type = msg.path("type").asText("");
        switch (type) {
            case "memory_challenge_request" -> handleMemoryChallenge(msg);
            case "draw_challenge" -> handleDrawChallenge(msg);
            case "draw_result" -> {
                boolean ok = msg.path("accepted").asBoolean(false);
                String reason = msg.path("reason").asText("");
                if (ok) {
                    AnsiLog.ok("draw_result PASS (%s)", reason);
                } else {
                    AnsiLog.warn("draw_result FAIL (%s)", reason);
                }
            }
            case "registered" -> {
                registered = true;
                if (msg.has("balance")) balanceSubs = msg.path("balance").asLong(balanceSubs);
                if (msg.has("difficulty")) difficulty = msg.path("difficulty").asDouble(difficulty);
                AnsiLog.ok("registered  miner=%s  diff=%.1f", key.minerId(), difficulty);
            }
            case "registration_queued" -> {
                AnsiLog.info("registration queued on node (waiting=%s)", msg.path("waiting").asText("?"));
            }
            case "slow_down" -> {
                long retryMs = msg.path("retry_after_ms").asLong(1000L);
                pacer.noteReject(true);
                // If the node rate-limited our in-flight move instead of sending maze_move_ack,
                // release busy and roll back the optimistic nonce so we resume immediately after retryMs.
                if (busy) {
                    if (moveNonce > 0) moveNonce--;
                    busy = false;
                }
                AnsiLog.warn("node slow_down (%s) — sleeping %dms", msg.path("message").asText(""), retryMs);
                Thread.sleep(Math.min(Math.max(retryMs, 200L), 10_000L));
            }
            case "maze_init" -> handleMazeInit(msg);
            case "maze_state" -> handleMazeState(msg);
            case "maze_move_ack" -> handleMoveAck(msg);
            case "wall_hit" -> handleWallHit(msg);
            case "wall_hit_solved" -> handleWallSolved(msg);
            case "produce_block" -> handleProduceBlock(msg);
            case "balance" -> balanceSubs = msg.path("balance").asLong(balanceSubs);
            case "block_height_update" -> {
                if (msg.has("height")) blockId = msg.path("height").asText(blockId);
                if (msg.has("difficulty")) difficulty = msg.path("difficulty").asDouble(difficulty);
            }
            case "ping" -> sendJson(Map.of("type", "pong", "timestamp", Instant.now().getEpochSecond()));
            case "registration_failed", "error" -> {
                long retryMs = msg.path("retry_after_ms").asLong(0L);
                AnsiLog.err("node error: %s", msg.path("error").asText(msg.path("message").asText("unknown")));
                if (retryMs > 0) {
                    Thread.sleep(Math.min(retryMs, 15_000L));
                }
                if ("registration_failed".equals(type)) {
                    throw new RuntimeException("registration_failed: " + msg.path("error").asText());
                }
            }
            default -> { /* ignore informational frames */ }
        }
    }

    private void handleDrawChallenge(JsonNode msg) {
        long t0 = System.nanoTime();
        try {
            MazeGenerator.DrawReply reply = MazeGenerator.buildDrawResponse(msg, key.minerId());
            sendJson(reply.payload());
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            String rootShort = reply.root().substring(0, Math.min(12, reply.root().length()));
            AnsiLog.info("draw_response sent size=%d root=%s.. cells=%d (%.1f ms)",
                    reply.size(), rootShort, reply.cellsLen(), ms);
        } catch (IllegalArgumentException e) {
            AnsiLog.warn("ignoring draw_challenge: %s", e.getMessage());
        } catch (Exception e) {
            AnsiLog.warn("draw_challenge failed: %s", e.getMessage());
        }
    }

    private void handleMemoryChallenge(JsonNode msg) throws Exception {
        String seed = msg.path("seed").asText("");
        long memSize = msg.path("memory_size").asLong(8L * 1024 * 1024);
        long t0 = System.nanoTime();
        String commitment = PoWSolver.solveMemoryChallenge(seed, memSize);
        double ms = (System.nanoTime() - t0) / 1_000_000.0;
        AnsiLog.info("memory challenge (%d MB) solved in %.1f ms", memSize / (1024 * 1024), ms);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("type", "memory_challenge_response");
        resp.put("miner_id", key.minerId());
        resp.put("seed", seed);
        resp.put("commitment", commitment);
        sendJson(resp);
    }

    private void handleMazeInit(JsonNode msg) throws Exception {
        boolean inFlight = busy;
        long savedNonce = moveNonce;
        int newSize = msg.path("size").asInt(size);
        String newRoot = msg.path("maze_root").asText(null);
        boolean sameMaze = newRoot != null && newRoot.equals(mazeRoot) && maze != null && maze.size() == newSize;

        if (!sameMaze) {
            Maze resolved = resolveMaze(msg, newSize, newRoot, "maze_init");
            if (resolved != null) {
                maze = resolved;
                mazeRoot = newRoot;
                planner.clearCache();
            }
        }
        size = maze != null ? maze.size() : newSize;
        growthCount = msg.path("growthcount").asLong(growthCount);
        moveNonce = msg.path("movenonce").asLong(moveNonce);
        Point3 st = Point3.fromJson(msg.get("start"));
        if (st != null) current = st;
        Point3 gl = Point3.fromJson(msg.get("goal"));
        if (gl != null) goal = gl;
        ghost = size > 5 ? Point3.fromJson(msg.get("ghost")) : null;
        if (msg.has("block_id")) blockId = msg.path("block_id").asText(blockId);
        else if (msg.has("height")) blockId = msg.path("height").asText(blockId);
        if (msg.has("difficulty")) difficulty = msg.path("difficulty").asDouble(difficulty);
        if (maze != null) {
            maze.applySealed(msg.get("sealed_walls"));
            maze.applyOpened(msg.get("opened_walls"));
        }
        String initSeed = msg.path("seed_hex").asText("");
        if (!initSeed.isBlank()) seedHex = initSeed;
        applyMutFields(msg);
        awaitingSync = false;
        if (inFlight) {
            // Preserve in-flight move tracking when node pushes maze_init mid-move (e.g. ctn ghost shrink)
            moveNonce = savedNonce;
        } else {
            busy = false;
            rejectsInRow = 0;
        }
        AnsiLog.mine("maze init  %d³  start=%s  goal=%s  ghost=%s  gc=%d  block=#%s",
                size, current, goal, ghost != null ? ghost : "none", growthCount, blockId);
    }

    private void handleMazeState(JsonNode msg) {
        awaitingSync = false;
        if (maze == null && !msg.has("maze") && !msg.has("seed_hex")) return;
        boolean inFlight = busy;
        long savedNonce = moveNonce;

        JsonNode rawState = msg.get("state");
        applyMazeFields(msg);
        if (rawState != null && rawState.isObject()) {
            applyStateObject(rawState);
            applyMazeFields(rawState);
        }
        if (inFlight) {
            moveNonce = savedNonce;
        } else {
            rejectsInRow = 0;
            busy = false;
        }
        AnsiLog.info("state synced  pos=%s  goal=%s  ghost=%s  nonce=%d  %d³",
                current, goal, ghost != null ? ghost : "none", moveNonce, size);
    }

    private void handleMoveAck(JsonNode msg) throws Exception {
        JsonNode stNode = msg.get("state");
        boolean isCatchAck = stNode != null && stNode.path("caught").asBoolean(false);
        if (!isCatchAck) {
            applyMazeFields(msg);
        }
        long now = System.currentTimeMillis();
        double paceSec = (now - lastMoveAtMs) / 1000.0;
        lastMoveAtMs = now;
        attempts++;

        boolean success = msg.path("success").asBoolean(false);
        String share = "reject";
        if (success) {
            share = "accept";
            accepted++;
            rejectsInRow = 0;
            pacer.noteCleanMove();
            noteAcceptedM();

            JsonNode st = msg.get("state");
            boolean caught = st != null && st.path("caught").asBoolean(false);
            boolean ghostCaught = st != null && (st.path("shrink").asBoolean(false) || st.path("ghost_caught").asBoolean(false));
            if (caught) {
                share = "goal";
                goalsReached++;
                if (st.has("growthcount")) growthCount = st.path("growthcount").asLong(growthCount);
                if (msg.has("growthcount")) growthCount = msg.path("growthcount").asLong(growthCount);
                int newSize = msg.path("size").asInt(st.path("size").asInt(size));
                String newRoot = msg.path("maze_root").asText(null);
                Maze grown = resolveMaze(msg, newSize, newRoot, "catch");
                if (grown != null) {
                    maze = grown;
                    mazeRoot = newRoot;
                    size = grown.size();
                    planner.clearCache();
                }
                // On catch, never let st.position (old goal cell) overwrite the new maze's spawn/goal
                Point3 newStart = Point3.fromJson(msg.get("start"));
                if (newStart == null) newStart = Point3.fromJson(st.get("newspawn"));
                if (newStart != null) current = newStart;
                Point3 newGoal = Point3.fromJson(msg.get("goal"));
                if (newGoal == null) newGoal = Point3.fromJson(st.get("newgoal"));
                if (newGoal != null) goal = newGoal;
                Point3 newGhost = Point3.fromJson(msg.get("ghost"));
                if (newGhost == null) newGhost = Point3.fromJson(st.get("ghost"));
                // Deterministic ghost spawn fallback matching consensus.py:465
                if (newGhost == null && size > 5 && current != null) {
                    newGhost = (current.x() == 0 && current.y() == 0 && current.z() == 0)
                            ? new Point3(size - 1, size - 1, size - 1)
                            : new Point3(0, 0, 0);
                }
                ghost = size > 5 ? newGhost : null;
                if (maze != null) {
                    maze.applySealed(msg.get("sealed_walls"));
                    maze.applyOpened(st.get("opened_walls"));
                }
                mutState = null;
                frozenMaze = null;
                frozenKey = null;
                // New maze = new seed. resolveMaze above stored it only if
                // the ack carried seed_hex/seed; if it fell back to the
                // wire maze, seedHex still holds the OLD maze's seed and
                // the frozen maze would be derived from the wrong key.
                // Drop it and resync so the node re-attests the new seed.
                String ackSeed = msg.path("seed_hex").asText("");
                if (ackSeed.isBlank()) ackSeed = msg.path("seed").asText("");
                if ((ackSeed.isBlank() || ackSeed.length() != 64) && seedHex != null) {
                    // Derive locally, exactly as node _compute_new_maze_params:
                    // entropy = keccak(direction || movenonce u64be)
                    // newseed = keccak("MCXPOGGROWTHV1" || oldseed || entropy
                    //                  || minerid || (growthcount) u64be)
                    // ack growthcount is the OLD row value; node binds old+1.
                    try {
                        byte[] dirBytes = lastDir.getBytes(StandardCharsets.US_ASCII);
                        byte[] entIn = new byte[dirBytes.length + 8];
                        System.arraycopy(dirBytes, 0, entIn, 0, dirBytes.length);
                        long mn = moveNonce;
                        for (int i = 7; i >= 0; i--) { entIn[dirBytes.length + i] = (byte) mn; mn >>>= 8; }
                        byte[] entropy = MinerKey.keccak256(entIn);
                        byte[] minerIdBytes = key.minerId().getBytes(StandardCharsets.UTF_8);
                        byte[] seedIn = new byte[14 + 32 + 32 + minerIdBytes.length + 8];
                        System.arraycopy("MCXPOGGROWTHV1".getBytes(StandardCharsets.US_ASCII), 0, seedIn, 0, 14);
                        System.arraycopy(HEX.parseHex(seedHex), 0, seedIn, 14, 32);
                        System.arraycopy(entropy, 0, seedIn, 46, 32);
                        System.arraycopy(minerIdBytes, 0, seedIn, 78, minerIdBytes.length);
                        long gc = growthCount + 1;
                        for (int i = 7; i >= 0; i--) { seedIn[seedIn.length - 8 + i] = (byte) gc; gc >>>= 8; }
                        seedHex = HEX.formatHex(MinerKey.keccak256(seedIn));
                        frozenKey = null;
                    } catch (Exception e) {
                        seedHex = null;
                        requestStateSync();
                    }
                }
                // ack growthcount is the OLD row value; new_growthcount is
                // the grown maze's. Frozen-maze key binds growthcount, so
                // lagging here desyncs every epoch derivation.
                if (st.has("new_growthcount")) growthCount = st.path("new_growthcount").asLong(growthCount);
                if (msg.has("new_growthcount")) growthCount = msg.path("new_growthcount").asLong(growthCount);
                applyMutFields(msg);
                AnsiLog.ok("goal reached!  goals=%d  new size=%d³  gc=%d  spawn=%s  goal=%s",
                        goalsReached, size, growthCount, current, goal);
            } else {
                if (st != null && st.isObject()) {
                    applyStateObject(st);
                }
                if (ghostCaught) {
                    share = "ghost";
                    planner.clearCache();
                    AnsiLog.warn("caught by ghost — resyncing maze");
                    requestStateSync();
                }
            }
        } else {
            // Rejected move was NOT accepted by node, so roll back our optimistic increment
            if (!msg.has("movenonce") && moveNonce > 0) {
                moveNonce--;
            }
            rejectsInRow++;
            String errText = (msg.path("message").asText("") + " " + msg.path("error").asText("") + " " + msg.path("reason").asText("")).toLowerCase();
            // Instant nonce recovery if node tells us "nonce mismatch: expected N, got M"
            long expectedNonce = parseExpectedNonce(errText);
            if (expectedNonce > 0) {
                moveNonce = expectedNonce - 1;
            }
            boolean rateLimited = errText.contains("rate limit") || errText.contains("429");
            pacer.noteReject(rateLimited);
            if (rateLimited) {
                AnsiLog.warn("rate limited — backing off 1s (backoff=%.2fx)", pacer.backoff());
                Thread.sleep(1000L);
                requestStateSync();
            } else if (errText.contains("busy")) {
                AnsiLog.warn("node busy — backing off 500ms");
                Thread.sleep(500L);
            } else if (rejectsInRow == 1 && !errText.isBlank()) {
                AnsiLog.warn("[%s] reject: %s", shortTag, errText.trim());
            } else if (rejectsInRow >= 3) {
                AnsiLog.warn("[%s] %d rejects in a row at %s (%s) — resyncing", shortTag, rejectsInRow, current, errText.trim());
                requestStateSync();
                rejectsInRow = 0;
                Thread.sleep(200L);
            }
        }

        lastPaceSec = paceSec;
        if (!options.quietMoves() || !"accept".equals(share)) {
            AnsiLog.moveLine(shortTag, share, accepted, attempts,
                    current != null ? current.toString() : "(?,?,?)",
                    lastDir, lastMethod, moveNonce, paceSec, size, growthCount, balanceSubs, mRate());
        }

        if (msg.has("movenonce")) moveNonce = msg.path("movenonce").asLong(moveNonce);
        if (msg.has("growthcount")) growthCount = msg.path("growthcount").asLong(growthCount);
        busy = false;
        publishSnapshot("mining");
    }

    private static long parseExpectedNonce(String errText) {
        int idx = errText.indexOf("expected ");
        if (idx < 0) return -1;
        int start = idx + "expected ".length();
        int end = start;
        while (end < errText.length() && Character.isDigit(errText.charAt(end))) {
            end++;
        }
        if (end == start) return -1;
        try {
            return Long.parseLong(errText.substring(start, end));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void handleWallHit(JsonNode msg) throws Exception {
        double paceSec = (System.currentTimeMillis() - lastMoveAtMs) / 1000.0;
        attempts++;
        pacer.noteWallHit();
        if (maze != null && pendingPos != null) {
            if (maze.isBaseWall(pendingPos) && frozenKey != null) {
                untrustedFrozenKey = frozenKey;
            }
            maze.markWall(pendingPos);
            if (mutState != null) knownWallsEpoch = mutState.epoch();
            planner.invalidatePlan();
        }
        applyMazeFields(msg);
        Point3 pos = Point3.fromJson(msg.get("position"));
        if (pos != null) current = pos;
        if (msg.has("movenonce")) moveNonce = msg.path("movenonce").asLong(moveNonce);
        if (msg.has("growthcount")) growthCount = msg.path("growthcount").asLong(growthCount);

        AnsiLog.moveLine(shortTag, "wall", accepted, attempts,
                current != null ? current.toString() : "(?,?,?)",
                lastDir, "pow", moveNonce, paceSec, size, growthCount, balanceSubs, mRate());

        String seed = msg.path("seed").asText("");
        int diff = msg.path("difficulty").asInt(16);
        if (diff <= 0) diff = 16;

        long t0 = System.nanoTime();
        long nonce = PoWSolver.solveWallPoW(seed, diff, options.powThreads());
        double ms = (System.nanoTime() - t0) / 1_000_000.0;
        AnsiLog.info("wall PoW (diff=%d) solved in %.2f ms (nonce=%d)", diff, ms, nonce);

        pacer.recordSend();
        Map<String, Object> solveMsg = new LinkedHashMap<>();
        solveMsg.put("type", "wall_hit_solve");
        solveMsg.put("miner_id", key.minerId());
        solveMsg.put("maze_id", mazeKey.publicHex());
        solveMsg.put("nonce", nonce);
        sendJson(solveMsg);
    }

    private void handleWallSolved(JsonNode msg) {
        applyMazeFields(msg);
        lastMoveAtMs = System.currentTimeMillis();
        if (msg.path("accepted").asBoolean(false)) {
            wallsSolved++;
            Point3 pos = Point3.fromJson(msg.get("position"));
            if (pos != null) current = pos;
            JsonNode st = msg.get("state");
            if (st != null && st.isObject()) applyStateObject(st);
            AnsiLog.ok("wall solved  walls=%d  pos=%s", wallsSolved, current);
        } else {
            AnsiLog.err("wall solve rejected: %s", msg.path("error").asText("unknown"));
        }
        busy = false;
    }

    private void handleProduceBlock(JsonNode msg) throws Exception {
        JsonNode blockNode = msg.get("block");
        if (blockNode == null || !blockNode.isObject()) {
            AnsiLog.err("produce_block missing block");
            return;
        }
        ObjectNode block = ((ObjectNode) blockNode).deepCopy();
        block.put("producer_pub", mazeKey.publicHex());

        ObjectNode unsigned = MAPPER.createObjectNode();
        block.fields().forEachRemaining(e -> {
            if (!EXCLUDED_BLOCK_FIELDS.contains(e.getKey())) {
                unsigned.set(e.getKey(), e.getValue());
            }
        });
        byte[] payload = CanonicalJson.encode(unsigned);
        byte[] hash = MinerKey.sha256(payload);
        String hashHex = HEX.formatHex(hash);
        byte[] digest = MinerKey.sha256(hash);
        String sig = mazeKey.signDigest(digest);

        block.remove("hash");
        block.remove("signature");
        block.remove("pqc_signature");
        block.put("hash", hashHex);
        block.put("signature", sig);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "block_signed");
        out.put("miner_id", key.minerId());
        out.put("block", block);
        sendJson(out);

        blocksSigned++;
        blockId = block.path("id").asText(blockId);
        long rewardSubs = block.path("reward").asLong(0);
        AnsiLog.ok("★ BLOCK #%s SIGNED ★  hash=%s  reward=%.6f MCX",
                blockId, hashHex.substring(0, 16) + "…", rewardSubs / 1_000_000.0);
    }

    private void sendNextMove() throws Exception {
        if (maze == null || current == null || goal == null) return;

        long delayMs = pacer.nextDelayMillis();
        if (delayMs > 0) {
            Thread.sleep(delayMs);
        }

        SmartPlanner.PlanChoice choice = planner.nextMove(effectiveMaze(), current, goal, ghost, growthCount);
        if (choice == null) {
            requestStateSync();
            return;
        }
        int dirIdx = choice.dirIndex();
        String direction = Point3.DIR_NAMES[dirIdx];
        int[] off = Point3.DIR_OFFSETS[dirIdx];

        busy = true;
        pendingPos = new Point3(current.x() + off[0], current.y() + off[1], current.z() + off[2]);
        moveNonce++;
        lastDir = direction;
        lastMethod = choice.method();

        // MUTATION-13800: sign V2 (binding mut_epoch + entropy height) when
        // the node has attested epoch state for the epoch this move lands
        // in; otherwise exact V1, which old nodes accept unchanged.
        long moveEpoch = (moveNonce - 1) / MazeMutation.EPOCH_MOVES;
        boolean useV2 = mutState != null && mutState.epoch() == moveEpoch;
        Map<String, Object> authMap = new LinkedHashMap<>();
        authMap.put("domain", useV2 ? MOVE_DOMAIN_V2 : MOVE_DOMAIN);
        authMap.put("chainid", options.chainId());
        authMap.put("minerid", key.minerId());
        authMap.put("mazeid", mazeKey.publicHex());
        authMap.put("mazeversion", growthCount);
        authMap.put("movenonce", moveNonce);
        authMap.put("direction", direction);
        if (useV2) {
            authMap.put("mut_epoch", mutState.epoch());
            authMap.put("mut_entropy_height", mutState.entropyHeight());
        }

        byte[] authBytes = CanonicalJson.encode(authMap);
        String sig = key.signMessage(authBytes);

        Map<String, Object> moveMsg = new LinkedHashMap<>();
        moveMsg.put("type", "maze_move");
        moveMsg.put("miner_id", key.minerId());
        moveMsg.put("maze_id", mazeKey.publicHex());
        moveMsg.put("direction", direction);
        moveMsg.put("signature", sig);
        moveMsg.put("move_nonce", moveNonce);
        if (useV2) {
            moveMsg.put("mut_epoch", mutState.epoch());
            moveMsg.put("mut_entropy_height", mutState.entropyHeight());
        }

        pacer.recordSend();
        sendJson(moveMsg);
    }

    private Maze resolveMaze(JsonNode msg, int expectedSize, String expectedRoot, String tag) {
        String seedHex = msg.path("seed_hex").asText("");
        if (seedHex.isBlank()) seedHex = msg.path("seed").asText("");
        if (!seedHex.isBlank()) {
            this.seedHex = seedHex;
            frozenKey = null;
        }
        if (options.localGenEnabled() && !seedHex.isBlank() && expectedSize >= 5) {
            int densityPpm = msg.has("density_ppm") ? msg.path("density_ppm").asInt(500_000)
                    : msg.has("wall_density_ppm") ? msg.path("wall_density_ppm").asInt(500_000)
                    : msg.path("walldensityppm").asInt(500_000);
            int turbPpm = msg.has("turb_ppm") ? msg.path("turb_ppm").asInt(0)
                    : msg.has("turbulence_ppm") ? msg.path("turbulence_ppm").asInt(0)
                    : msg.path("turbulenceppm").asInt(0);
            long t0 = System.nanoTime();
            try {
                MazeGenerator.GeneratedMaze gen = MazeGenerator.generateCached(seedHex, expectedSize, densityPpm, turbPpm);
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                if (gen != null && (expectedRoot == null || expectedRoot.equals(gen.mazeRoot()))) {
                    AnsiLog.info("[LOCAL-GEN] %s %d³ root MATCH (%s…) in %.1f ms",
                            tag, expectedSize, gen.mazeRoot().substring(0, 12), ms);
                    return gen.toMutableMaze();
                } else if (gen != null) {
                    AnsiLog.warn("[LOCAL-GEN] %s %d³ root MISMATCH (local=%s node=%s) — falling back to wire maze",
                            tag, expectedSize, gen.mazeRoot().substring(0, 12),
                            expectedRoot.substring(0, Math.min(12, expectedRoot.length())));
                }
            } catch (Exception e) {
                AnsiLog.warn("[LOCAL-GEN] %s failed (%s) — falling back to wire maze", tag, e.getMessage());
            }
        }
        return Maze.fromWire(msg.get("maze"), expectedSize);
    }


    /** Adopts attested mut_* epoch state from any node message carrying it. */
    private void applyMutFields(JsonNode msg) {
        if (msg == null || !msg.has("mut_epoch")) return;
        long epoch = msg.path("mut_epoch").asLong(-1);
        if (epoch < 0) return;
        Point3 start = Point3.fromJson(msg.get("mut_start_pos"));
        if (start == null) start = current != null ? current : new Point3(0, 0, 0);
        MazeMutation.EpochState next = new MazeMutation.EpochState(
                epoch,
                msg.path("mut_entropy_height").asLong(0),
                msg.path("mut_entropy_hash").asText(""),
                msg.path("mut_protected_z").asInt(start.z()),
                start);
        if (!next.equals(mutState)) {
            mutState = next;
            frozenKey = null;
            // Mutation closures revert at epoch rollover: walls learned by
            // wall hits in an earlier epoch are false walls now.
            if (maze != null && knownWallsEpoch >= 0 && knownWallsEpoch < epoch) {
                maze.clearKnownWalls();
                planner.invalidatePlan();
            }
            knownWallsEpoch = epoch;
        }
    }

    /**
     * Maze the planner should route on: the frozen epoch maze when attested
     * mut_* state and the maze seed are known, else the base maze. Sealed
     * walls from the node still apply on top of the frozen maze.
     */
    private Maze effectiveMaze() {
        if (maze == null || mutState == null || seedHex == null || seedHex.isBlank()) {
            return maze;
        }
        String key = seedHex + ":" + mutState.epoch() + ":" + mutState.entropyHash()
                + ":" + mutState.protectedZ() + ":" + mutState.startPos()
                + ":" + growthCount + ":" + maze.size() + ":" + mazeRoot;
        if (!key.equals(frozenKey) || frozenMaze == null) {
            frozenMaze = MazeMutation.frozenMaze(
                    maze.baseWallsSnapshot(), maze.size(), seedHex, mutState, growthCount);
            frozenKey = key;
            planner.invalidatePlan();
        }
        // Trust frozen openings only until one proves wrong: epoch state
        // can go stale across ghost shrink / restart (seed+size change
        // without a catch). A wall hit on a frozen-open base wall marks
        // this epoch untrusted; from then on intersect with base walls
        // (closures still apply, openings sacrificed). Pure intersection
        // from the start can disconnect the maze when an opening was the
        // only path, so it is the fallback, not the default.
        if (key.equals(untrustedFrozenKey)) {
            frozenMaze.copyBaseWallsFrom(maze);
        }
        frozenMaze.copySealedFrom(maze);
        // Learned walls must overlay the frozen maze too, or the planner
        // routes into the same closure repeatedly within an epoch.
        frozenMaze.copyKnownFrom(maze);
        return frozenMaze;
    }

    private void applyMazeFields(JsonNode msg) {
        applyMutFields(msg);
        String sh = msg.path("seed_hex").asText("");
        if (sh.length() == 64 && !sh.equals(seedHex)) {
            seedHex = sh;
            frozenKey = null;
        }
        if (msg.has("size")) size = msg.path("size").asInt(size);
        String newRoot = msg.path("maze_root").asText(null);
        boolean rootChanged = newRoot != null && !newRoot.equals(mazeRoot);
        if (rootChanged && msg.has("seed_hex") && !msg.path("seed_hex").asText("").isBlank()) {
            Maze resolved = resolveMaze(msg, size, newRoot, "sync");
            if (resolved != null) {
                if (maze != null && maze.size() == resolved.size()) {
                    resolved.copyKnownFrom(maze);
                    resolved.copySealedFrom(maze);
                }
                maze = resolved;
                mazeRoot = newRoot;
                size = resolved.size();
                planner.clearCache();
            }
        } else if (msg.has("maze") && !msg.get("maze").isNull()) {
            Maze wire = Maze.fromWire(msg.get("maze"), size);
            if (wire != null) {
                // Wall-hit acks carry a fresh wire maze; replacing the
                // object would forget the wall we just learned and the
                // planner loops into it forever. Carry learned/sealed
                // walls over when the size matches.
                if (maze != null && maze.size() == wire.size()) {
                    wire.copyKnownFrom(maze);
                    wire.copySealedFrom(maze);
                }
                maze = wire;
                if (newRoot != null) mazeRoot = newRoot;
                size = wire.size();
                planner.clearCache();
            }
        }
        Point3 st = Point3.fromJson(msg.get("start"));
        if (st != null) current = st;
        Point3 gl = Point3.fromJson(msg.get("goal"));
        if (gl != null) goal = gl;
        if (msg.has("ghost")) {
            ghost = size > 5 ? Point3.fromJson(msg.get("ghost")) : null;
        }
        if (msg.has("movenonce")) moveNonce = msg.path("movenonce").asLong(moveNonce);
        if (msg.has("growthcount")) growthCount = msg.path("growthcount").asLong(growthCount);
        if (maze != null) {
            maze.applySealed(msg.get("sealed_walls"));
            maze.applyOpened(msg.get("opened_walls"));
        }
    }

    private void applyStateObject(JsonNode st) {
        applyMutFields(st);
        Point3 cur = Point3.fromJson(st.get("current"));
        if (cur != null) current = cur;
        Point3 pos = Point3.fromJson(st.get("position"));
        if (pos != null) current = pos;
        Point3 gl = Point3.fromJson(st.get("goal"));
        if (gl != null) goal = gl;
        Point3 ngl = Point3.fromJson(st.get("newgoal"));
        if (ngl != null) goal = ngl;
        Point3 nsp = Point3.fromJson(st.get("newspawn"));
        if (nsp != null) current = nsp;
        if (st.has("ghost")) {
            ghost = size > 5 ? Point3.fromJson(st.get("ghost")) : null;
        }
        if (maze != null) {
            maze.applySealed(st.get("sealed_walls"));
            maze.applyOpened(st.get("opened_walls"));
        }
    }

    private void sendRegister() throws Exception {
        long ts = Instant.now().getEpochSecond();
        String msg = key.minerId() + key.wallet() + ts;
        Map<String, Object> reg = new LinkedHashMap<>();
        reg.put("type", "register");
        reg.put("miner_id", key.minerId());
        reg.put("wallet", key.wallet());
        reg.put("public_key", key.publicHex());
        reg.put("signature", key.signMessage(msg.getBytes()));
        reg.put("timestamp", ts);
        reg.put("miner_type", "pc");
        reg.put("maze_id", mazeKey.publicHex());
        reg.put("block_signing_pub", mazeKey.publicHex());
        if (!key.publicHex().equals(mazeKey.publicHex())) {
            String takeoverMsg = "MCXTAKEOVER|" + key.minerId() + "|" + key.publicHex() + "|" + ts;
            reg.put("takeover_sig", mazeKey.signMessage(takeoverMsg.getBytes(StandardCharsets.UTF_8)));
        }
        sendJson(reg);
    }

    private void requestStateSync() {
        long now = System.currentTimeMillis();
        if (now - lastSyncAtMs < 2000L) return;
        lastSyncAtMs = now;
        awaitingSync = true;
        try {
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("type", "get_maze_state");
            req.put("miner_id", key.minerId());
            req.put("maze_id", mazeKey.publicHex());
            sendJson(req);
            AnsiLog.warn("state sync requested");
        } catch (Exception ignored) {
            awaitingSync = false;
        }
    }

    private void sendHeartbeat() {
        if (closed.get() || !registered) return;
        try {
            long uptimeSec = (System.currentTimeMillis() - sessionStartMs) / 1000L;
            sendJson(Map.of(
                    "type", "uptime_ping",
                    "miner_id", key.minerId(),
                    "uptime_seconds", uptimeSec
            ));
        } catch (Exception ignored) {}
    }

    private void sendBalanceRequest() {
        if (closed.get() || !registered) return;
        try {
            sendJson(Map.of("type", "get_balance", "wallet", key.wallet()));
        } catch (Exception ignored) {}
    }

    private void noteAcceptedM() {
        long now = System.currentTimeMillis();
        if (mStartedMs == 0) mStartedMs = now;
        mEvents.addLast(new long[]{now, (long) size * size});
        while (!mEvents.isEmpty() && now - mEvents.peekFirst()[0] >= 60_000L) {
            mEvents.removeFirst();
        }
    }

    private double mRate() {
        long now = System.currentTimeMillis();
        while (!mEvents.isEmpty() && now - mEvents.peekFirst()[0] >= 60_000L) {
            mEvents.removeFirst();
        }
        if (mEvents.isEmpty()) {
            mStartedMs = 0;
            return 0.0;
        }
        long elapsedMs = now - (mStartedMs > 0 ? mStartedMs : mEvents.peekFirst()[0]);
        double seconds = Math.min(60.0, Math.max(1.0, elapsedMs / 1000.0));
        long sum = 0;
        for (long[] e : mEvents) sum += e[1];
        return sum / seconds;
    }

    private void printStatusBox() {
        if (closed.get() || maze == null) return;
        long uptimeSec = (System.currentTimeMillis() - sessionStartMs) / 1000L;
        AnsiLog.statusBox(key.minerId(), uptimeSec, blocksSigned, goalsReached,
                accepted, attempts, wallsSolved, size, growthCount,
                current != null ? current.toString() : "(?,?)",
                goal != null ? goal.toString() : "(?,?)",
                difficulty, blockId, balanceSubs, mRate());
    }

    private void sendJson(Object payload) throws Exception {
        String text = MAPPER.writeValueAsString(payload);
        synchronized (sendLock) {
            if (!closed.get() && ws != null) {
                ws.sendText(text, true).join();
            }
        }
    }
}
