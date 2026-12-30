# Munex Java 21 PC Miner

[![Build and Release](https://github.com/MrEisberg/MUNEX-Miner/actions/workflows/build-release.yml/badge.svg)](https://github.com/MrEisberg/MUNEX-Miner/actions/workflows/build-release.yml)

High-performance Java 21 miner for **Munex (MCX) Proof-of-Game** (`MCXPOGMOVEV1`/`MCXPOGMOVEV2`): your miners navigate 3D mazes over a WebSocket connection to a Munex node, racing a ghost to the goal — bigger mazes, more lottery weight. This implementation has feature parity with the Python reference miner, significantly higher effective throughput than the official Go miner, and an embedded web dashboard with block explorer and maze visualizer.

Defaults to the **testnet** (`--chain-id 6621`); pass `--chain-id 6620` for mainnet.

## Downloads

Grab a build from [GitHub Releases](https://github.com/MrEisberg/MUNEX-Miner/releases) — everything is built in CI from this source:

| Asset | What it is |
|---|---|
| `munex-miner.jar` | Portable fat JAR for any OS with **Java 21+**: `java -jar munex-miner.jar --help` |
| `munex-miner-windows-x64.zip` | Portable Windows build with bundled runtime — no Java install, no installer. Unzip anywhere and run `munex-miner\munex-miner.exe --help` |
| `SHA256SUMS.txt` | Verify downloads: `sha256sum -c SHA256SUMS.txt` (Linux/macOS) or `Get-FileHash` (PowerShell) |

The Windows build is unsigned, so SmartScreen may warn on first run — verify the checksum, then decide. Your wallet never leaves your machine: the miner generates/loads a local `wallet.json` (chmod 600) and never uploads it.

## Quick Start

```bash
# 1. Generate a wallet (prints your keys once, saves wallet.json chmod 600)
java -jar munex-miner.jar --generate

# 2. Start mining — 2 workers, automatic node discovery + failover
java -jar munex-miner.jar

# 3. Or pin workers to specific nodes (here: your own local node, 16 workers, dashboard on)
java -jar munex-miner.jar --nodes 127.0.0.1 --workers-per-node 16 \
  --web-port 8090 --web-bind 127.0.0.1
# then open http://127.0.0.1:8090
```

On first run without a wallet, the miner prompts you to generate one or paste an existing 64-hex private key. **Back up `wallet.json` / your private key** — losing it means losing the wallet and your miners' maze progress identity.

## How It Works

- **Workers & modes.** Each worker is a virtual thread with its own deterministically derived maze/block-signing key (same wallet, distinct maze identity that survives restarts). With `--nodes`/`--nodes-file`, workers are *pinned*: `--workers-per-node` miners spawn on **every** listed node (swarm mode, one JVM, shared maze cache). Without a node list, workers *fail over* across nodes discovered from the registry (with hardcoded seed fallbacks), re-discovering when the list is exhausted. Sessions reconnect automatically after 3 s.
- **SmartPlanner.** Exact-ghost lookahead planner: normal moves are O(1) gradient steps on a cached BFS goal-distance field; when the ghost closes in, a joint `(miner, ghost, accumulator)` A* search with plan commitment finds a safe route, falling back to a ghost-maximizing survival move. Includes self-healing recovery moves for out-of-bounds goals / walled-in spawns after block imports, so mazes keep growing instead of shrinking on ghost catches.
- **R63 local maze generation.** Bit-exact port of the node's deterministic maze generation (`ConsensusRng` Keccak-256, articulation fast path, bidirectional BFS over flat arrays, LRU cache with single-flight dedup). Giant mazes (size 40–52) generate in ~0.5–2 s instead of ~45 s in Python. Handles `draw_challenge` (GIVE-CHECK) frames with strict validation. Disable with `--no-local-gen` to use node-supplied mazes only.
- **Adaptive pacing.** Keeps each miner safely under the node's 1200 req/60 s WebSocket limit: rolling 60 s budget guard, wall-hit cost scaling, AIMD backoff on rejects/rate-limits. Default target 16 req/s per miner (`--target-rps`), vs. the Go miner's hardcoded 3.3 req/s cap.
- **Crypto.** BIP-62 low-S `secp256k1` signing (RFC 6979 deterministic ECDSA), Ethereum-style Keccak-256 wallet derivation, canonical JSON matching Python/Go byte-for-byte, hardware-accelerated SHA-256 (JVM SHA-NI intrinsics) for registration memory challenges and multi-threaded `wall_hit` PoW.
- **Epoch maze mutation (MUTATION-13800).** Bit-exact port of the node's frozen epoch maze: every 16 accepted moves the maze mutates deterministically (seeded xorshift64* keyed by maze seed, entropy block hash, epoch, growthcount, protected z-level). The miner rebuilds the exact frozen maze from the attested `mut_*` fields, plans on it instead of the base maze, signs moves as `MCXPOGMOVEV2` binding `mut_epoch` + entropy height, and forgets wall-hit-learned walls at epoch rollover (closures revert). Falls back to exact V1 signing when the node attests no epoch state.
- **Wire protocol.** Full MOVEV1/V2 session: registration (incl. R24 `takeover_sig`), memory challenge, sparse (`{"open": [...]}`) and dense maze decoding, `sealed_walls`/`opened_walls`, move acks with nonce resync, block production/signing, heartbeats and balance telemetry.

## Web Dashboard

Opt-in via `--web-port <port>` (off by default), served by the JDK's built-in HTTP server — no extra daemon or dependencies:

- **Live stats**: per-worker state, chain height, accept rate, throughput (kM/s), lottery weight `Σ (size³ − 125)`, estimated network share (polled from the node's `/metrics`).
- **Block Explorer** tab: recent blocks, block detail, search. Backed by on-demand **read-only** queries against the node's `microcore.db` — pass `--node-db /path/to/microcore.db` (and optionally `--node-health-url`, default `http://127.0.0.1:8085/health`) when a node runs on the same machine. Note: explorer queries shell out to `python3` for SQLite access, so that tab needs Python 3 on the host; mining, stats, and the maze view work without it.
- **Maze visualizer**: client-side 3D perspective + 2D Z-slice rendering of your miners' live mazes in the browser.
- **Endpoints**: `/api/stats`, `/api/explorer/blocks`, `/api/explorer/block`, `/api/explorer/search`, `/api/maze`, `/health`, `/metrics`.

> **Security:** `--web-bind` defaults to `0.0.0.0` and the dashboard has **no authentication**. Bind it to `127.0.0.1` unless it sits behind a LAN-only reverse proxy or firewall. Never expose it directly to the internet.

## Options

| Flag | Default | Description |
|---|---|---|
| `--nodes <a,b,...>` | — | Comma-separated node hosts or `ws://` URLs; spawns workers on **every** node (alias `--url`) |
| `--nodes-file <path>` | — | File with one node host/URL per line (`#` comments ignored) |
| `--workers-per-node <n>` | `2` | Workers per node (alias `--workers`) |
| `--registry-url <url>` | Munex registry | Node registry for auto-discovery/failover mode |
| `--wallet-file <path>` | `./wallet.json` | Wallet file to load |
| `--key-file <path>` | — | File containing a 64-hex private key |
| `--key <hex>` | — | Private key directly (visible in shell history/`ps` — prefer wallet/key file) |
| `--suffix <str>` | — | Base miner ID suffix |
| `--chain-id <id>` | `6621` | `6621` testnet, `6620` mainnet |
| `--target-rps <float>` | `16.0` | Target request rate/sec per miner |
| `--threads <n>` | cores/2 | Wall-hit PoW worker threads |
| `--web-port <port>` | off | Enable dashboard on this port |
| `--web-bind <addr>` | `0.0.0.0` | Dashboard bind address (use `127.0.0.1`!) |
| `--node-health-url <url>` | `http://127.0.0.1:8085/health` | Local node health endpoint for dashboard metrics |
| `--node-db <path>` | — | Local node `microcore.db` for the Block Explorer |
| `--quiet` | off | Suppress per-move log lines |
| `--duration <sec>` | — | Exit after N seconds (benchmarking) |
| `--generate` | — | Generate a new wallet and exit |
| `--no-save` | off | With `--generate`, do not write `wallet.json` |
| `--no-local-gen` | off | Disable R63 local maze generation |
| `--help` | — | Show usage |

Environment variables: `MCX_NODE_WS` (node list), `MCX_REGISTRY_URL`, `MCX_MINER_PRIVATE_KEY`, `MCX_CHAIN_ID`. CLI flags win over env.

## Examples

```bash
# Multi-node swarm: 2 workers on each of 3 nodes (6 total, 1 JVM, shared maze cache)
java -jar munex-miner.jar \
  --nodes munex.smchuzza.tech,62.83.173.198,munexseed1.duckdns.org \
  --workers-per-node 2

# Node list from file
java -jar munex-miner.jar --nodes-file nodes.txt

# Local node + dashboard + explorer (node and miner on the same machine)
java -jar munex-miner.jar --nodes 127.0.0.1 --workers-per-node 16 --target-rps 19.2 \
  --web-port 8090 --web-bind 127.0.0.1 \
  --node-health-url http://127.0.0.1:8085/health \
  --node-db /path/to/microcore.db --quiet
```

## Build From Source

Requires **JDK 21+** and Maven:

```bash
mvn package        # tests + self-contained fat JAR at target/munex-miner.jar
mvn test           # 12 parity tests vs. the Python reference (golden vectors)
```

Only two runtime dependencies (BouncyCastle, Jackson); JUnit 5 for tests. CI builds the JAR and the portable Windows zip on every push; pushing a `v*` tag publishes a GitHub Release with checksums.

## Architecture

| Package | Contents |
|---|---|
| `io.munex.miner` | `Main` — CLI, wallet resolution, swarm/failover worker spawning on virtual threads |
| `io.munex.miner.crypto` | `MinerKey` (secp256k1 identity, maze-key derivation), `PoWSolver` (memory challenge + wall-hit PoW), `CanonicalJson` |
| `io.munex.miner.maze` | `Maze`/`Point3`, `MazeGenerator` (R63 local generation + draw challenge), `SmartPlanner` (ghost lookahead) |
| `io.munex.miner.net` | `MinerSession` (MOVEV1/V2 WebSocket protocol), `AdaptivePacer`, `NodeDiscovery` |
| `io.munex.miner.web` | `DashboardServer` (embedded dashboard/explorer/visualizer), `ExplorerQueries` (read-only SQLite) |
| `io.munex.miner.util` | `AnsiLog` — coloured terminal logging + periodic status box |

## Troubleshooting

- **"No wallet.json found" prompt in a service/container:** generate one first (`--generate`) or pass `--wallet-file` / `MCX_MINER_PRIVATE_KEY`; the interactive prompt needs a TTY.
- **Rate-limit rejects / falling accept rate:** lower `--target-rps` or workers per node; the pacer backs off automatically, but a saturated node stays saturated.
- **Explorer tab empty:** `--node-db` not set, path wrong, or `python3` missing on the host. Mining is unaffected.
- **Dashboard unreachable from another machine:** it's bound to `127.0.0.1` (good) — use an SSH tunnel or LAN-only reverse proxy instead of widening the bind.
- **Windows SmartScreen warning:** the portable build is unsigned; verify `SHA256SUMS.txt` and run anyway if it matches.

## Security Notes

- `wallet.json` contains your private key. It is written chmod 600, never uploaded, and gitignored in this repo — keep it that way in yours.
- Prefer `--wallet-file`/`--key-file` over `--key` (shell history, process lists).
- The dashboard is unauthenticated; treat `--web-bind` accordingly (see above).
