package io.munex.miner.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.crypto.digests.KeccakDigest;
import org.bouncycastle.crypto.digests.SHA256Digest;
import org.bouncycastle.crypto.ec.CustomNamedCurves;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.bouncycastle.crypto.signers.HMacDSAKCalculator;
import org.bouncycastle.math.ec.ECPoint;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * secp256k1 miner identity: uncompressed public key, Ethereum-style Keccak-256 wallet address,
 * deterministic miner ID, and BIP-62 low-S ECDSA SHA-256 signing.
 */
public final class MinerKey {

    private static final X9ECParameters CURVE_PARAMS = CustomNamedCurves.getByName("secp256k1");
    private static final ECDomainParameters DOMAIN = new ECDomainParameters(
            CURVE_PARAMS.getCurve(), CURVE_PARAMS.getG(), CURVE_PARAMS.getN(), CURVE_PARAMS.getH());
    private static final BigInteger SECP_N = CURVE_PARAMS.getN();
    private static final BigInteger SECP_HALF_N = SECP_N.shiftRight(1);
    private static final HexFormat HEX = HexFormat.of();
    private static final SecureRandom RNG = new SecureRandom();
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private final BigInteger privInt;
    private final ECPrivateKeyParameters privParams;
    private final String privHex;
    private final String publicHex;
    private final String wallet;
    private final String minerId;

    private MinerKey(BigInteger privInt, String privHex, String publicHex, String wallet, String minerId) {
        this.privInt = privInt;
        this.privParams = new ECPrivateKeyParameters(privInt, DOMAIN);
        this.privHex = privHex;
        this.publicHex = publicHex;
        this.wallet = wallet;
        this.minerId = minerId;
    }

    public static MinerKey generate() {
        byte[] raw = new byte[32];
        while (true) {
            RNG.nextBytes(raw);
            BigInteger d = new BigInteger(1, raw);
            if (d.signum() > 0 && d.compareTo(SECP_N) < 0) {
                return fromHex(HEX.formatHex(raw));
            }
        }
    }

    public static MinerKey fromHex(String rawHex) {
        String clean = strip0x(rawHex);
        if (clean.length() != 64) {
            throw new IllegalArgumentException("Private key must be 64 hex characters (32 bytes)");
        }
        byte[] keyBytes = HEX.parseHex(clean);
        BigInteger d = new BigInteger(1, keyBytes);
        if (d.signum() <= 0 || d.compareTo(SECP_N) >= 0) {
            throw new IllegalArgumentException("Private key out of secp256k1 range");
        }
        ECPoint q = CURVE_PARAMS.getG().multiply(d).normalize();
        byte[] pubUncompressed = q.getEncoded(false);
        String pubHex = HEX.formatHex(pubUncompressed);
        String wallet = deriveWalletAddress(pubUncompressed);
        byte[] idDigest = sha256((wallet + "_mcx_miner").getBytes(StandardCharsets.UTF_8));
        String minerId = "PC_" + HEX.formatHex(idDigest, 0, 16).toUpperCase();
        return new MinerKey(d, clean.toLowerCase(), pubHex, wallet, minerId);
    }

    public MinerKey withSuffix(String suffix) {
        if (suffix == null || suffix.isBlank()) {
            return this;
        }
        return new MinerKey(privInt, privHex, publicHex, wallet, minerId + suffix.trim());
    }

    public MinerKey withMinerId(String newMinerId) {
        return new MinerKey(privInt, privHex, publicHex, wallet, newMinerId);
    }

    /**
     * Deterministically derives a distinct secp256k1 maze/block-signing keypair for a worker
     * sharing this identity wallet (IDEA5-MAZE-KEY-BINDING-1). Reconnects reproduce the exact
     * same maze_id so maze progress persists across restarts.
     */
    public MinerKey deriveMazeKey(String workerTag) {
        if (workerTag == null || workerTag.isBlank()) {
            return this;
        }
        byte[] seed = sha256((privHex + ":mcx_maze_key:" + workerTag.trim()).getBytes(StandardCharsets.UTF_8));
        BigInteger d = new BigInteger(1, seed).mod(SECP_N.subtract(BigInteger.ONE)).add(BigInteger.ONE);
        byte[] raw = new byte[32];
        copyBigInt32(d, raw, 0);
        return fromHex(HEX.formatHex(raw));
    }

    public static MinerKey fromWalletFile(Path path) throws IOException {
        JsonNode root = MAPPER.readTree(Files.readString(path, StandardCharsets.UTF_8));
        JsonNode pk = root.get("privkey");
        if (pk == null || !pk.isTextual() || pk.asText().isBlank()) {
            throw new IllegalArgumentException("Wallet JSON has no plaintext 'privkey' (if encrypted, decrypt with show_key.py)");
        }
        return fromHex(pk.asText());
    }

    public void saveWalletFile(Path path) throws IOException {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("privkey", privHex);
        data.put("public_key", publicHex);
        data.put("wallet", wallet);
        data.put("miner_id", minerId);
        Files.writeString(path, MAPPER.writeValueAsString(data) + "\n", StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystem
        }
    }

    public static String deriveWalletAddress(byte[] uncompressedPub65) {
        byte[] hash = keccak256(uncompressedPub65, 1, uncompressedPub65.length - 1);
        return "0x" + HEX.formatHex(hash, hash.length - 20, hash.length);
    }

    public String signMessage(byte[] message) {
        return signDigest(sha256(message));
    }

    public String signDigest(byte[] digest32) {
        ECDSASigner signer = new ECDSASigner(new HMacDSAKCalculator(new SHA256Digest()));
        signer.init(true, privParams);
        BigInteger[] sig = signer.generateSignature(digest32);
        BigInteger r = sig[0];
        BigInteger s = sig[1];
        // BIP-62 low-S normalization (node rejects high-S signatures)
        if (s.compareTo(SECP_HALF_N) > 0) {
            s = SECP_N.subtract(s);
        }
        byte[] raw = new byte[64];
        copyBigInt32(r, raw, 0);
        copyBigInt32(s, raw, 32);
        return HEX.formatHex(raw);
    }

    public static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] keccak256(byte[] data) {
        return keccak256(data, 0, data.length);
    }

    public static byte[] keccak256(byte[] data, int offset, int length) {
        KeccakDigest keccak = new KeccakDigest(256);
        keccak.update(data, offset, length);
        byte[] out = new byte[32];
        keccak.doFinal(out, 0);
        return out;
    }

    private static void copyBigInt32(BigInteger value, byte[] dst, int dstOff) {
        byte[] src = value.toByteArray();
        if (src.length == 32) {
            System.arraycopy(src, 0, dst, dstOff, 32);
        } else if (src.length == 33 && src[0] == 0) {
            System.arraycopy(src, 1, dst, dstOff, 32);
        } else if (src.length < 32) {
            System.arraycopy(src, 0, dst, dstOff + (32 - src.length), src.length);
        } else {
            throw new IllegalStateException("Unexpected scalar length: " + src.length);
        }
    }

    private static String strip0x(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.startsWith("0x") || s.startsWith("0X")) {
            return s.substring(2);
        }
        return s;
    }

    public String privHex() { return privHex; }
    public String publicHex() { return publicHex; }
    public String wallet() { return wallet; }
    public String minerId() { return minerId; }
}
