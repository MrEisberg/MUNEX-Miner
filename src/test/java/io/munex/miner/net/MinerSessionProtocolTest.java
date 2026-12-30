package io.munex.miner.net;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.munex.miner.crypto.MinerKey;
import io.munex.miner.maze.Maze;
import io.munex.miner.maze.MazeGenerator;
import io.munex.miner.maze.MazeMutation;
import io.munex.miner.maze.Point3;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Protocol state-machine regression tests verifying parity with Munex-node (node.py)
 * across wall_hit_solved, maze_state, rejected maze_move_ack, and goal vs ghost catches.
 */
class MinerSessionProtocolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HexFormat HEX = HexFormat.of();

    private static MinerSession newSession() {
        MinerKey key = MinerKey.fromHex("0000000000000000000000000000000000000000000000000000000000000001");
        MinerSession.Options opts = new MinerSession.Options(6621, 1, 16.0, true, true);
        return new MinerSession("ws://127.0.0.1:8080", key, key, opts, null);
    }

    private static ObjectNode sparseWire(Maze m) {
        ObjectNode wire = MAPPER.createObjectNode();
        wire.put("size", m.size());
        ArrayNode open = wire.putArray("open");
        for (int z = 0; z < m.size(); z++) {
            for (int y = 0; y < m.size(); y++) {
                for (int x = 0; x < m.size(); x++) {
                    if (m.isOpen(x, y, z)) {
                        ArrayNode c = open.addArray();
                        c.add(x).add(y).add(z);
                    }
                }
            }
        }
        return wire;
    }

    @Test
    void wallHitSolvedDoesNotDoubleMutateOrCorruptBaseMaze() throws Exception {
        MinerSession session = newSession();
        int size = 8;
        String seed = "11".repeat(32);
        String entHash = "22".repeat(32);
        MazeGenerator.GeneratedMaze gen = MazeGenerator.generatePure(seed, size, 500_000);
        String expectedBaseWalls = gen.toMutableMaze().encodeWallsString();

        ObjectNode init = MAPPER.createObjectNode();
        init.put("type", "maze_init");
        init.put("size", size);
        init.put("maze_root", gen.mazeRoot());
        init.put("seed_hex", seed);
        init.put("density_ppm", 500_000);
        init.put("turb_ppm", 0);
        init.put("growthcount", 5);
        init.put("movenonce", 16);
        init.putArray("start").add(0).add(0).add(0);
        init.putArray("goal").add(7).add(7).add(7);
        init.put("mut_epoch", 1);
        init.put("mut_entropy_height", 14000);
        init.put("mut_entropy_hash", entHash);
        init.put("mut_protected_z", 0);
        init.putArray("mut_start_pos").add(0).add(0).add(0);
        session.handleMazeInit(init);

        // Compute the exact frozen maze that node.py sends in wall_hit_solved
        MazeMutation.EpochState epState = new MazeMutation.EpochState(1, 14000, entHash, 0, new Point3(0, 0, 0));
        Maze nodeFrozen = MazeMutation.frozenMaze(gen.walls(), size, seed, epState, 5);
        String expectedFrozenWalls = nodeFrozen.encodeWallsString();

        // Simulate wall_hit_solved carrying the frozen maze (no seed_hex, no maze_root)
        ObjectNode solved = MAPPER.createObjectNode();
        solved.put("type", "wall_hit_solved");
        solved.put("accepted", true);
        solved.put("size", size);
        solved.put("movenonce", 16);
        solved.put("growthcount", 5);
        solved.putArray("position").add(0).add(0).add(0);
        solved.putArray("goal").add(7).add(7).add(7);
        solved.put("mut_epoch", 1);
        solved.put("mut_entropy_height", 14000);
        solved.put("mut_entropy_hash", entHash);
        solved.put("mut_protected_z", 0);
        solved.putArray("mut_start_pos").add(0).add(0).add(0);
        solved.set("maze", sparseWire(nodeFrozen));
        session.handleWallSolved(solved);

        // Base maze must remain untouched, and effectiveMaze must equal nodeFrozen (not double-mutated)
        assertEquals(expectedBaseWalls, session.baseMaze().encodeWallsString(),
                "wall_hit_solved must not overwrite base maze with frozen maze");
        assertEquals(expectedFrozenWalls, session.effectiveMaze().encodeWallsString(),
                "effectiveMaze must match single-mutated node frozen maze");
    }

    @Test
    void rejectedMoveAckRollsBackNonceAndAdoptsResyncState() throws Exception {
        MinerSession session = newSession();
        session.setMoveNonceForTest(32); // optimistic increment before send

        // Case 1: mut_epoch_mismatch carries top-level rejected movenonce=32, state.movenonce=31
        ObjectNode mutErr = MAPPER.createObjectNode();
        mutErr.put("type", "maze_move_ack");
        mutErr.put("success", false);
        mutErr.put("message", "Mutation epoch mismatch");
        mutErr.put("movenonce", 32);
        ObjectNode st = mutErr.putObject("state");
        st.put("code", "mut_epoch_mismatch");
        st.put("movenonce", 31);
        st.put("growthcount", 4);
        st.putArray("position").add(1).add(2).add(3);
        st.put("mut_epoch", 2);
        st.put("mut_entropy_height", 14010);
        st.put("mut_entropy_hash", "33".repeat(32));
        st.put("mut_protected_z", 3);
        st.putArray("mut_start_pos").add(1).add(2).add(3);
        session.handleMoveAck(mutErr);

        assertEquals(31, session.moveNonce(), "must adopt state.movenonce, not rejected top-level movenonce");
        assertEquals(4, session.growthCount());
        assertEquals(new Point3(1, 2, 3), session.current());

        // Case 2: Nonce mismatch error text with top-level rejected movenonce
        session.setMoveNonceForTest(40);
        ObjectNode nonceErr = MAPPER.createObjectNode();
        nonceErr.put("type", "maze_move_ack");
        nonceErr.put("success", false);
        nonceErr.put("message", "Nonce mismatch: expected 32, got 40");
        nonceErr.put("movenonce", 40);
        nonceErr.putObject("state");
        session.handleMoveAck(nonceErr);

        assertEquals(31, session.moveNonce(), "parseExpectedNonce must not be clobbered by top-level movenonce");

        // Case 3: Rejected wall_hit_solved without movenonce rolls back by 1
        session.setMoveNonceForTest(32);
        ObjectNode wallReject = MAPPER.createObjectNode();
        wallReject.put("type", "wall_hit_solved");
        wallReject.put("accepted", false);
        wallReject.put("error", "Invalid nonce");
        session.handleWallSolved(wallReject);

        assertEquals(31, session.moveNonce(), "rejected wall_hit_solved must roll back uncommitted nonce");
    }

    @Test
    void mazeStateReadsMazerootWithoutUnderscore() throws Exception {
        MinerSession session = newSession();
        String seed = "ab".repeat(32);
        MazeGenerator.GeneratedMaze gen = MazeGenerator.generatePure(seed, 6, 500_000);

        ObjectNode msg = MAPPER.createObjectNode();
        msg.put("type", "maze_state");
        ObjectNode st = msg.putObject("state");
        st.put("size", 6);
        st.put("mazeroot", gen.mazeRoot()); // node.py:50908 sends "mazeroot" without underscore
        st.put("seed_hex", seed);
        st.put("walldensityppm", 500_000);
        st.put("turbulenceppm", 0);
        st.put("movenonce", 10);
        st.put("growthcount", 2);
        st.putArray("position").add(0).add(0).add(0);
        st.putArray("goal").add(5).add(5).add(5);
        session.handleMazeState(msg);

        assertEquals(gen.mazeRoot(), session.mazeRoot());
        assertEquals(seed, session.seedHex());
        assertEquals(6, session.size());
        assertNotNull(session.baseMaze());
    }

    @Test
    void inlineGhostCatchWithCaughtTrueDoesNotIncrementGoalsAndGoalFallbackUsesOldGrowthCountPlusOne() throws Exception {
        MinerSession session = newSession();
        String oldSeed = "44".repeat(32);
        MazeGenerator.GeneratedMaze m7 = MazeGenerator.generatePure(oldSeed, 7, 500_000);

        ObjectNode init = MAPPER.createObjectNode();
        init.put("type", "maze_init");
        init.put("size", 7);
        init.put("maze_root", m7.mazeRoot());
        init.put("seed_hex", oldSeed);
        init.put("density_ppm", 500_000);
        init.put("turb_ppm", 0);
        init.put("growthcount", 3);
        init.put("movenonce", 20);
        init.putArray("start").add(0).add(0).add(0);
        init.putArray("goal").add(6).add(6).add(6);
        session.handleMazeInit(init);

        // Inline ghost catch: node.py sets state.caught=true, size shrinks 7->6, no newsize/new_growthcount
        String shrinkSeed = "55".repeat(32);
        MazeGenerator.GeneratedMaze m6 = MazeGenerator.generatePure(shrinkSeed, 6, 506_000);
        ObjectNode ghostAck = MAPPER.createObjectNode();
        ghostAck.put("type", "maze_move_ack");
        ghostAck.put("success", true);
        ghostAck.put("size", 6);
        ghostAck.put("maze_root", m6.mazeRoot());
        ghostAck.put("seed_hex", shrinkSeed);
        ghostAck.put("density_ppm", 506_000);
        ghostAck.put("turb_ppm", 8000);
        ghostAck.put("growthcount", 3);
        ghostAck.put("movenonce", 21);
        ghostAck.putArray("start").add(1).add(1).add(1);
        ghostAck.putArray("goal").add(5).add(5).add(5);
        ObjectNode ghostSt = ghostAck.putObject("state");
        ghostSt.put("caught", true);
        ghostSt.put("size", 7);
        ghostSt.put("growthcount", 3);
        session.handleMoveAck(ghostAck);

        assertEquals(0, session.goalsReached(), "inline ghost catch must not increment goalsReached");
        assertEquals(6, session.size());
        assertEquals(shrinkSeed, session.seedHex());

        // Goal catch without seed_hex in ack: local MCXPOGGROWTHV1 fallback must hash prevGrowthCount + 1 (= 4), not 5
        session.setLastDirForTest("east");
        session.setMoveNonceForTest(22);
        ObjectNode goalAck = MAPPER.createObjectNode();
        goalAck.put("type", "maze_move_ack");
        goalAck.put("success", true);
        goalAck.put("size", 7);
        goalAck.put("growthcount", 4); // node.py:50493 sends new growthcount at top level
        goalAck.put("movenonce", 22);
        goalAck.putArray("start").add(0).add(0).add(0);
        goalAck.putArray("goal").add(6).add(6).add(6);
        ObjectNode goalSt = goalAck.putObject("state");
        goalSt.put("caught", true);
        goalSt.put("size", 6);
        goalSt.put("newsize", 7);
        goalSt.put("growthcount", 3);
        goalSt.put("new_growthcount", 4);
        session.handleMoveAck(goalAck);

        assertEquals(1, session.goalsReached());
        assertEquals(4, session.growthCount());

        // Compute expected MCXPOGGROWTHV1 seed with gc = 3 + 1 = 4
        MinerKey key = MinerKey.fromHex("0000000000000000000000000000000000000000000000000000000000000001");
        byte[] dir = "east".getBytes(StandardCharsets.US_ASCII);
        byte[] entIn = new byte[dir.length + 8];
        System.arraycopy(dir, 0, entIn, 0, dir.length);
        entIn[entIn.length - 1] = 22;
        byte[] entropy = MinerKey.keccak256(entIn);
        byte[] minerIdBytes = key.minerId().getBytes(StandardCharsets.UTF_8);
        byte[] seedIn = new byte[14 + 32 + 32 + minerIdBytes.length + 8];
        System.arraycopy("MCXPOGGROWTHV1".getBytes(StandardCharsets.US_ASCII), 0, seedIn, 0, 14);
        System.arraycopy(HEX.parseHex(shrinkSeed), 0, seedIn, 14, 32);
        System.arraycopy(entropy, 0, seedIn, 46, 32);
        System.arraycopy(minerIdBytes, 0, seedIn, 78, minerIdBytes.length);
        seedIn[seedIn.length - 1] = 4;
        String expectedSeed = HEX.formatHex(MinerKey.keccak256(seedIn));

        assertEquals(expectedSeed, session.seedHex(), "MCXPOGGROWTHV1 fallback must bind old_growthcount + 1");
    }

    @Test
    void silentTickShrinkDetectedAcrossWallHitAndNonCatchMoveAck() throws Exception {
        // Path 1: silent tick shrink 8->7, next move hits a wall (wall_hit updates this.size=7
        // before wall_hit_solved arrives). handleWallSolved must still detect maze.size()==8 != 7,
        // adopt the 7^3 wire maze without double-mutating, clear stale seedHex, and request state sync.
        MinerSession s1 = newSession();
        String seed8 = "66".repeat(32);
        MazeGenerator.GeneratedMaze m8 = MazeGenerator.generatePure(seed8, 8, 500_000);
        ObjectNode init = MAPPER.createObjectNode();
        init.put("type", "maze_init");
        init.put("size", 8);
        init.put("maze_root", m8.mazeRoot());
        init.put("seed_hex", seed8);
        init.put("density_ppm", 500_000);
        init.put("turb_ppm", 0);
        init.put("growthcount", 4);
        init.put("movenonce", 10);
        init.putArray("start").add(0).add(0).add(0);
        init.putArray("goal").add(7).add(7).add(7);
        s1.handleMazeInit(init);

        s1.setPendingPosForTest(new Point3(1, 0, 0));
        ObjectNode wallHit = MAPPER.createObjectNode();
        wallHit.put("type", "wall_hit");
        wallHit.put("seed", "77".repeat(32)); // wall PoW seed (must NOT replace seedHex)
        wallHit.put("difficulty", 1);
        wallHit.put("size", 7);
        wallHit.put("movenonce", 11);
        wallHit.put("growthcount", 4);
        wallHit.putArray("position").add(3).add(3).add(3); // teleported to shrunk spawn
        s1.handleWallHit(wallHit);

        assertEquals(seed8, s1.seedHex(), "wall_hit PoW seed must not overwrite maze seedHex");

        Maze m7Wire = MazeGenerator.generatePure("88".repeat(32), 7, 506_000).toMutableMaze();
        ObjectNode solved = MAPPER.createObjectNode();
        solved.put("type", "wall_hit_solved");
        solved.put("accepted", true);
        solved.put("size", 7);
        solved.put("movenonce", 10);
        solved.put("growthcount", 4);
        solved.putArray("position").add(3).add(3).add(3);
        solved.putArray("goal").add(6).add(6).add(6);
        solved.put("mut_epoch", 0);
        solved.put("mut_entropy_height", 14000);
        solved.put("mut_entropy_hash", "22".repeat(32));
        solved.put("mut_protected_z", 3);
        solved.putArray("mut_start_pos").add(3).add(3).add(3);
        solved.set("maze", sparseWire(m7Wire));
        s1.handleWallSolved(solved);

        assertEquals(7, s1.size());
        assertEquals(7, s1.baseMaze().size(), "must adopt shrunk wire maze instead of keeping stale 8^3 maze");
        assertNull(s1.seedHex(), "stale seedHex must be cleared until maze_state arrives");
        assertTrue(s1.awaitingSync(), "silent tick shrink via wall_hit must trigger state sync");

        // Path 2: silent tick shrink 8->7, next move happens to land on an open cell
        // (non-catch maze_move_ack with state.size=7 and teleported position).
        MinerSession s2 = newSession();
        s2.handleMazeInit(init);
        s2.setPendingPosForTest(new Point3(1, 0, 0));

        ObjectNode moveAck = MAPPER.createObjectNode();
        moveAck.put("type", "maze_move_ack");
        moveAck.put("success", true);
        moveAck.put("movenonce", 11);
        moveAck.put("growthcount", 4);
        ObjectNode st = moveAck.putObject("state");
        st.put("caught", false);
        st.put("size", 7);
        st.putArray("position").add(4).add(3).add(3);
        s2.handleMoveAck(moveAck);

        assertNull(s2.seedHex(), "silent shrink on non-catch move ack must clear stale seedHex");
        assertTrue(s2.awaitingSync(), "silent shrink/teleport on non-catch move ack must trigger state sync");
    }
}
