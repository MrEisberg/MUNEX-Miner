package io.munex.miner.net;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Adaptive move pacer (port of Python {@code MINER-PACE-1 / PACE-2}):
 * keeps request rate safely under the node's 1200 req / 60s WebSocket limit
 * using a rolling budget guard, wall-hit cost factor, and AIMD backoff.
 */
public final class AdaptivePacer {

    private static final double MIN_DELAY_SEC = 0.055;
    private static final double MAX_DELAY_SEC = 0.600;
    private static final int BUDGET_PER_MIN = 960;
    private static final long WINDOW_MS = 60_000L;
    private static final double BACKOFF_MAX = 8.0;
    private static final int WALL_WINDOW = 20;

    private final double targetRps;
    private final double minDelaySec;
    private final int budgetPerMin;
    private final Deque<Long> sendTimestamps;
    private final Deque<Boolean> recentWalls = new ArrayDeque<>(WALL_WINDOW + 4);
    private double backoff = 1.0;

    public AdaptivePacer(double targetRps) {
        this.targetRps = Math.max(1.0, Math.min(500.0, targetRps));
        if (this.targetRps > 19.5) {
            this.minDelaySec = Math.max(0.002, 0.9 / this.targetRps);
            this.budgetPerMin = (int) (this.targetRps * 60.0);
        } else if (this.targetRps > 18.0) {
            this.minDelaySec = Math.max(0.048, 0.95 / this.targetRps);
            this.budgetPerMin = Math.min(1140, (int) (this.targetRps * 60.0));
        } else {
            this.minDelaySec = MIN_DELAY_SEC;
            this.budgetPerMin = BUDGET_PER_MIN;
        }
        this.sendTimestamps = new ArrayDeque<>(this.budgetPerMin + 64);
    }

    public synchronized long nextDelayMillis() {
        long now = System.currentTimeMillis();
        prune(now);
        if (sendTimestamps.size() >= budgetPerMin) {
            return 250L;
        }
        double wallFrac = 0.0;
        if (!recentWalls.isEmpty()) {
            int w = 0;
            for (boolean b : recentWalls) if (b) w++;
            wallFrac = (double) w / recentWalls.size();
        }
        double costFactor = 1.0 + wallFrac;
        double intervalSec = Math.min(Math.max(costFactor * backoff / targetRps, minDelaySec), MAX_DELAY_SEC);
        long intervalMs = (long) (intervalSec * 1000.0);
        if (sendTimestamps.isEmpty()) {
            return 0L;
        }
        long since = now - sendTimestamps.peekLast();
        return Math.max(0L, intervalMs - since);
    }

    public synchronized void recordSend() {
        long now = System.currentTimeMillis();
        prune(now);
        sendTimestamps.addLast(now);
    }

    public synchronized void noteCleanMove() {
        pushWall(false);
        backoff = Math.max(1.0, backoff - 0.1);
    }

    public synchronized void noteWallHit() {
        pushWall(true);
    }

    public synchronized void noteReject(boolean rateLimited) {
        if (rateLimited) {
            backoff = Math.min(BACKOFF_MAX, backoff * 2.0);
        } else {
            backoff = Math.min(BACKOFF_MAX, backoff * 1.25);
        }
    }

    public synchronized double backoff() {
        return backoff;
    }

    private void pushWall(boolean hit) {
        recentWalls.addLast(hit);
        while (recentWalls.size() > WALL_WINDOW) {
            recentWalls.removeFirst();
        }
    }

    private void prune(long now) {
        while (!sendTimestamps.isEmpty() && now - sendTimestamps.peekFirst() > WINDOW_MS) {
            sendTimestamps.removeFirst();
        }
    }
}
