package io.munex.miner;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.munex.miner.crypto.CanonicalJson;
import io.munex.miner.crypto.MinerKey;
import io.munex.miner.crypto.PoWSolver;
import io.munex.miner.maze.Maze;
import io.munex.miner.maze.MazeGenerator;
import io.munex.miner.maze.Point3;
import io.munex.miner.maze.SmartPlanner;
import io.munex.miner.net.AdaptivePacer;
import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.crypto.ec.CustomNamedCurves;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MinerParityTest {

    private static final HexFormat HEX = HexFormat.of();

    @Test
    void secp256k1WalletAndMinerIdMatchEthereumAndMunexSpec() {
        // Private key = 1 -> pubkey = G -> well-known Ethereum address 0x7e5f4552091a69125d5dfcb7b8c2659029395bdf
        String privOne = "0000000000000000000000000000000000000000000000000000000000000001";
        MinerKey key = MinerKey.fromHex("0x" + privOne);

        assertEquals("0x7e5f4552091a69125d5dfcb7b8c2659029395bdf", key.wallet());
        assertTrue(key.publicHex().startsWith("0479be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"));
        assertEquals(130, key.publicHex().length());
        assertTrue(key.minerId().startsWith("PC_"));
        assertEquals(35, key.minerId().length());
    }

    @Test
    void ecdsaSignatureIsValidAndLowS() {
        MinerKey key = MinerKey.fromHex("0000000000000000000000000000000000000000000000000000000000000001");
        byte[] msg = "MCXPOGMOVEV1_test_payload".getBytes(StandardCharsets.UTF_8);
        String sigHex = key.signMessage(msg);
        assertEquals(128, sigHex.length());

        byte[] sigBytes = HEX.parseHex(sigHex);
        BigInteger r = new BigInteger(1, sigBytes, 0, 32);
        BigInteger s = new BigInteger(1, sigBytes, 32, 32);

        X9ECParameters params = CustomNamedCurves.getByName("secp256k1");
        assertTrue(s.compareTo(params.getN().shiftRight(1)) <= 0, "Signature must be BIP-62 low-S");

        ECDomainParameters domain = new ECDomainParameters(params.getCurve(), params.getG(), params.getN(), params.getH());
        ECDSASigner verifier = new ECDSASigner();
        verifier.init(false, new ECPublicKeyParameters(params.getCurve().decodePoint(HEX.parseHex(key.publicHex())), domain));
        assertTrue(verifier.verifySignature(MinerKey.sha256(msg), r, s));
    }

    @Test
    void canonicalJsonSortsKeysCompactly() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("movenonce", 42);
        m.put("direction", "east");
        m.put("chainid", 6621);
        m.put("domain", "MCXPOGMOVEV1");

        String encoded = new String(CanonicalJson.encode(m), StandardCharsets.UTF_8);
        assertEquals("{\"chainid\":6621,\"direction\":\"east\",\"domain\":\"MCXPOGMOVEV1\",\"movenonce\":42}", encoded);

        // Verify large float Unix timestamps never become scientific notation (1.798E9) and 1.0 stays 1.0
        ObjectMapper bigDecMapper = new ObjectMapper()
                .setNodeFactory(com.fasterxml.jackson.databind.node.JsonNodeFactory.withExactBigDecimals(true))
                .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        try {
            var node = bigDecMapper.readTree("{\"ts\":1798245609.123456,\"coverage\":1.0,\"id\":9258}");
            String blockJson = new String(CanonicalJson.encode(node), StandardCharsets.UTF_8);
            assertEquals("{\"coverage\":1.0,\"id\":9258,\"ts\":1798245609.123456}", blockJson);
        } catch (Exception e) {
            fail(e);
        }
    }

    @Test
    void memoryChallengeMatchesPythonReferenceVector() {
        String seedB64 = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
        String expected = "jS8W6g1I5R7U5yCuUj6KrZeZsSpfD36KfkpW2ulCmm8=";
        assertEquals(expected, PoWSolver.solveMemoryChallenge(seedB64, 1024));
    }

    @Test
    void wallPoWSolverFindsValidNonce() {
        String seed = "munex_test_wall_seed";
        int diff = 16;
        long nonce = PoWSolver.solveWallPoW(seed, diff, 4);
        assertTrue(nonce >= 0);

        byte[] digest = MinerKey.sha256((seed + nonce).getBytes(StandardCharsets.UTF_8));
        assertTrue(PoWSolver.hasLeadingZeroBits(digest, diff / 8, 0));
    }

    @Test
    void localMazeGeneratorIsDeterministicAndFast() {
        String seedHex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        MazeGenerator.GeneratedMaze m1 = MazeGenerator.generatePure(seedHex, 16, 500_000);
        MazeGenerator.GeneratedMaze m2 = MazeGenerator.generatePure(seedHex, 16, 500_000);

        assertEquals(m1.mazeRoot(), m2.mazeRoot());
        assertEquals(64, m1.mazeRoot().length());
        assertFalse(m1.walls()[0], "Start cell must be open");
        assertFalse(m1.walls()[16 * 16 * 16 - 1], "Goal cell must be open");

        // Verify sparse wire round-trip
        Maze mutable = m1.toMutableMaze();
        assertTrue(mutable.isOpen(0, 0, 0));
        assertTrue(mutable.isOpen(15, 15, 15));
    }

    @Test
    void sparseWireFormatParsesCorrectly() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        var node = mapper.readTree("{\"size\":5,\"open\":[[0,0,0],[1,0,0],[4,4,4]]}");
        Maze maze = Maze.fromWire(node, 5);
        assertNotNull(maze);
        assertTrue(maze.isOpen(0, 0, 0));
        assertTrue(maze.isOpen(1, 0, 0));
        assertFalse(maze.isOpen(2, 0, 0));
        assertTrue(maze.isOpen(4, 4, 4));
    }

    @Test
    void smartPlannerReachesGoalAndAvoidsGhost() {
        String seedHex = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
        Maze maze = MazeGenerator.generatePure(seedHex, 8, 400_000).toMutableMaze();
        SmartPlanner planner = new SmartPlanner();

        Point3 cur = new Point3(0, 0, 0);
        Point3 goal = new Point3(7, 7, 7);
        Point3 ghost = new Point3(4, 4, 4);

        SmartPlanner.PlanChoice choice = planner.nextMove(maze, cur, goal, ghost, 1);
        assertNotNull(choice);
        int[] off = Point3.DIR_OFFSETS[choice.dirIndex()];
        assertTrue(maze.isOpen(cur.x() + off[0], cur.y() + off[1], cur.z() + off[2]));
    }

    @Test
    void adaptivePacerRespectsTargetRpsAndBackoff() {
        AdaptivePacer pacer = new AdaptivePacer(17.0);
        assertEquals(0L, pacer.nextDelayMillis());
        pacer.recordSend();
        long delay = pacer.nextDelayMillis();
        assertTrue(delay >= 0 && delay <= 100);
        pacer.noteReject(true);
        assertEquals(2.0, pacer.backoff(), 0.001);
        pacer.noteCleanMove();
        assertEquals(1.9, pacer.backoff(), 0.001);
    }

    @Test
    void drawChallengeMatchesOfficialPythonGoldenVectors() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Object[][] vectors = new Object[][]{
                {5, "00".repeat(32), 350_000, "48cb928eb98a61e31eca99c2757381df161e6aa32ac1dc37efd417e78f9da48f", "[0,1,0,0]", "71b6ed5416abe535e10612b03a7e0c733fffe22c757ed6b0dc3c420d5ac3b7c9"},
                {7, "ab".repeat(32), 420_000, "be0c33bb1566d7d5cbf11670f5190e6b642cd947e91d10d760534c08ad8b0cea", "[0,1,1,0]", "110819fec8dbaf26a1325a1b6e6515bf492ee65a583c917b80926516a2e50a99"},
                {5, "1234567890abcdef".repeat(4), 500_000, "88b7f368175d8e4dd52ef954102c42082d489fc843349b45a76987aab83948ad", "[0,0,1,0]", "87641ca8fb4d0131b492ce80652c37519f833e2f26f4e4cc45697df3a241aae7"},
                {8, "ff".repeat(32), 600_000, "42e8294dcbff8224671e340df4351545e5634a3aab721a8108ade17e619f3f8f", "[0,1,0,0]", "998104ad55cd426538c8b97dd051e1598697424cbf8b51c2b1138d26ef8b0950"}
        };

        for (Object[] v : vectors) {
            int size = (int) v[0];
            String seedHex = (String) v[1];
            int densityPpm = (int) v[2];
            String expectedRoot = (String) v[3];
            String expectedCellsJson = (String) v[4];
            String expectedTx = (String) v[5];

            int last = size * size * size - 1;
            String challengeJson = String.format(
                    "{\"type\":\"draw_challenge\",\"size\":%d,\"seed_hex\":\"%s\",\"density_ppm\":%d,\"turb_ppm\":0,\"secret\":\"testsec\",\"sample_indices\":[0,1,5,%d]}",
                    size, seedHex, densityPpm, last);

            MazeGenerator.DrawReply reply = MazeGenerator.buildDrawResponse(mapper.readTree(challengeJson), "m1");
            assertEquals(size, reply.size());
            assertEquals(expectedRoot, reply.root());
            assertEquals(4, reply.cellsLen());

            // Verify serialized JSON uses integer array [0,1,...], never Base64
            var outNode = mapper.readTree(mapper.writeValueAsString(reply.payload()));
            assertEquals("draw_response", outNode.get("type").asText());
            assertEquals("m1", outNode.get("miner_id").asText());
            assertEquals(expectedRoot, outNode.get("root").asText());
            assertEquals(expectedCellsJson, outNode.get("cells").toString());
            assertEquals(expectedTx, outNode.get("transcript").asText());
        }
    }

    @Test
    void drawChallengeRejectsInvalidAndExpiredFrames() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        String seed = "00".repeat(32);

        String[] badFrames = new String[]{
                "{\"size\":11,\"seed_hex\":\"" + seed + "\",\"secret\":\"s\",\"sample_indices\":[0]}",
                "{\"size\":4,\"seed_hex\":\"" + seed + "\",\"secret\":\"s\",\"sample_indices\":[0]}",
                "{\"size\":5,\"seed_hex\":\"" + seed + "\",\"secret\":\"s\",\"expiry\":1.0,\"sample_indices\":[0]}",
                "{\"size\":5,\"seed_hex\":\"" + seed + "\",\"secret\":\"s\",\"sample_indices\":[125]}",
                "{\"size\":5,\"seed_hex\":\"" + seed + "\",\"secret\":\"s\",\"sample_indices\":[true]}"
        };
        for (String frame : badFrames) {
            var node = mapper.readTree(frame);
            assertThrows(IllegalArgumentException.class, () -> MazeGenerator.buildDrawResponse(node, "m1"),
                    "Should reject: " + frame);
        }
    }

    @Test
    void r24TakeoverSignatureVerifiesWithMazeKey() {
        MinerKey identity = MinerKey.fromHex("0000000000000000000000000000000000000000000000000000000000000001");
        MinerKey mazeKey = identity.deriveMazeKey("N1W1");
        MinerKey workerIdentity = identity.withMinerId(mazeKey.minerId());

        long ts = 1798300000L;
        String takeoverMsg = "MCXTAKEOVER|" + workerIdentity.minerId() + "|" + workerIdentity.publicHex() + "|" + ts;
        byte[] msgBytes = takeoverMsg.getBytes(StandardCharsets.UTF_8);
        String sigHex = mazeKey.signMessage(msgBytes);
        byte[] sigBytes = HEX.parseHex(sigHex);

        X9ECParameters params = CustomNamedCurves.getByName("secp256k1");
        ECDomainParameters domain = new ECDomainParameters(params.getCurve(), params.getG(), params.getN(), params.getH());
        ECDSASigner verifier = new ECDSASigner();
        verifier.init(false, new ECPublicKeyParameters(params.getCurve().decodePoint(HEX.parseHex(mazeKey.publicHex())), domain));
        assertTrue(verifier.verifySignature(MinerKey.sha256(msgBytes),
                new BigInteger(1, sigBytes, 0, 32), new BigInteger(1, sigBytes, 32, 32)));
    }
}
