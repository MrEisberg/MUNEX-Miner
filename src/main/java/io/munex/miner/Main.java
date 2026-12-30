package io.munex.miner;

import io.munex.miner.crypto.MinerKey;
import io.munex.miner.net.MinerSession;
import io.munex.miner.net.NodeDiscovery;
import io.munex.miner.util.AnsiLog;
import io.munex.miner.web.DashboardServer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Munex Java 21 PC Miner entry point.
 * Supports multi-node swarms with N workers per node (default 2) on virtual threads
 * sharing a single JVM and R63 local maze cache.
 */
public final class Main {

    private static final int DEFAULT_CHAIN_ID = 6621; // 6621 = testnet, 6620 = mainnet

    public static void main(String[] args) {
        AnsiLog.banner();

        String nodeUrlArg = envOr("MCX_NODE_WS", "");
        String nodesFile = "";
        String registryUrl = envOr("MCX_REGISTRY_URL", NodeDiscovery.DEFAULT_REGISTRY_URL);
        String keyHex = envOr("MCX_MINER_PRIVATE_KEY", "");
        String keyFile = "";
        String walletFile = "";
        String suffix = "";
        int chainId = parseIntOr(System.getenv("MCX_CHAIN_ID"), DEFAULT_CHAIN_ID);
        int powThreads = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        int workersPerNode = 2;
        double targetRps = 16.0;
        long durationSec = 0;
        int webPort = 0;
        String webBind = "0.0.0.0";
        String nodeHealthUrl = "http://127.0.0.1:8085/health";
        String nodeDbPath = "";
        boolean quietMoves = false;
        boolean generate = false;
        boolean saveWallet = true;
        boolean localGen = true;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--url", "-url", "--nodes" -> nodeUrlArg = nextArg(args, ++i, args[i]);
                case "--nodes-file" -> nodesFile = nextArg(args, ++i, "--nodes-file");
                case "--workers-per-node", "--workers" -> workersPerNode = Math.max(1, Integer.parseInt(nextArg(args, ++i, args[i])));
                case "--registry-url" -> registryUrl = nextArg(args, ++i, "--registry-url");
                case "--key", "-key" -> keyHex = nextArg(args, ++i, "--key");
                case "--key-file" -> keyFile = nextArg(args, ++i, "--key-file");
                case "--wallet-file" -> walletFile = nextArg(args, ++i, "--wallet-file");
                case "--suffix" -> suffix = nextArg(args, ++i, "--suffix");
                case "--chain-id" -> chainId = Integer.parseInt(nextArg(args, ++i, "--chain-id"));
                case "--threads" -> powThreads = Math.max(1, Integer.parseInt(nextArg(args, ++i, "--threads")));
                case "--target-rps" -> targetRps = Double.parseDouble(nextArg(args, ++i, "--target-rps"));
                case "--duration" -> durationSec = Long.parseLong(nextArg(args, ++i, "--duration"));
                case "--web-port" -> webPort = Integer.parseInt(nextArg(args, ++i, "--web-port"));
                case "--web-bind" -> webBind = nextArg(args, ++i, "--web-bind");
                case "--node-health-url" -> nodeHealthUrl = nextArg(args, ++i, "--node-health-url");
                case "--node-db" -> nodeDbPath = nextArg(args, ++i, "--node-db");
                case "--quiet" -> quietMoves = true;
                case "--generate" -> generate = true;
                case "--no-save" -> saveWallet = false;
                case "--no-local-gen" -> localGen = false;
                case "--help", "-h" -> { printHelp(); return; }
                default -> {
                    AnsiLog.err("Unknown option: %s (use --help)", args[i]);
                    System.exit(1);
                }
            }
        }

        try {
            if (generate) {
                MinerKey k = MinerKey.generate();
                printNewWallet(k);
                if (saveWallet) {
                    k.saveWalletFile(Path.of("wallet.json"));
                    AnsiLog.ok("saved wallet.json (chmod 600)");
                }
                return;
            }

            if (!nodesFile.isBlank()) {
                List<String> fileNodes = new ArrayList<>();
                for (String line : Files.readAllLines(Path.of(nodesFile), StandardCharsets.UTF_8)) {
                    String s = line.trim();
                    if (!s.isBlank() && !s.startsWith("#")) {
                        fileNodes.add(s);
                    }
                }
                if (!fileNodes.isEmpty()) {
                    nodeUrlArg = nodeUrlArg.isBlank()
                            ? String.join(",", fileNodes)
                            : nodeUrlArg + "," + String.join(",", fileNodes);
                }
            }

            MinerKey baseKey = resolveKey(keyHex, keyFile, walletFile).withSuffix(suffix);
            AnsiLog.info("chain   %d", chainId);
            AnsiLog.info("wallet  %s", baseKey.wallet());
            AnsiLog.info("config  workersPerNode=%d  targetRps=%.1f  powThreads=%d  localGen=%s",
                    workersPerNode, targetRps, powThreads, localGen);

            if (durationSec > 0) {
                long d = durationSec;
                Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "duration-guard");
                    t.setDaemon(true);
                    return t;
                }).schedule(() -> {
                    AnsiLog.warn("duration (%ds) reached — exiting", d);
                    System.exit(0);
                }, d, TimeUnit.SECONDS);
            }

            boolean explicitNodeList = !nodeUrlArg.isBlank();
            List<String> nodes = NodeDiscovery.discover(nodeUrlArg, registryUrl);
            AnsiLog.info("nodes   %s", String.join(", ", nodes));

            DashboardServer dashboard = null;
            if (webPort > 0) {
                dashboard = new DashboardServer(baseKey.wallet(), nodeHealthUrl, nodeDbPath);
                dashboard.start(webBind, webPort);
            }
            final DashboardServer dashRef = dashboard;

            MinerSession.Options opts = new MinerSession.Options(chainId, powThreads, targetRps, localGen, quietMoves);

            if (explicitNodeList) {
                // Multi-node swarm mode: spawn `workersPerNode` miners on EVERY node in the list
                int totalWorkers = nodes.size() * workersPerNode;
                AnsiLog.ok("starting %d miner(s) (%d per node × %d node(s))",
                        totalWorkers, workersPerNode, nodes.size());

                CountDownLatch neverEnds = new CountDownLatch(1);
                for (int nIdx = 0; nIdx < nodes.size(); nIdx++) {
                    final String targetNode = nodes.get(nIdx);
                    final int nodeNum = nIdx + 1;
                    for (int wIdx = 0; wIdx < workersPerNode; wIdx++) {
                        final int workerNum = wIdx + 1;
                        String workerSuffix = (totalWorkers == 1) ? "" : ("_N" + nodeNum + "W" + workerNum);
                        final MinerKey workerMazeKey = baseKey.deriveMazeKey(workerSuffix);
                        // R24: first-time registration requires miner_id to derive from block_signing_pub (workerMazeKey)
                        final MinerKey workerKey = baseKey.withMinerId(workerMazeKey.minerId() + workerSuffix);
                        Thread.ofVirtual()
                                .name("miner-n" + nodeNum + "-w" + workerNum)
                                .start(() -> runPinnedWorker(targetNode, workerKey, workerMazeKey, opts, dashRef));
                        // Stagger registrations slightly so we don't burst the node's registration queue
                        Thread.sleep(250L);
                    }
                }
                neverEnds.await();
            } else {
                // Auto-discovery failover mode: spawn `workersPerNode` miners that fail over across discovered nodes
                AnsiLog.ok("starting %d miner(s) with automatic failover across %d discovered node(s)",
                        workersPerNode, nodes.size());
                CountDownLatch neverEnds = new CountDownLatch(1);
                for (int wIdx = 0; wIdx < workersPerNode; wIdx++) {
                    final int workerNum = wIdx + 1;
                    String workerSuffix = (workersPerNode == 1) ? "" : ("_W" + workerNum);
                    final MinerKey workerMazeKey = baseKey.deriveMazeKey(workerSuffix);
                    final MinerKey workerKey = baseKey.withMinerId(workerMazeKey.minerId() + workerSuffix);
                    final String regUrl = registryUrl;
                    final List<String> initialNodes = List.copyOf(nodes);
                    Thread.ofVirtual()
                            .name("miner-w" + workerNum)
                            .start(() -> runFailoverWorker(initialNodes, regUrl, workerKey, workerMazeKey, opts, dashRef));
                    Thread.sleep(250L);
                }
                neverEnds.await();
            }
        } catch (Exception e) {
            AnsiLog.err("fatal: %s", e.getMessage());
            System.exit(1);
        }
    }

    private static void runPinnedWorker(String targetNode, MinerKey workerKey, MinerKey workerMazeKey,
                                        MinerSession.Options opts, DashboardServer dashboard) {
        AnsiLog.info("[%s] assigned to %s (maze=%s…)", workerKey.minerId(), targetNode, workerMazeKey.publicHex().substring(0, 12));
        while (true) {
            try {
                new MinerSession(targetNode, workerKey, workerMazeKey, opts, dashboard).run();
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                AnsiLog.err("[%s] session ended (%s): %s at %s", shortTag(workerKey.minerId()), targetNode, msg, e.getStackTrace().length > 0 ? e.getStackTrace()[0] : "?");
                AnsiLog.warn("[%s] reconnecting to %s in 3s…", shortTag(workerKey.minerId()), targetNode);
            }
            sleepQuiet(3000L);
        }
    }

    private static void runFailoverWorker(List<String> initialNodes, String registryUrl,
                                          MinerKey workerKey, MinerKey workerMazeKey,
                                          MinerSession.Options opts, DashboardServer dashboard) {
        List<String> nodes = initialNodes;
        int idx = 0;
        while (true) {
            String target = nodes.get(idx);
            try {
                new MinerSession(target, workerKey, workerMazeKey, opts, dashboard).run();
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                AnsiLog.err("[%s] session ended (%s): %s at %s", shortTag(workerKey.minerId()), target, msg, e.getStackTrace().length > 0 ? e.getStackTrace()[0] : "?");
                AnsiLog.warn("[%s] reconnecting in 3s…", shortTag(workerKey.minerId()));
            }
            idx++;
            if (idx >= nodes.size()) {
                idx = 0;
                nodes = NodeDiscovery.discover("", registryUrl);
            }
            sleepQuiet(3000L);
        }
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String shortTag(String minerId) {
        return minerId.length() > 8 ? minerId.substring(minerId.length() - 8) : minerId;
    }

    private static MinerKey resolveKey(String keyHex, String keyFile, String walletFile) throws IOException {
        if (!keyHex.isBlank()) {
            return MinerKey.fromHex(keyHex);
        }
        if (!keyFile.isBlank()) {
            return MinerKey.fromHex(Files.readString(Path.of(keyFile), StandardCharsets.UTF_8));
        }
        if (!walletFile.isBlank()) {
            return MinerKey.fromWalletFile(Path.of(walletFile));
        }
        Path defaultWallet = Path.of("wallet.json");
        if (Files.exists(defaultWallet)) {
            return MinerKey.fromWalletFile(defaultWallet);
        }
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        System.out.println(AnsiLog.YELLOW + "No wallet.json found." + AnsiLog.RESET);
        System.out.println("  1) Generate a new wallet and save wallet.json");
        System.out.println("  2) Paste an existing 64-hex private key");
        System.out.print(AnsiLog.CYAN + "Choose [1]: " + AnsiLog.RESET);
        String choice = in.readLine();
        if ("2".equals(choice != null ? choice.trim() : "")) {
            System.out.print(AnsiLog.CYAN + "Private key (64 hex chars): " + AnsiLog.RESET);
            String raw = in.readLine();
            MinerKey k = MinerKey.fromHex(raw);
            k.saveWalletFile(defaultWallet);
            AnsiLog.ok("saved wallet.json (chmod 600)");
            return k;
        }
        MinerKey k = MinerKey.generate();
        printNewWallet(k);
        k.saveWalletFile(defaultWallet);
        AnsiLog.ok("saved wallet.json (chmod 600)");
        return k;
    }

    private static void printNewWallet(MinerKey k) {
        System.out.println();
        System.out.println(AnsiLog.GREEN + AnsiLog.BOLD + "=== New Munex / MCX Miner Wallet ===" + AnsiLog.RESET);
        System.out.println("  Private Key : " + AnsiLog.RED + k.privHex() + AnsiLog.RESET);
        System.out.println("  Public Key  : " + k.publicHex());
        System.out.println("  Wallet      : " + AnsiLog.CYAN + k.wallet() + AnsiLog.RESET);
        System.out.println("  Miner ID    : " + AnsiLog.MAGENTA + k.minerId() + AnsiLog.RESET);
        System.out.println(AnsiLog.RED + "  Keep the private key secret." + AnsiLog.RESET + "\n");
    }

    private static void printHelp() {
        System.out.println("""
                Usage: java -jar target/munex-miner.jar [options]

                Options:
                  --nodes <a,b,...>       Comma-separated node hosts or ws:// URLs (spawns N miners per node)
                  --nodes-file <path>     File with one node host/URL per line (# comments ignored)
                  --workers-per-node <n>  Miners to spawn per node (default: 2; alias: --workers)
                  --url <ws://...>        Alias for --nodes
                  --registry-url <url>    Node registry URL (used when --nodes is omitted)
                  --key <hex>             32-byte secp256k1 private key (or MCX_MINER_PRIVATE_KEY)
                  --key-file <path>       File containing 64-hex private key
                  --wallet-file <path>    wallet.json file (default: ./wallet.json)
                  --suffix <str>          Optional base miner ID suffix
                  --chain-id <id>         Chain ID (6621=testnet, 6620=mainnet; or MCX_CHAIN_ID)
                  --threads <n>           Wall-hit PoW worker threads
                  --target-rps <float>    Target request rate/sec per miner (default: 16.0)
                  --duration <sec>        Exit after N seconds
                  --generate              Generate a new wallet and exit
                  --no-save               With --generate, do not write wallet.json
                  --no-local-gen          Disable R63 local maze generation
                  --web-port <port>       Enable web dashboard on this port (off by default)
                  --web-bind <addr>       Dashboard bind address (default: 0.0.0.0 — use 127.0.0.1!)
                  --node-health-url <url> Local node health URL for dashboard (default: http://127.0.0.1:8085/health)
                  --node-db <path>        Local node microcore.db for dashboard Block Explorer
                  --quiet                 Suppress per-move log lines
                """);
    }

    private static String nextArg(String[] args, int idx, String flag) {
        if (idx >= args.length) throw new IllegalArgumentException("Missing value for " + flag);
        return args[idx];
    }

    private static String envOr(String name, String fallback) {
        String v = System.getenv(name);
        return (v != null && !v.isBlank()) ? v : fallback;
    }

    private static int parseIntOr(String v, int fallback) {
        if (v == null || v.isBlank()) return fallback;
        try { return Integer.parseInt(v.trim()); } catch (NumberFormatException e) { return fallback; }
    }
}
