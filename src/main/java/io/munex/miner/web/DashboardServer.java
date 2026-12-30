package io.munex.miner.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.munex.miner.util.AnsiLog;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Ultra-lightweight embedded HTTP dashboard using JDK's built-in {@link HttpServer}.
 * Zero external dependencies, <2 MiB RAM, 0% idle CPU. All 3D/2D maze visualization
 * is rendered 100% client-side in the viewer's browser Canvas.
 */
public final class DashboardServer {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int HISTORY_POINTS = 90; // ~7.5 min at 5s sampling

    public record WorkerSnapshot(
            String minerId,
            String tag,
            String nodeUrl,
            String state,
            int size,
            long growthCount,
            long moveNonce,
            int accepted,
            int attempts,
            int goals,
            int blocks,
            int walls,
            long balanceSubs,
            double mRate,
            long weight,
            String pos,
            String goalPos,
            String ghostPos,
            String lastMethod,
            double lastPaceSec,
            long updatedAtMs
    ) {}

    public record MazeView(
            String tag,
            int size,
            long growthCount,
            String rootKey,
            int[] pos,
            int[] goal,
            int[] ghost,
            String walls // null when client already holds matching rootKey
    ) {}

    private final ConcurrentHashMap<String, WorkerSnapshot> workers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Function<String, MazeView>> mazeSuppliers = new ConcurrentHashMap<>();
    private final Deque<double[]> rateHistory = new ArrayDeque<>(HISTORY_POINTS + 4);
    private final String walletAddress;
    private final String nodeHealthUrl;
    private final String nodeMetricsUrl;
    private final String nodeDbPath;
    private final long startedAtMs = System.currentTimeMillis();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private volatile String cachedNodeHealthJson = "{}";
    private volatile double globalAvgSize;
    private volatile double globalShrinkFactor;
    private volatile long netActiveMazes;
    private volatile long netActiveWeight;
    private volatile long netWeightBlock;
    private volatile String netWeightSource = "";
    private int tickCount;
    private HttpServer server;
    private ScheduledExecutorService sampler;

    public DashboardServer(String walletAddress, String nodeHealthUrl, String nodeDbPath) {
        this.walletAddress = walletAddress;
        this.nodeHealthUrl = nodeHealthUrl;
        this.nodeMetricsUrl = (nodeHealthUrl != null && nodeHealthUrl.endsWith("/health"))
                ? nodeHealthUrl.substring(0, nodeHealthUrl.length() - "/health".length()) + "/metrics"
                : "";
        this.nodeDbPath = nodeDbPath != null ? nodeDbPath : "";
    }

    public void updateWorker(WorkerSnapshot snap) {
        workers.put(snap.minerId(), snap);
    }

    public void registerMazeSupplier(String tag, Function<String, MazeView> supplier) {
        mazeSuppliers.put(tag, supplier);
    }

    public void start(String bindHost, int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(bindHost, port), 0);
        server.createContext("/", this::handleIndex);
        server.createContext("/api/stats", this::handleStats);
        server.createContext("/api/maze", this::handleMaze);
        server.createContext("/api/explorer/blocks", this::handleExplorerBlocks);
        server.createContext("/api/explorer/block", this::handleExplorerBlock);
        server.createContext("/api/explorer/search", this::handleExplorerSearch);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();

        sampler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "dashboard-sampler");
            t.setDaemon(true);
            return t;
        });
        sampler.scheduleAtFixedRate(this::sampleTick, 2, 5, TimeUnit.SECONDS);
        AnsiLog.ok("web dashboard listening on http://%s:%d", bindHost, port);
    }

    private void sampleTick() {
        double totalM = 0.0;
        for (WorkerSnapshot w : workers.values()) {
            totalM += w.mRate();
        }
        synchronized (rateHistory) {
            rateHistory.addLast(new double[]{System.currentTimeMillis(), totalM});
            while (rateHistory.size() > HISTORY_POINTS) {
                rateHistory.removeFirst();
            }
        }
        if (nodeHealthUrl != null && !nodeHealthUrl.isBlank()) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(nodeHealthUrl))
                        .timeout(Duration.ofSeconds(2))
                        .GET()
                        .build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    cachedNodeHealthJson = resp.body();
                }
            } catch (Exception ignored) {
                // Keep last known health snapshot
            }
        }
        // Poll Prometheus /metrics & read-only DB attestation weight every 30s (every 6th 5s tick)
        if ((tickCount++ % 6) == 0) {
            pollNodeMetrics();
            pollNetworkWeight();
        }
    }

    private void pollNodeMetrics() {
        if (nodeMetricsUrl.isBlank()) return;
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(nodeMetricsUrl))
                    .timeout(Duration.ofSeconds(2))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                for (String line : resp.body().split("\n")) {
                    if (line.startsWith("mcx_global_avg_size ")) {
                        globalAvgSize = Double.parseDouble(line.substring("mcx_global_avg_size ".length()).trim());
                    } else if (line.startsWith("mcx_global_shrink_factor ")) {
                        globalShrinkFactor = Double.parseDouble(line.substring("mcx_global_shrink_factor ".length()).trim());
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    /**
     * Network weight for the share estimate. Primary source: the latest
     * block's lottery_draw candidates (the actual eligible pool for that
     * draw, each with its weight) from the node DB. Falls back to the
     * maze_attestations estimate (mazes active in the last 100 blocks)
     * when no block proof carries candidates yet.
     */
    private void pollNetworkWeight() {
        if (nodeDbPath.isBlank()) return;
        try {
            long curHeight = MAPPER.readTree(cachedNodeHealthJson).path("height").asLong(0);
            if (curHeight <= 0) return;
            long minBlock = Math.max(0, curHeight - 100);
            String py = "import sqlite3,sys,json; c=sqlite3.connect('file:'+sys.argv[1]+'?mode=ro',uri=True,timeout=1);"
                    + "row=c.execute('SELECT id, proof FROM blocks ORDER BY id DESC LIMIT 1').fetchone();"
                    + "cands=[];"
                    + "\ntry:\n cands=(json.loads(row[1]).get('lottery_draw') or {}).get('candidates') or []\nexcept Exception: pass\n"
                    + "w=sum(int(x.get('weight',0) or 0) for x in cands if isinstance(x,dict));"
                    + "\nif cands and w>0:\n print(len(cands), w, row[0], 'candidates')\nelse:\n"
                    + " r=c.execute('SELECT COUNT(*), COALESCE(SUM(last_size*last_size*last_size - 125), 0) "
                    + "FROM maze_attestations WHERE last_size > 5 AND last_block >= ?', (int(sys.argv[2]),)).fetchone();"
                    + " print(r[0], r[1], 0, 'attestations')";
            Process p = new ProcessBuilder("python3", "-c", py, nodeDbPath, Long.toString(minBlock))
                    .redirectErrorStream(true)
                    .start();
            if (p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0) {
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                String[] parts = out.split("\\s+");
                if (parts.length == 4) {
                    netActiveMazes = Long.parseLong(parts[0]);
                    netActiveWeight = Long.parseLong(parts[1]);
                    netWeightBlock = Long.parseLong(parts[2]);
                    netWeightSource = parts[3];
                }
            } else {
                p.destroyForcibly();
            }
        } catch (Exception ignored) {}
    }

    private void handleExplorerBlocks(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) { ex.sendResponseHeaders(405, -1); ex.close(); return; }
        if (nodeDbPath.isBlank()) { sendJsonRaw(ex, 503, "{\"error\":\"Node DB not configured\"}"); return; }
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        int limit = Math.max(1, Math.min(50, parseIntSafe(q.get("limit"), 25)));
        int offset = Math.max(0, parseIntSafe(q.get("offset"), 0));
        sendJsonRaw(ex, 200, ExplorerQueries.recentBlocks(nodeDbPath, limit, offset, walletAddress));
    }

    private void handleExplorerBlock(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) { ex.sendResponseHeaders(405, -1); ex.close(); return; }
        if (nodeDbPath.isBlank()) { sendJsonRaw(ex, 503, "{\"error\":\"Node DB not configured\"}"); return; }
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        sendJsonRaw(ex, 200, ExplorerQueries.blockDetail(nodeDbPath, q.getOrDefault("id", "")));
    }

    private void handleExplorerSearch(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) { ex.sendResponseHeaders(405, -1); ex.close(); return; }
        if (nodeDbPath.isBlank()) { sendJsonRaw(ex, 503, "{\"error\":\"Node DB not configured\"}"); return; }
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        sendJsonRaw(ex, 200, ExplorerQueries.search(nodeDbPath, q.getOrDefault("q", "")));
    }

    private void sendJsonRaw(HttpExchange ex, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(body); }
    }

    private static int parseIntSafe(String s, int def) {
        if (s == null || s.isBlank()) return def;
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return def; }
    }

    /** Extracts numeric node/worker id from suffix like "_N1W12" or "_W3" for natural sorting. */
    private static int parseSuffixPart(String tag, char marker) {
        if (tag == null) return Integer.MAX_VALUE;
        int under = tag.lastIndexOf('_');
        if (under < 0) return Integer.MAX_VALUE;
        String suf = tag.substring(under + 1);
        int idx = suf.indexOf(marker);
        if (idx < 0) return Integer.MAX_VALUE;
        int start = idx + 1;
        int end = start;
        while (end < suf.length() && Character.isDigit(suf.charAt(end))) {
            end++;
        }
        if (end == start) return Integer.MAX_VALUE;
        return parseIntSafe(suf.substring(start, end), Integer.MAX_VALUE);
    }

    private void handleMaze(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(405, -1);
            ex.close();
            return;
        }
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        String tag = q.getOrDefault("tag", "");
        String clientRoot = q.get("root");
        Function<String, MazeView> supplier = mazeSuppliers.get(tag);
        MazeView view = supplier != null ? supplier.apply(clientRoot) : null;
        if (view == null) {
            byte[] empty = "{}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(404, empty.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(empty); }
            return;
        }
        byte[] body = MAPPER.writeValueAsBytes(view);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(200, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> out = new HashMap<>();
        if (raw == null || raw.isBlank()) return out;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                out.put(k, v);
            }
        }
        return out;
    }

    private void handleStats(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(405, -1);
            ex.close();
            return;
        }
        List<WorkerSnapshot> list = new ArrayList<>(workers.values());
        list.sort(Comparator.comparingInt((WorkerSnapshot w) -> parseSuffixPart(w.tag(), 'N'))
                .thenComparingInt(w -> parseSuffixPart(w.tag(), 'W'))
                .thenComparing(WorkerSnapshot::tag));

        double totalMRate = 0.0;
        long totalWeight = 0;
        long totalAccepted = 0;
        long totalAttempts = 0;
        int totalGoals = 0;
        int totalBlocks = 0;
        int totalWalls = 0;
        long balanceSubs = 0;
        int activeWorkers = 0;
        long now = System.currentTimeMillis();

        for (WorkerSnapshot w : list) {
            totalMRate += w.mRate();
            totalWeight += w.weight();
            totalAccepted += w.accepted();
            totalAttempts += w.attempts();
            totalGoals += w.goals();
            totalBlocks += w.blocks();
            totalWalls += w.walls();
            if (w.balanceSubs() > balanceSubs) balanceSubs = w.balanceSubs();
            if ("mining".equals(w.state()) && (now - w.updatedAtMs()) < 30_000L) activeWorkers++;
        }

        List<double[]> histCopy;
        synchronized (rateHistory) {
            histCopy = new ArrayList<>(rateHistory);
        }

        Runtime rt = Runtime.getRuntime();
        long heapUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("wallet", walletAddress);
        root.put("uptime_sec", (now - startedAtMs) / 1000L);
        root.put("active_workers", activeWorkers);
        root.put("total_workers", list.size());
        root.put("total_m_rate", totalMRate);
        root.put("total_weight", totalWeight);
        root.put("total_accepted", totalAccepted);
        root.put("total_attempts", totalAttempts);
        root.put("total_goals", totalGoals);
        root.put("total_blocks", totalBlocks);
        root.put("total_walls", totalWalls);
        root.put("balance_subs", balanceSubs);
        root.put("jvm_heap_mb", heapUsedMb);
        root.put("global_avg_size", globalAvgSize);
        root.put("global_shrink_factor", globalShrinkFactor);
        root.put("net_active_mazes", netActiveMazes);
        root.put("net_active_weight", netActiveWeight);
        root.put("net_weight_block", netWeightBlock);
        root.put("net_weight_source", netWeightSource);
        double sharePct = netActiveWeight > 0
                ? Math.min(100.0, (totalWeight * 100.0) / Math.max(netActiveWeight, totalWeight))
                : 0.0;
        root.put("est_share_pct", sharePct);
        root.put("workers", list);
        root.put("history", histCopy);
        try {
            root.put("node_health", MAPPER.readTree(cachedNodeHealthJson));
        } catch (Exception e) {
            root.put("node_health", Map.of());
        }

        byte[] body = MAPPER.writeValueAsBytes(root);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(200, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
    }

    private void handleIndex(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(405, -1);
            ex.close();
            return;
        }
        byte[] body = INDEX_HTML.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        ex.sendResponseHeaders(200, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
    }

    private static final String INDEX_HTML = """
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width,initial-scale=1">
              <title>Munex Miner Dashboard</title>
              <style>
                :root { --bg:#0d1117; --card:#161b22; --border:#30363d; --text:#e6edf3; --muted:#8b949e; --accent:#58a6ff; --green:#3fb950; --yellow:#d29922; --magenta:#bc8cff; --red:#f85149; }
                * { box-sizing:border-box; }
                body { margin:0; padding:20px; background:var(--bg); color:var(--text); font:14px/1.5 ui-monospace,SFMono-Regular,Menlo,Consolas,monospace; }
                .wrap { max-width:1280px; margin:0 auto; }
                header { display:flex; flex-wrap:wrap; justify-content:space-between; align-items:baseline; gap:12px; margin-bottom:18px; border-bottom:1px solid var(--border); padding-bottom:12px; }
                h1 { margin:0; font-size:20px; color:var(--magenta); letter-spacing:0.5px; }
                .sub { color:var(--muted); font-size:12px; }
                .grid { display:grid; grid-template-columns:repeat(auto-fit,minmax(190px,1fr)); gap:12px; margin-bottom:16px; }
                .card { background:var(--card); border:1px solid var(--border); border-radius:8px; padding:12px 14px; }
                .label { color:var(--muted); font-size:11px; text-transform:uppercase; letter-spacing:0.6px; }
                .val { font-size:22px; font-weight:700; margin-top:4px; }
                .small { font-size:12px; color:var(--muted); margin-top:2px; }
                .c-green { color:var(--green); } .c-accent { color:var(--accent); } .c-mag { color:var(--magenta); } .c-yel { color:var(--yellow); }
                .chart-card { background:var(--card); border:1px solid var(--border); border-radius:8px; padding:12px 14px; margin-bottom:16px; }
                svg { width:100%; height:90px; display:block; }
                .viz-panel { display:none; background:var(--card); border:1px solid var(--accent); border-radius:8px; padding:14px; margin-bottom:16px; }
                .viz-panel.open { display:block; }
                .viz-head { display:flex; flex-wrap:wrap; justify-content:space-between; align-items:center; gap:10px; margin-bottom:12px; }
                .viz-grid { display:grid; grid-template-columns:1.25fr 1fr; gap:14px; }
                @media (max-width:860px) { .viz-grid { grid-template-columns:1fr; } }
                .viz-box { background:#0b0f14; border:1px solid var(--border); border-radius:6px; padding:10px; }
                .viz-box canvas { width:100%; height:340px; display:block; cursor:grab; }
                .viz-box canvas:active { cursor:grabbing; }
                .btn { background:#21262d; color:var(--text); border:1px solid var(--border); border-radius:6px; padding:4px 10px; font:12px inherit; cursor:pointer; }
                .btn:hover { border-color:var(--accent); color:var(--accent); }
                .legend { display:flex; gap:14px; font-size:12px; color:var(--muted); align-items:center; flex-wrap:wrap; }
                .dot { display:inline-block; width:9px; height:9px; border-radius:50%; margin-right:5px; }
                table { width:100%; border-collapse:collapse; background:var(--card); border:1px solid var(--border); border-radius:8px; overflow:hidden; }
                th, td { padding:9px 10px; text-align:left; border-bottom:1px solid var(--border); white-space:nowrap; }
                th { color:var(--muted); font-size:11px; text-transform:uppercase; background:#12171e; }
                tbody tr { cursor:pointer; transition:background .1s; }
                tbody tr:hover { background:#1d2430; }
                tbody tr.selected { background:rgba(88,166,255,.12); }
                tr:last-child td { border-bottom:none; }
                .pill { display:inline-block; padding:2px 7px; border-radius:999px; font-size:11px; font-weight:600; }
                .ok { background:rgba(63,185,80,.15); color:var(--green); }
                .warn { background:rgba(210,153,34,.15); color:var(--yellow); }
                .err { background:rgba(248,81,73,.15); color:var(--red); }
                .table-wrap { overflow-x:auto; }
                .tabs { display:flex; gap:8px; margin-bottom:16px; }
                .tab { background:var(--card); color:var(--muted); border:1px solid var(--border); border-radius:6px; padding:7px 14px; font:13px inherit; font-weight:600; cursor:pointer; }
                .tab.active { color:var(--text); border-color:var(--accent); background:rgba(88,166,255,.12); }
                .view { display:none; } .view.active { display:block; }
                .search-bar { display:flex; gap:8px; margin-bottom:14px; }
                .search-bar input { flex:1; background:var(--card); color:var(--text); border:1px solid var(--border); border-radius:6px; padding:8px 12px; font:13px inherit; }
                .search-bar input:focus { outline:none; border-color:var(--accent); }
                .exp-grid { display:grid; grid-template-columns:2fr 1fr; gap:14px; }
                @media (max-width:960px) { .exp-grid { grid-template-columns:1fr; } }
                .detail-box { display:none; background:var(--card); border:1px solid var(--magenta); border-radius:8px; padding:14px; margin-bottom:14px; }
                .detail-box.open { display:block; }
                .kv { display:grid; grid-template-columns:150px 1fr; gap:6px 12px; font-size:12px; word-break:break-all; }
                .kv .k { color:var(--muted); }
                .pager { display:flex; justify-content:space-between; align-items:center; margin-top:10px; }
              </style>
            </head>
            <body>
            <div class="wrap">
              <header>
                <div>
                  <h1>MUNEX JAVA 21 MINER</h1>
                  <div class="sub" id="wallet">Wallet: —</div>
                </div>
                <div class="sub" id="meta">Connecting…</div>
              </header>

              <div class="tabs">
                <button class="tab active" id="tabMiner" onclick="switchTab('miner')">Miner Dashboard</button>
                <button class="tab" id="tabExplorer" onclick="switchTab('explorer')">Block Explorer</button>
              </div>

              <div class="view active" id="viewMiner">

              <div class="grid">
                <div class="card"><div class="label">Combined Rate</div><div class="val c-accent" id="mrate">—</div><div class="small" id="workers">—</div></div>
                <div class="card"><div class="label">Lottery Weight</div><div class="val c-mag" id="weight">—</div><div class="small">Σ (size³ − 125)</div></div>
                <div class="card"><div class="label">Est. Network Share</div><div class="val c-green" id="netShare">—</div><div class="small" id="netMeta">—</div></div>
                <div class="card"><div class="label">Balance</div><div class="val c-green" id="balance">—</div><div class="small" id="blocks">—</div></div>
                <div class="card"><div class="label">Efficiency</div><div class="val c-yel" id="eff">—</div><div class="small" id="goals">—</div></div>
                <div class="card"><div class="label">Local Node</div><div class="val" id="nodeHeight">—</div><div class="small" id="nodeInfo">—</div></div>
              </div>

              <div class="chart-card">
                <div class="label" style="margin-bottom:6px">Combined M/s (recent)</div>
                <svg id="chart" viewBox="0 0 600 90" preserveAspectRatio="none"></svg>
              </div>

              <div class="viz-panel" id="vizPanel">
                <div class="viz-head">
                  <div>
                    <span class="c-accent" style="font-weight:700" id="vizTitle">Live Maze</span>
                    <span class="sub" style="margin-left:10px" id="vizMeta">—</span>
                  </div>
                  <div class="legend">
                    <span><span class="dot" style="background:#3fb950"></span>Miner</span>
                    <span><span class="dot" style="background:#f2cc60"></span>Goal</span>
                    <span><span class="dot" style="background:#f85149"></span>Ghost</span>
                    <span><span class="dot" style="background:#58a6ff"></span>Trail</span>
                    <button class="btn" id="btnAutoZ">Z: Auto</button>
                    <button class="btn" id="btnZDown">Z−</button>
                    <button class="btn" id="btnZUp">Z+</button>
                    <button class="btn" id="btnCloseViz">Close</button>
                  </div>
                </div>
                <div class="viz-grid">
                  <div class="viz-box">
                    <div class="sub" style="margin-bottom:6px">3D Perspective (drag to rotate · scroll to zoom · rendered in your browser)</div>
                    <canvas id="c3d" width="640" height="360"></canvas>
                  </div>
                  <div class="viz-box">
                    <div class="sub" style="margin-bottom:6px" id="sliceLabel">2D Z-Slice</div>
                    <canvas id="c2d" width="380" height="360" style="cursor:default"></canvas>
                  </div>
                </div>
              </div>

              <div class="sub" style="margin-bottom:8px">Click any worker row below to open its live client-side 3D maze visualizer.</div>
              <div class="table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>Worker</th><th>Status</th><th>Maze</th><th>Weight</th><th>M/s</th>
                      <th>Accept %</th><th>Goals</th><th>Blocks</th><th>Walls</th><th>Pace</th><th>Method</th><th>Pos → Goal</th>
                    </tr>
                  </thead>
                  <tbody id="rows"></tbody>
                </table>
              </div>
              </div><!-- /viewMiner -->

              <div class="view" id="viewExplorer">
                <div class="search-bar">
                  <input id="expSearch" placeholder="Search block height (#), block/tx hash, or 0x wallet address…" onkeydown="if(event.key==='Enter') runSearch()">
                  <button class="btn" onclick="runSearch()">Search</button>
                  <button class="btn" onclick="loadExplorer(0)">Refresh</button>
                </div>

                <div class="detail-box" id="expDetail">
                  <div class="viz-head">
                    <span class="c-mag" style="font-weight:700" id="expDetailTitle">Details</span>
                    <button class="btn" onclick="document.getElementById('expDetail').classList.remove('open')">Close</button>
                  </div>
                  <div id="expDetailBody"></div>
                </div>

                <div class="exp-grid">
                  <div>
                    <div class="table-wrap">
                      <table>
                        <thead>
                          <tr><th>Block</th><th>Age</th><th>Winner</th><th>Maze</th><th>Reward</th><th>Txs</th><th>Hash</th></tr>
                        </thead>
                        <tbody id="expBlocks"></tbody>
                      </table>
                    </div>
                    <div class="pager">
                      <button class="btn" id="btnPrevBlk" onclick="loadExplorer(Math.max(0, expOffset - 25))">← Newer</button>
                      <span class="sub" id="expPageInfo">—</span>
                      <button class="btn" id="btnNextBlk" onclick="loadExplorer(expOffset + 25)">Older →</button>
                    </div>
                  </div>
                  <div>
                    <div class="table-wrap">
                      <table>
                        <thead>
                          <tr><th>Top Active Mazes (last 100 blk)</th><th>Size</th><th>Weight</th></tr>
                        </thead>
                        <tbody id="expLeaders"></tbody>
                      </table>
                    </div>
                  </div>
                </div>
              </div><!-- /viewExplorer -->
            </div>
            <script>
              const fmtRate = r => r >= 1e6 ? (r/1e6).toFixed(2)+' MM/s' : r >= 1e3 ? (r/1e3).toFixed(2)+' kM/s' : Math.round(r)+' M/s';
              const fmtUp = s => { const h=Math.floor(s/3600), m=Math.floor((s%3600)/60), sec=s%60; return `${h}h ${String(m).padStart(2,'0')}m ${String(sec).padStart(2,'0')}s`; };
              const drawChart = hist => {
                const svg = document.getElementById('chart');
                if (!hist || hist.length < 2) { svg.innerHTML = ''; return; }
                const vals = hist.map(p => p[1]);
                const max = Math.max(...vals, 1) * 1.1;
                const pts = vals.map((v, i) => `${(i/(vals.length-1))*600},${86 - (v/max)*80}`).join(' ');
                svg.innerHTML = `<polygon fill="rgba(88,166,255,0.14)" points="0,90 ${pts} 600,90"/>`
                              + `<polyline fill="none" stroke="#58a6ff" stroke-width="2" points="${pts}"/>`;
              };

              // --- Client-side 3D + 2D Maze Visualizer ---
              let selectedTag = null;
              let mazeState = null; // {size, rootKey, walls, pos, goal, ghost, growthCount}
              let trail = [];
              let yaw = 0.65, pitch = 0.45, zoom = 1.0;
              let dragging = false, lastX = 0, lastY = 0;
              let autoZ = true, manualZ = 0;
              let vizTimer = null;

              const c3d = document.getElementById('c3d');
              const g3d = c3d.getContext('2d');
              const c2d = document.getElementById('c2d');
              const g2d = c2d.getContext('2d');

              c3d.addEventListener('mousedown', e => { dragging = true; lastX = e.clientX; lastY = e.clientY; });
              window.addEventListener('mouseup', () => dragging = false);
              window.addEventListener('mousemove', e => {
                if (!dragging) return;
                yaw += (e.clientX - lastX) * 0.01;
                pitch = Math.max(-1.4, Math.min(1.4, pitch + (e.clientY - lastY) * 0.01));
                lastX = e.clientX; lastY = e.clientY;
                renderViz();
              });
              c3d.addEventListener('wheel', e => {
                e.preventDefault();
                zoom = Math.max(0.5, Math.min(2.2, zoom * (e.deltaY > 0 ? 0.92 : 1.08)));
                renderViz();
              }, { passive: false });

              document.getElementById('btnAutoZ').onclick = () => {
                autoZ = !autoZ;
                document.getElementById('btnAutoZ').textContent = autoZ ? 'Z: Auto' : 'Z: Manual';
                renderViz();
              };
              document.getElementById('btnZDown').onclick = () => {
                if (!mazeState) return;
                autoZ = false;
                document.getElementById('btnAutoZ').textContent = 'Z: Manual';
                manualZ = Math.max(0, manualZ - 1);
                renderViz();
              };
              document.getElementById('btnZUp').onclick = () => {
                if (!mazeState) return;
                autoZ = false;
                document.getElementById('btnAutoZ').textContent = 'Z: Manual';
                manualZ = Math.min(mazeState.size - 1, manualZ + 1);
                renderViz();
              };
              document.getElementById('btnCloseViz').onclick = () => {
                selectedTag = null;
                mazeState = null;
                trail = [];
                document.getElementById('vizPanel').classList.remove('open');
                if (vizTimer) { clearInterval(vizTimer); vizTimer = null; }
              };

              function selectWorker(tag) {
                if (selectedTag === tag) return;
                selectedTag = tag;
                mazeState = null;
                trail = [];
                autoZ = true;
                document.getElementById('btnAutoZ').textContent = 'Z: Auto';
                document.getElementById('vizPanel').classList.add('open');
                document.getElementById('vizTitle').textContent = 'Live Maze · ' + tag;
                if (vizTimer) clearInterval(vizTimer);
                pollMaze();
                vizTimer = setInterval(pollMaze, 200);
              }

              async function pollMaze() {
                if (!selectedTag) return;
                try {
                  const rk = mazeState ? encodeURIComponent(mazeState.rootKey) : '';
                  const resp = await fetch(`/api/maze?tag=${encodeURIComponent(selectedTag)}&root=${rk}`);
                  if (!resp.ok) return;
                  const d = await resp.json();
                  if (!d.size) return;
                  if (!mazeState || mazeState.rootKey !== d.rootKey) {
                    trail = [];
                    mazeState = { ...d, walls: d.walls || (mazeState ? mazeState.walls : null) };
                  } else {
                    mazeState.pos = d.pos;
                    mazeState.goal = d.goal;
                    mazeState.ghost = d.ghost;
                    mazeState.growthCount = d.growthCount;
                  }
                  if (d.pos) {
                    const last = trail[trail.length - 1];
                    if (!last || last[0] !== d.pos[0] || last[1] !== d.pos[1] || last[2] !== d.pos[2]) {
                      trail.push(d.pos);
                      if (trail.length > 35) trail.shift();
                    }
                    if (autoZ) manualZ = d.pos[2];
                  }
                  document.getElementById('vizMeta').textContent =
                    `${mazeState.size}³ gc=${mazeState.growthCount} · pos=(${d.pos}) · goal=(${d.goal}) · ghost=${d.ghost ? '('+d.ghost+')' : 'none'}`;
                  renderViz();
                } catch (e) {}
              }

              function project(x, y, z, n, w, h) {
                const half = (n - 1) / 2;
                const cx = (x - half) / n, cy = (y - half) / n, cz = (z - half) / n;
                const cyaw = Math.cos(yaw), syaw = Math.sin(yaw);
                const cp = Math.cos(pitch), sp = Math.sin(pitch);
                const x1 = cx * cyaw - cz * syaw;
                const z1 = cx * syaw + cz * cyaw;
                const y2 = cy * cp - z1 * sp;
                const z2 = cy * sp + z1 * cp;
                const scale = Math.min(w, h) * 0.72 * zoom / (1.85 - z2 * 0.55);
                return { sx: w / 2 + x1 * scale, sy: h / 2 - y2 * scale, depth: z2, s: scale / n };
              }

              function renderViz() {
                if (!mazeState || !mazeState.walls) return;
                const { size: n, walls, pos, goal, ghost } = mazeState;
                const activeZ = Math.max(0, Math.min(n - 1, autoZ ? pos[2] : manualZ));

                // --- 3D Canvas ---
                const W = c3d.width, H = c3d.height;
                g3d.fillStyle = '#0b0f14';
                g3d.fillRect(0, 0, W, H);

                // Bounding wireframe cube
                const corners = [[0,0,0],[n-1,0,0],[n-1,n-1,0],[0,n-1,0],[0,0,n-1],[n-1,0,n-1],[n-1,n-1,n-1],[0,n-1,n-1]]
                  .map(c => project(c[0], c[1], c[2], n, W, H));
                const edges = [[0,1],[1,2],[2,3],[3,0],[4,5],[5,6],[6,7],[7,4],[0,4],[1,5],[2,6],[3,7]];
                g3d.strokeStyle = '#30363d';
                g3d.lineWidth = 1;
                g3d.beginPath();
                for (const [a,b] of edges) { g3d.moveTo(corners[a].sx, corners[a].sy); g3d.lineTo(corners[b].sx, corners[b].sy); }
                g3d.stroke();

                // Highlight active Z plane border
                const zc = [[0,0,activeZ],[n-1,0,activeZ],[n-1,n-1,activeZ],[0,n-1,activeZ]].map(c => project(c[0],c[1],c[2],n,W,H));
                g3d.strokeStyle = 'rgba(88,166,255,0.35)';
                g3d.beginPath();
                g3d.moveTo(zc[0].sx, zc[0].sy);
                for (let i=1;i<=4;i++) g3d.lineTo(zc[i%4].sx, zc[i%4].sy);
                g3d.stroke();

                // Subtle wall dots on active Z layer + sparse 3D structure
                g3d.fillStyle = 'rgba(139,148,158,0.18)';
                for (let y = 0; y < n; y++) {
                  for (let x = 0; x < n; x++) {
                    if (walls.charCodeAt((activeZ * n + y) * n + x) === 49) {
                      const p = project(x, y, activeZ, n, W, H);
                      const r = Math.max(1.5, p.s * 0.25);
                      g3d.fillRect(p.sx - r, p.sy - r, r * 2, r * 2);
                    }
                  }
                }

                // Trail
                if (trail.length > 1) {
                  for (let i = 1; i < trail.length; i++) {
                    const p1 = project(trail[i-1][0], trail[i-1][1], trail[i-1][2], n, W, H);
                    const p2 = project(trail[i][0], trail[i][1], trail[i][2], n, W, H);
                    g3d.strokeStyle = `rgba(88,166,255,${0.15 + 0.75 * (i / trail.length)})`;
                    g3d.lineWidth = 2;
                    g3d.beginPath(); g3d.moveTo(p1.sx, p1.sy); g3d.lineTo(p2.sx, p2.sy); g3d.stroke();
                  }
                }

                // Depth-sorted entities
                const ents = [
                  { p: project(goal[0], goal[1], goal[2], n, W, H), col: '#f2cc60', r: 7, glow: 'rgba(242,204,96,0.35)' },
                  { p: project(pos[0], pos[1], pos[2], n, W, H), col: '#3fb950', r: 7, glow: 'rgba(63,185,80,0.4)' }
                ];
                if (ghost) ents.push({ p: project(ghost[0], ghost[1], ghost[2], n, W, H), col: '#f85149', r: 7, glow: 'rgba(248,81,73,0.45)' });
                ents.sort((a,b) => a.p.depth - b.p.depth);
                for (const e of ents) {
                  g3d.fillStyle = e.glow; g3d.beginPath(); g3d.arc(e.p.sx, e.p.sy, e.r * 1.9, 0, Math.PI * 2); g3d.fill();
                  g3d.fillStyle = e.col; g3d.beginPath(); g3d.arc(e.p.sx, e.p.sy, e.r, 0, Math.PI * 2); g3d.fill();
                }

                // --- 2D Z-Slice Canvas ---
                const W2 = c2d.width, H2 = c2d.height;
                g2d.fillStyle = '#0b0f14';
                g2d.fillRect(0, 0, W2, H2);
                const pad = 16;
                const cell = Math.floor(Math.min(W2 - pad*2, H2 - pad*2) / n);
                const ox = Math.floor((W2 - cell * n) / 2);
                const oy = Math.floor((H2 - cell * n) / 2);
                document.getElementById('sliceLabel').textContent = `2D Slice · Z = ${activeZ} / ${n - 1}`;

                for (let y = 0; y < n; y++) {
                  for (let x = 0; x < n; x++) {
                    const isWall = walls.charCodeAt((activeZ * n + y) * n + x) === 49;
                    g2d.fillStyle = isWall ? '#263040' : '#0f141b';
                    g2d.fillRect(ox + x * cell + 1, oy + (n - 1 - y) * cell + 1, cell - 2, cell - 2);
                  }
                }
                const drawMarker2D = (pt, col, label) => {
                  if (!pt) return;
                  const cx = ox + pt[0] * cell + cell / 2;
                  const cy = oy + (n - 1 - pt[1]) * cell + cell / 2;
                  const onLayer = pt[2] === activeZ;
                  g2d.globalAlpha = onLayer ? 1.0 : 0.35;
                  g2d.fillStyle = col;
                  g2d.beginPath(); g2d.arc(cx, cy, Math.max(4, cell * 0.34), 0, Math.PI * 2); g2d.fill();
                  if (!onLayer) {
                    g2d.fillStyle = '#e6edf3';
                    g2d.font = '10px monospace';
                    g2d.fillText(pt[2] > activeZ ? '▲' : '▼', cx - 4, cy + 3);
                  }
                  g2d.globalAlpha = 1.0;
                };
                drawMarker2D(goal, '#f2cc60', 'G');
                drawMarker2D(ghost, '#f85149', 'X');
                drawMarker2D(pos, '#3fb950', 'M');
              }

              async function poll() {
                try {
                  const d = await (await fetch('/api/stats')).json();
                  document.getElementById('wallet').textContent = 'Wallet: ' + (d.wallet || '—');
                  document.getElementById('meta').textContent = `Uptime ${fmtUp(d.uptime_sec)} · JVM Heap ${d.jvm_heap_mb} MiB`;
                  document.getElementById('mrate').textContent = fmtRate(d.total_m_rate || 0);
                  document.getElementById('workers').textContent = `${d.active_workers}/${d.total_workers} workers active`;
                  document.getElementById('weight').textContent = (d.total_weight || 0).toLocaleString();
                  document.getElementById('netShare').textContent = d.net_active_weight > 0 ? '~' + d.est_share_pct.toFixed(1) + '%' : '—';
                  const avgS = d.global_avg_size > 0 ? d.global_avg_size.toFixed(1) + '³' : '—';
                  const shF = d.global_shrink_factor > 0 ? d.global_shrink_factor.toFixed(2) + '×' : '—';
                  document.getElementById('netMeta').textContent = d.net_active_weight > 0
                    ? (d.net_weight_source === 'candidates'
                        ? `${d.net_active_mazes} candidates · net ${(d.net_active_weight).toLocaleString()} · block #${d.net_weight_block}`
                        : `${d.net_active_mazes} active · net ${(d.net_active_weight).toLocaleString()} · avg ${avgS}`)
                    : `avg ${avgS} · shrink ${shF}`;
                  document.getElementById('balance').textContent = ((d.balance_subs || 0)/1e6).toFixed(3) + ' MCX';
                  document.getElementById('blocks').textContent = `${d.total_blocks} blocks signed`;
                  const eff = d.total_attempts > 0 ? (d.total_accepted * 100 / d.total_attempts).toFixed(2) + '%' : '100%';
                  document.getElementById('eff').textContent = eff;
                  document.getElementById('goals').textContent = `${d.total_goals} goals · ${d.total_walls} wall PoWs`;
                  const nh = d.node_health || {};
                  document.getElementById('nodeHeight').textContent = nh.height ? '#' + nh.height : '—';
                  document.getElementById('nodeInfo').textContent = nh.ok ? `peers:${nh.peers} · age:${nh.last_block_age}s · ${nh.producing ? 'producing' : 'syncing'}` : 'offline';
                  drawChart(d.history);
                  const rows = (d.workers || []).map(w => {
                    const acc = w.attempts > 0 ? (w.accepted * 100 / w.attempts).toFixed(1) + '%' : '100%';
                    const cls = w.state === 'mining' ? 'ok' : (w.state === 'reconnecting' ? 'err' : 'warn');
                    const sel = w.tag === selectedTag ? 'selected' : '';
                    return `<tr class="${sel}" onclick="selectWorker('${w.tag}')">
                      <td><b>${w.tag}</b></td>
                      <td><span class="pill ${cls}">${w.state}</span></td>
                      <td>${w.size}³ <span style="color:var(--muted)">gc=${w.growthCount}</span></td>
                      <td>${w.weight.toLocaleString()}</td>
                      <td class="c-accent"><b>${fmtRate(w.mRate)}</b></td>
                      <td>${acc} <span style="color:var(--muted)">(${w.accepted}/${w.attempts})</span></td>
                      <td>${w.goals}</td>
                      <td>${w.blocks}</td>
                      <td>${w.walls}</td>
                      <td>${w.lastPaceSec.toFixed(2)}s</td>
                      <td>${w.lastMethod || '—'}</td>
                      <td style="color:var(--muted)">${w.pos} → ${w.goalPos}</td>
                    </tr>`;
                  }).join('');
                  document.getElementById('rows').innerHTML = rows;
                } catch (e) {}
              }
              // --- Tab Switching & Block Explorer ---
              let expOffset = 0;
              function switchTab(tab) {
                document.getElementById('tabMiner').classList.toggle('active', tab === 'miner');
                document.getElementById('tabExplorer').classList.toggle('active', tab === 'explorer');
                document.getElementById('viewMiner').classList.toggle('active', tab === 'miner');
                document.getElementById('viewExplorer').classList.toggle('active', tab === 'explorer');
                if (tab === 'explorer') loadExplorer(expOffset);
              }
              const fmtAge = ts => {
                const s = Math.max(0, Math.floor(Date.now()/1000 - ts));
                if (s < 60) return s + 's ago';
                if (s < 3600) return Math.floor(s/60) + 'm ago';
                if (s < 86400) return Math.floor(s/3600) + 'h ago';
                return Math.floor(s/86400) + 'd ago';
              };
              async function loadExplorer(offset) {
                expOffset = offset;
                try {
                  const d = await (await fetch(`/api/explorer/blocks?limit=25&offset=${offset}`)).json();
                  if (d.error) return;
                  document.getElementById('expPageInfo').textContent = `Tip #${d.tip} · showing ${offset+1}–${offset+(d.blocks||[]).length}`;
                  document.getElementById('expBlocks').innerHTML = (d.blocks || []).map(b => {
                    const badge = b.is_mine ? ' <span class="pill ok">YOU</span>' : '';
                    const win = (b.winner || '—');
                    const shortWin = win.length > 16 ? win.slice(0,8) + '…' + win.slice(-6) : win;
                    return `<tr onclick="inspectBlock('${b.id}')">
                      <td class="c-accent"><b>#${b.id}</b></td>
                      <td style="color:var(--muted)">${fmtAge(b.ts)}</td>
                      <td>${shortWin}${badge}</td>
                      <td>${b.att_size ? b.att_size + '³' : '—'}</td>
                      <td class="c-green">${((b.reward||0)/1e6).toFixed(2)} MCX</td>
                      <td>${b.tx_count}</td>
                      <td style="color:var(--muted)">${(b.hash||'').slice(0,14)}…</td>
                    </tr>`;
                  }).join('');
                  document.getElementById('expLeaders').innerHTML = (d.leaders || []).map(l => `
                    <tr style="cursor:default">
                      <td style="color:var(--muted)">${l.maze_id}</td>
                      <td><b>${l.size}³</b></td>
                      <td class="c-mag">${l.weight.toLocaleString()}</td>
                    </tr>`).join('');
                } catch (e) {}
              }
              async function inspectBlock(idOrHash) {
                try {
                  const d = await (await fetch(`/api/explorer/block?id=${encodeURIComponent(idOrHash)}`)).json();
                  renderDetail(d);
                } catch (e) {}
              }
              async function runSearch() {
                const q = document.getElementById('expSearch').value.trim();
                if (!q) return;
                try {
                  const d = await (await fetch(`/api/explorer/search?q=${encodeURIComponent(q)}`)).json();
                  renderDetail(d);
                } catch (e) {}
              }
              function renderDetail(d) {
                const box = document.getElementById('expDetail');
                const title = document.getElementById('expDetailTitle');
                const body = document.getElementById('expDetailBody');
                box.classList.add('open');
                if (d.error) { title.textContent = 'Not Found'; body.innerHTML = `<div class="sub">${d.error}</div>`; return; }
                if (d.type === 'block') {
                  title.textContent = `Block #${d.id}`;
                  const att = d.maze_attestation || {};
                  const txs = (d.transactions || []).map(t => `<div>${t.hash.slice(0,14)}… ${t.from.slice(0,10)}… → ${t.to.slice(0,10)}… (${(t.amount/1e6).toFixed(4)} MCX)</div>`).join('') || 'None';
                  body.innerHTML = `<div class="kv">
                    <div class="k">Hash</div><div>${d.hash}</div>
                    <div class="k">Parent Hash</div><div>${d.phash}</div>
                    <div class="k">Timestamp</div><div>${new Date(d.ts*1000).toLocaleString()}</div>
                    <div class="k">Winner Miner</div><div>${d.winner || '—'}</div>
                    <div class="k">Reward Wallet</div><div>${d.reward_wallet || '—'}</div>
                    <div class="k">Reward / Fees</div><div class="c-green">${(d.reward/1e6).toFixed(6)} MCX (fees: ${(d.fees/1e6).toFixed(6)})</div>
                    <div class="k">Maze Attestation</div><div>size=${att.size || '—'}³ · shrink=${Number(d.global_shrink_factor||0).toFixed(3)}×</div>
                    <div class="k">Transactions (${d.tx_count})</div><div>${txs}</div>
                  </div>`;
                } else if (d.type === 'wallet') {
                  title.textContent = `Wallet ${d.wallet}`;
                  const blks = (d.blocks || []).map(b => `<span class="btn" style="margin:2px;display:inline-block" onclick="inspectBlock('${b.id}')">#${b.id}</span>`).join('') || 'None in last 1000 blocks';
                  body.innerHTML = `<div class="kv">
                    <div class="k">Recent Blocks Won</div><div class="c-green">${d.recent_blocks_won} (last 1000 blocks · ${(d.recent_reward_subs/1e6).toFixed(3)} MCX)</div>
                    <div class="k">Recent Blocks</div><div>${blks}</div>
                    <div class="k">Transactions</div><div>${(d.transactions||[]).length} recent tx(s)</div>
                  </div>`;
                } else if (d.type === 'tx') {
                  title.textContent = `Transaction ${d.hash.slice(0,18)}…`;
                  body.innerHTML = `<div class="kv">
                    <div class="k">Hash</div><div>${d.hash}</div>
                    <div class="k">Block</div><div>#${d.block_id}</div>
                    <div class="k">From → To</div><div>${d.from} → ${d.to}</div>
                    <div class="k">Amount / Fee</div><div>${(d.amount/1e6).toFixed(6)} MCX / ${(d.fee/1e6).toFixed(6)} MCX</div>
                    <div class="k">Type / Status</div><div>${d.tx_type} / ${d.status}</div>
                  </div>`;
                }
              }

              poll();
              setInterval(poll, 2000);
            </script>
            </body>
            </html>
            """;
}
