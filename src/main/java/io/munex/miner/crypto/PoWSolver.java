package io.munex.miner.crypto;

import java.nio.charset.StandardCharsets;
import java.security.DigestException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Hardware-accelerated (SHA-NI via JVM intrinsics) SHA-256 solvers for
 * registration memory challenges and wall-hit PoW puzzles.
 */
public final class PoWSolver {

    private static final long DEFAULT_MEMORY_SIZE = 8L * 1024 * 1024;
    private static final long MAX_MEMORY_SIZE = 64L * 1024 * 1024;

    private PoWSolver() {}

    /**
     * Solves {@code memory_challenge_request}: streams {@code memorySize} bytes of
     * {@code SHA256(seed || uint64_be(counter))} into an outer SHA-256 commitment.
     */
    public static String solveMemoryChallenge(String seedBase64, long memorySize) {
        byte[] seed = Base64.getDecoder().decode(seedBase64);
        long target = memorySize <= 0 ? DEFAULT_MEMORY_SIZE : Math.min(memorySize, MAX_MEMORY_SIZE);
        try {
            MessageDigest outer = MessageDigest.getInstance("SHA-256");
            MessageDigest inner = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[seed.length + 8];
            byte[] block = new byte[32];
            System.arraycopy(seed, 0, buf, 0, seed.length);
            int off = seed.length;

            long produced = 0;
            for (long counter = 0; produced < target; counter++) {
                buf[off]     = (byte) (counter >>> 56);
                buf[off + 1] = (byte) (counter >>> 48);
                buf[off + 2] = (byte) (counter >>> 40);
                buf[off + 3] = (byte) (counter >>> 32);
                buf[off + 4] = (byte) (counter >>> 24);
                buf[off + 5] = (byte) (counter >>> 16);
                buf[off + 6] = (byte) (counter >>> 8);
                buf[off + 7] = (byte) counter;
                inner.update(buf, 0, buf.length);
                inner.digest(block, 0, 32);
                outer.update(block, 0, 32);
                produced += 32;
            }
            return Base64.getEncoder().encodeToString(outer.digest());
        } catch (NoSuchAlgorithmException | DigestException e) {
            throw new IllegalStateException("SHA-256 failure", e);
        }
    }

    /**
     * Multi-threaded wall-hit PoW solver finding the lowest-latency nonce where
     * {@code SHA256(seed + decimal(nonce))} has at least {@code difficulty} leading zero bits.
     */
    public static long solveWallPoW(String seed, int difficulty, int threads) {
        int bits = Math.max(0, Math.min(256, difficulty));
        int workerCount = Math.max(1, threads);
        byte[] seedBytes = seed.getBytes(StandardCharsets.UTF_8);

        if (workerCount == 1 || bits <= 14) {
            return solveRange(seedBytes, bits, 0, 1, null);
        }

        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicLong solution = new AtomicLong(-1);
        CountDownLatch latch = new CountDownLatch(workerCount);

        for (int t = 0; t < workerCount; t++) {
            final int start = t;
            Thread.ofPlatform().daemon(true).name("pow-" + t).start(() -> {
                try {
                    long found = solveRange(seedBytes, bits, start, workerCount, stop);
                    if (found >= 0 && stop.compareAndSet(false, true)) {
                        solution.set(found);
                    }
                } finally {
                    latch.countDown();
                }
            });
        }

        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stop.set(true);
        }
        return solution.get();
    }

    private static long solveRange(byte[] seedBytes, int bits, long start, long stride, AtomicBoolean stop) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[seedBytes.length + 24];
            System.arraycopy(seedBytes, 0, buf, 0, seedBytes.length);
            byte[] digest = new byte[32];
            byte[] digits = new byte[20];
            int seedLen = seedBytes.length;

            int fullBytes = bits / 8;
            int remBits = bits % 8;
            int mask = remBits == 0 ? 0 : (0xFF << (8 - remBits)) & 0xFF;

            long nonce = start;
            while (true) {
                if (stop != null && ((nonce & 4095L) == start) && stop.get()) {
                    return -1;
                }
                int numLen = writeUnsignedAscii(nonce, buf, seedLen, digits);
                md.update(buf, 0, seedLen + numLen);
                md.digest(digest, 0, 32);
                if (hasLeadingZeroBits(digest, fullBytes, mask)) {
                    return nonce;
                }
                nonce += stride;
            }
        } catch (NoSuchAlgorithmException | DigestException e) {
            throw new IllegalStateException("SHA-256 failure", e);
        }
    }

    private static int writeUnsignedAscii(long v, byte[] dst, int offset, byte[] scratch) {
        if (v == 0) {
            dst[offset] = '0';
            return 1;
        }
        int len = 0;
        long cur = v;
        while (cur > 0) {
            long q = cur / 10;
            scratch[len++] = (byte) ('0' + (cur - q * 10));
            cur = q;
        }
        for (int i = 0; i < len; i++) {
            dst[offset + i] = scratch[len - 1 - i];
        }
        return len;
    }

    public static boolean hasLeadingZeroBits(byte[] digest, int fullBytes, int mask) {
        for (int i = 0; i < fullBytes; i++) {
            if (digest[i] != 0) {
                return false;
            }
        }
        return mask == 0 || ((digest[fullBytes] & mask) == 0);
    }
}
