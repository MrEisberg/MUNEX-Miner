# Munex Java 21 PC Miner

High-performance Java 21 implementation of the Munex Proof-of-Game (`MCXPOGMOVEV1`) miner with feature parity against the Python reference miner and significantly higher effective throughput than the official Go miner.

## Key Features
- **Adaptive pacing** (default `--target-rps 16` per miner) with a rolling 60s budget guard, wall-hit cost scaling, and AIMD backoff (vs. the Go miner's hardcoded `300 ms` / `3.3 req/s` cap).
- **Exact-ghost lookahead + cached BFS goal-distance field** (`SmartPlanner`) with plan commitment and survival fallback so mazes keep growing instead of shrinking on ghost catches.
- **R63 local maze generation** (`ConsensusRng` Keccak-256 + local 2-step articulation fast path + bidirectional BFS + LRU cache), cutting large-maze generation from ~45s in Python to ~1s on JVM.
- **Sparse & dense wire decoding** (`{"open": [...]}` and 3D JSON arrays) + `sealed_walls` / `opened_walls` support.
- **Hardware-accelerated SHA-256** (JVM SHA-NI intrinsics) for registration memory challenges and multi-threaded `wall_hit` PoW.
- **BIP-62 low-S `secp256k1` signing** (RFC 6979 deterministic ECDSA) + Ethereum-style Keccak-256 wallet derivation.
- **Embedded web dashboard** (opt-in, `--web-port`): live worker/height/accept-rate stats, estimated network share, block explorer, and a 3D/2D maze visualizer — no extra daemon or dependencies.

## Build
```bash
mvn package
```
Produces a self-contained fat JAR at `target/munex-miner.jar`.

## Usage
```bash
# Generate a new wallet (saves chmod 600 wallet.json)
java -jar target/munex-miner.jar --generate

# Start mining (spawns 2 miners with automatic failover across discovered nodes)
java -jar target/munex-miner.jar

# Multi-node swarm: spawns 2 miners per node (6 miners total, 1 JVM, shared maze cache)
java -jar target/munex-miner.jar \
  --nodes munex.smchuzza.tech,62.83.173.198,munexseed1.duckdns.org \
  --workers-per-node 2

# Or load node list from a file (one host/URL per line)
java -jar target/munex-miner.jar --nodes-file nodes.txt

# With the web dashboard on http://127.0.0.1:8090
java -jar target/munex-miner.jar --nodes 127.0.0.1 --workers-per-node 16 \
  --web-port 8090 --web-bind 127.0.0.1
```

## Web Dashboard

Enable with `--web-port <port>` (off by default), then open `http://127.0.0.1:8090`:

- **Live stats**: workers, chain height, accept rate, throughput (kM/s), estimated network share.
- **Block Explorer** tab: recent blocks, block detail, and search — backed by read-only queries against the node's `microcore.db`, so pass `--node-db /path/to/microcore.db` (and optionally `--node-health-url http://127.0.0.1:8085/health`) when the node runs on the same machine. Without `--node-db`, mining and stats still work; explorer/maze views have no chain data.
- **Maze visualizer**: client-side 3D perspective + 2D Z-slice view of your miners' mazes.
- **Machine-readable endpoints**: `/api/stats`, `/api/explorer/blocks`, `/api/explorer/block`, `/api/explorer/search`, `/api/maze`, `/health`, `/metrics`.

> **Security:** `--web-bind` defaults to `0.0.0.0`. The dashboard has no authentication — bind it to `127.0.0.1` (as above) unless it sits behind a LAN-only reverse proxy or firewall. Never expose it directly to the internet.

## Downloads (GitHub Releases)

Tagged releases publish, built in CI from this source:

- `munex-miner.jar` — portable fat JAR, needs Java 21+: `java -jar munex-miner.jar --help`
- `munex-miner-windows-x64.zip` — portable Windows build with bundled runtime (no Java install, no installer): unzip anywhere and run `munex-miner\munex-miner.exe --help`. It is unsigned, so Windows SmartScreen may warn on first run; verify the checksum first.
- `SHA256SUMS.txt` — verify downloads with `sha256sum -c SHA256SUMS.txt` (Linux/macOS) or `Get-FileHash` (PowerShell).

Your wallet stays local: the miner generates/loads `wallet.json` (chmod 600) on your machine and never uploads it. Keep it secret and backed up.
