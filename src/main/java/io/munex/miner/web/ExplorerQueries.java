package io.munex.miner.web;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * On-demand read-only SQLite queries against {@code microcore.db} for the embedded Block Explorer.
 * Zero idle CPU/RAM: only executes when the user opens the Explorer tab or searches.
 */
public final class ExplorerQueries {

    private ExplorerQueries() {}

    public static String recentBlocks(String dbPath, int limit, int offset, String myWallet) {
        String py = """
                import sqlite3, json, sys
                db, lim, off, myw = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), sys.argv[4].lower()
                c = sqlite3.connect('file:' + db + '?mode=ro', uri=True, timeout=2)
                total = c.execute('SELECT COALESCE(MAX(id), 0) FROM blocks').fetchone()[0]
                rows = c.execute(
                    'SELECT id, ts, hash, reward, total_fees, tx_count, miners, finalized, proof '
                    'FROM blocks ORDER BY id DESC LIMIT ? OFFSET ?', (lim, off)
                ).fetchall()
                blocks = []
                for r in rows:
                    bid, ts, h, rew, fees, txc, miners, fin, proof_s = r
                    att_size = 0
                    rw = ''
                    try:
                        p = json.loads(proof_s or '{}')
                        rw = str(p.get('reward_wallet') or '')
                        att = p.get('maze_attestation') or {}
                        att_size = int(att.get('size') or 0)
                    except Exception:
                        pass
                    blocks.append({
                        'id': bid, 'ts': ts, 'hash': h, 'reward': rew, 'fees': fees,
                        'tx_count': txc, 'winner': miners, 'reward_wallet': rw,
                        'att_size': att_size, 'finalized': bool(fin),
                        'is_mine': bool(myw and rw.lower() == myw)
                    })
                top_w = c.execute(
                    'SELECT maze_id, last_size, last_block FROM maze_attestations '
                    'WHERE last_size > 5 AND last_block >= ? ORDER BY last_size DESC, last_block DESC LIMIT 20',
                    (max(0, total - 100),)
                ).fetchall()
                leaders = [{'maze_id': r[0][:14] + '…', 'size': r[1], 'weight': r[1]**3 - 125, 'last_block': r[2]} for r in top_w]
                print(json.dumps({'tip': total, 'blocks': blocks, 'leaders': leaders}))
                """;
        return runPython(py, dbPath, Integer.toString(limit), Integer.toString(offset), myWallet != null ? myWallet : "");
    }

    public static String blockDetail(String dbPath, String idOrHash) {
        String py = """
                import sqlite3, json, sys
                db, q = sys.argv[1], sys.argv[2].strip()
                c = sqlite3.connect('file:' + db + '?mode=ro', uri=True, timeout=2)
                if q.isdigit():
                    r = c.execute('SELECT id, ts, phash, hash, merkle_root, reward, total_fees, tx_count, miners, version, finalized, proof FROM blocks WHERE id=?', (int(q),)).fetchone()
                else:
                    r = c.execute('SELECT id, ts, phash, hash, merkle_root, reward, total_fees, tx_count, miners, version, finalized, proof FROM blocks WHERE hash=?', (q,)).fetchone()
                if not r:
                    print(json.dumps({'error': 'Block not found'}))
                    sys.exit(0)
                bid, ts, ph, h, mr, rew, fees, txc, miners, ver, fin, proof_s = r
                proof = {}
                try: proof = json.loads(proof_s or '{}')
                except Exception: pass
                txs = c.execute(
                    'SELECT tx_hash, from_wallet, to_wallet, amount, fee, timestamp, tx_type, status FROM transactions WHERE block_id=?',
                    (bid,)
                ).fetchall()
                tx_list = [{'hash': t[0], 'from': t[1], 'to': t[2], 'amount': t[3], 'fee': t[4], 'ts': t[5], 'type': t[6], 'status': t[7]} for t in txs]
                print(json.dumps({
                    'type': 'block',
                    'id': bid, 'ts': ts, 'phash': ph, 'hash': h, 'merkle_root': mr,
                    'reward': rew, 'fees': fees, 'tx_count': txc, 'winner': miners,
                    'version': ver, 'finalized': bool(fin),
                    'reward_wallet': proof.get('reward_wallet', ''),
                    'maze_attestation': proof.get('maze_attestation', {}),
                    'global_shrink_factor': proof.get('global_shrink_factor', 0),
                    'transactions': tx_list
                }))
                """;
        return runPython(py, dbPath, idOrHash);
    }

    public static String search(String dbPath, String query) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return "{\"error\":\"Empty query\"}";
        if (q.matches("\\d+")) {
            return blockDetail(dbPath, q);
        }
        String py = """
                import sqlite3, json, sys
                db, q = sys.argv[1], sys.argv[2].strip()
                c = sqlite3.connect('file:' + db + '?mode=ro', uri=True, timeout=2)
                if q.lower().startswith('0x') and len(q) >= 40:
                    wl = q.lower()
                    rows = c.execute(
                        'SELECT id, ts, hash, reward, miners, proof FROM blocks ORDER BY id DESC LIMIT 1000'
                    ).fetchall()
                    won = []
                    total_rew = 0
                    for r in rows:
                        try:
                            p = json.loads(r[5] or '{}')
                            if str(p.get('reward_wallet') or '').lower() == wl:
                                won.append({'id': r[0], 'ts': r[1], 'hash': r[2], 'reward': r[3], 'winner': r[4]})
                                total_rew += int(r[3] or 0)
                        except Exception:
                            pass
                    txs = c.execute(
                        'SELECT tx_hash, from_wallet, to_wallet, amount, fee, block_id, timestamp, tx_type FROM transactions '
                        'WHERE lower(from_wallet)=? OR lower(to_wallet)=? ORDER BY timestamp DESC LIMIT 25', (wl, wl)
                    ).fetchall()
                    tx_list = [{'hash': t[0], 'from': t[1], 'to': t[2], 'amount': t[3], 'fee': t[4], 'block_id': t[5], 'ts': t[6], 'type': t[7]} for t in txs]
                    print(json.dumps({
                        'type': 'wallet', 'wallet': q, 'recent_blocks_won': len(won),
                        'recent_reward_subs': total_rew, 'blocks': won[:25], 'transactions': tx_list
                    }))
                    sys.exit(0)
                # Try block hash
                b = c.execute('SELECT id FROM blocks WHERE hash=?', (q,)).fetchone()
                if b:
                    print(json.dumps({'type': 'redirect_block', 'id': b[0]}))
                    sys.exit(0)
                # Try tx hash
                t = c.execute('SELECT tx_hash, from_wallet, to_wallet, amount, fee, block_id, timestamp, tx_type, status FROM transactions WHERE tx_hash=?', (q,)).fetchone()
                if t:
                    print(json.dumps({'type': 'tx', 'hash': t[0], 'from': t[1], 'to': t[2], 'amount': t[3], 'fee': t[4], 'block_id': t[5], 'ts': t[6], 'tx_type': t[7], 'status': t[8]}))
                    sys.exit(0)
                print(json.dumps({'error': 'No block, tx, or wallet found for: ' + q}))
                """;
        String res = runPython(py, dbPath, q);
        if (res.contains("\"redirect_block\"")) {
            return blockDetail(dbPath, q);
        }
        return res;
    }

    private static String runPython(String script, String... args) {
        try {
            String[] cmd = new String[3 + args.length];
            cmd[0] = "python3";
            cmd[1] = "-c";
            cmd[2] = script;
            System.arraycopy(args, 0, cmd, 3, args.length);
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            if (p.waitFor(4, TimeUnit.SECONDS) && p.exitValue() == 0) {
                return new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            }
            p.destroyForcibly();
        } catch (Exception e) {
            return "{\"error\":\"" + e.getMessage() + "\"}";
        }
        return "{\"error\":\"Query timeout\"}";
    }
}
