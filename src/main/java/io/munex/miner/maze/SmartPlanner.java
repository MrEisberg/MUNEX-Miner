package io.munex.miner.maze;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * Exact-ghost lookahead + cached BFS goal-distance field planner (port of Python R64 {@code SmartPlanner}).
 *
 * Normal moves are O(1) gradient steps on the cached goal-distance field; when the ghost is within
 * closing range, runs a joint {@code (miner, ghost, accumulator)} A* search with plan commitment
 * and falls back to a ghost-maximizing survival move if no safe route is found within budget.
 */
public final class SmartPlanner {

    private static final int UNREACHABLE = Integer.MAX_VALUE / 4;
    private static final int MAX_CACHE_ENTRIES = 200_000;

    public record PlanChoice(int dirIndex, String method) {}

    private Maze cachedMaze;
    private long cachedMazeVersion = -1;
    private Point3 cachedGoal;
    private int[] goalField;
    private FastGhost fastGhost;

    private List<int[]> planStates = Collections.emptyList(); // each entry: [minerIdx, ghostIdx]
    private Point3 planGoal;
    private int planCursor;
    private int moveNo;
    private int noPlanUntil = -1;
    private int prevPosIdx = -1;
    private int prevPrevPosIdx = -1;

    public int replans;
    public int reused;
    public int gradient;
    public int survival;

    public void invalidatePlan() {
        planStates = Collections.emptyList();
        planGoal = null;
        planCursor = 0;
    }

    public void clearCache() {
        invalidatePlan();
        cachedMaze = null;
        cachedMazeVersion = -1;
        cachedGoal = null;
        goalField = null;
        fastGhost = null;
        prevPosIdx = -1;
        prevPrevPosIdx = -1;
    }

    public static int ghostHalfSteps(int size, long growthCount) {
        int half;
        if (size <= 14) half = 2;
        else if (size <= 19) half = 3;
        else if (size <= 26) half = 4;
        else if (size <= 35) half = 5;
        else if (size <= 45) half = 6;
        else half = 8;
        if (growthCount >= 25 && size >= 15) {
            half += 1;
        }
        return Math.min(half, 8);
    }

    private int[] ensureField(Maze maze, Point3 goal) {
        if (cachedMaze != maze || cachedMazeVersion != maze.mutationVersion() || !goal.equals(cachedGoal)) {
            cachedMaze = maze;
            cachedMazeVersion = maze.mutationVersion();
            cachedGoal = goal;
            goalField = computeBfsField(maze, goal);
            fastGhost = new FastGhost(maze);
            invalidatePlan();
        }
        return goalField;
    }

    public PlanChoice nextMove(Maze maze, Point3 current, Point3 goal, Point3 ghost, long growthCount) {
        if (maze == null || current == null || goal == null || current.equals(goal)) {
            return null;
        }
        if (!maze.inBounds(current.x(), current.y(), current.z())) {
            return null;
        }
        if (!maze.inBounds(goal.x(), goal.y(), goal.z())) {
            // Node's _apply_maze_state overwrote goal from a larger maze; walk toward ghost to force clean reset
            return recoveryMove(maze, current, ghost);
        }
        moveNo++;
        int size = maze.size();
        int[] field = ensureField(maze, goal);
        int curIdx = current.toIndex(size);
        int goalIdx = goal.toIndex(size);

        if (field[curIdx] >= UNREACHABLE) {
            PlanChoice open = fallbackOpenNeighbor(maze, current, null);
            return open != null ? open : recoveryMove(maze, current, ghost);
        }

        int half = ghostHalfSteps(size, growthCount);
        // Guard against stale out-of-bounds ghost coordinates sent by the node after a maze shrink
        Point3 activeGhost = (ghost != null && size > 5 && maze.inBounds(ghost.x(), ghost.y(), ghost.z())) ? ghost : null;
        int ghostIdx = activeGhost != null ? activeGhost.toIndex(size) : -1;

        // 1. Follow committed lookahead plan while reality is at least as safe as predicted
        if (activeGhost != null && goal.equals(planGoal) && !planStates.isEmpty()) {
            int limit = Math.min(planCursor + 3, planStates.size() - 1);
            for (int j = planCursor; j < limit; j++) {
                int[] st = planStates.get(j);
                if (st[0] != curIdx) continue;
                int predD = fastGhost.dist(st[1], curIdx);
                int realD = fastGhost.dist(ghostIdx, curIdx);
                int nxtIdx = planStates.get(j + 1)[0];
                if (realD < UNREACHABLE && predD < UNREACHABLE && realD >= predD && maze.isOpenIndex(nxtIdx)) {
                    int dir = Point3.dirIndex(current, Point3.fromIndex(nxtIdx, size));
                    if (dir >= 0) {
                        planCursor = j + 1;
                        reused++;
                        return new PlanChoice(dir, "smart");
                    }
                }
                break;
            }
            invalidatePlan();
        }

        // 2. Check if ghost threatens our shortest path
        boolean threatened = false;
        int ghostD = UNREACHABLE;
        if (activeGhost != null) {
            ghostD = fastGhost.dist(ghostIdx, curIdx);
            int reach = 8 + (half - 2) * 2;
            threatened = ghostD <= reach;
        }

        if (threatened && moveNo < noPlanUntil && ghostD > 5) {
            threatened = false;
        }

        if (threatened) {
            List<int[]> states = smartLookahead(maze, curIdx, goalIdx, ghostIdx, half, field, fastGhost, 60_000, 150_000_000L);
            if (states != null && states.size() >= 2) {
                planStates = states;
                planGoal = goal;
                planCursor = 1;
                replans++;
                int nxtIdx = states.get(1)[0];
                int dir = Point3.dirIndex(current, Point3.fromIndex(nxtIdx, size));
                if (dir >= 0) {
                    recordPos(curIdx);
                    return new PlanChoice(dir, "smart");
                }
            }
            noPlanUntil = moveNo + 8;
            if (ghostD <= (1 + half) / 2 + 2) {
                // Survival move: avoid immediate catch, avoid dead-ends & period-2/3 oscillation,
                // maximize post-step ghost distance, then minimize goal distance.
                int steps = (1 + half) / 2;
                int bestDir = -1;
                int bestSafe = -1;
                int bestNonOsc = -1;
                int bestExits = -1;
                int bestGd = -1;
                int bestGoalDist = Integer.MAX_VALUE;
                for (int dir = 0; dir < 6; dir++) {
                    int nx = current.x() + Point3.DIR_OFFSETS[dir][0];
                    int ny = current.y() + Point3.DIR_OFFSETS[dir][1];
                    int nz = current.z() + Point3.DIR_OFFSETS[dir][2];
                    if (!maze.isOpen(nx, ny, nz)) continue;
                    int nIdx = (nz * size + ny) * size + nx;
                    if (nIdx == goalIdx) {
                        recordPos(curIdx);
                        return new PlanChoice(dir, "smart");
                    }
                    if (nIdx == ghostIdx) continue;

                    long adv = fastGhost.advance(ghostIdx, nIdx, steps);
                    boolean caught = (adv & 1L) != 0;
                    int ng = (int) (adv >>> 1);
                    int gdAfter = fastGhost.dist(ng, nIdx);
                    if (gdAfter >= UNREACHABLE) gdAfter = 999;
                    int safe = caught ? 0 : 1;
                    int nonOsc = (nIdx == prevPosIdx || nIdx == prevPrevPosIdx) ? 0 : 1;
                    int exits = Math.min(3, countOpenNeighbors(maze, nx, ny, nz));
                    int gdGoal = field[nIdx];

                    if (bestDir < 0
                            || safe > bestSafe
                            || (safe == bestSafe && nonOsc > bestNonOsc)
                            || (safe == bestSafe && nonOsc == bestNonOsc && gdAfter > bestGd)
                            || (safe == bestSafe && nonOsc == bestNonOsc && gdAfter == bestGd && exits > bestExits)
                            || (safe == bestSafe && nonOsc == bestNonOsc && gdAfter == bestGd && exits == bestExits && gdGoal < bestGoalDist)) {
                        bestDir = dir;
                        bestSafe = safe;
                        bestNonOsc = nonOsc;
                        bestExits = exits;
                        bestGd = gdAfter;
                        bestGoalDist = gdGoal;
                    }
                }
                if (bestDir >= 0) {
                    survival++;
                    recordPos(curIdx);
                    return new PlanChoice(bestDir, "smart_survival");
                }
            }
        }

        // 3. Normal O(1) gradient step along cached goal distance field
        int bestDir = -1;
        int bestDist = UNREACHABLE;
        for (int dir = 0; dir < 6; dir++) {
            int nx = current.x() + Point3.DIR_OFFSETS[dir][0];
            int ny = current.y() + Point3.DIR_OFFSETS[dir][1];
            int nz = current.z() + Point3.DIR_OFFSETS[dir][2];
            if (!maze.isOpen(nx, ny, nz)) continue;
            int nIdx = (nz * size + ny) * size + nx;
            if (activeGhost != null && nIdx == ghostIdx && nIdx != goalIdx) continue;
            if (field[nIdx] < bestDist) {
                bestDist = field[nIdx];
                bestDir = dir;
            }
        }
        if (bestDir >= 0) {
            gradient++;
            recordPos(curIdx);
            return new PlanChoice(bestDir, "gradient");
        }
        recordPos(curIdx);
        return fallbackOpenNeighbor(maze, current, activeGhost);
    }

    private void recordPos(int curIdx) {
        prevPrevPosIdx = prevPosIdx;
        prevPosIdx = curIdx;
    }

    private static int countOpenNeighbors(Maze maze, int x, int y, int z) {
        int c = 0;
        for (int dir = 0; dir < 6; dir++) {
            if (maze.isOpen(x + Point3.DIR_OFFSETS[dir][0], y + Point3.DIR_OFFSETS[dir][1], z + Point3.DIR_OFFSETS[dir][2])) {
                c++;
            }
        }
        return c;
    }

    /**
     * Self-healing move when node maze state is inconsistent (OOB goal or walled-in spawn after block import).
     * Walks toward the ghost if open neighbors exist, else picks any in-bounds direction so the node ticks/resets.
     */
    private PlanChoice recoveryMove(Maze maze, Point3 current, Point3 ghost) {
        int bestOpenDir = -1;
        int bestOpenDist = Integer.MAX_VALUE;
        int bestAnyDir = -1;
        int bestAnyDist = Integer.MAX_VALUE;
        for (int d = 0; d < 6; d++) {
            int[] off = Point3.DIR_OFFSETS[d];
            int nx = current.x() + off[0];
            int ny = current.y() + off[1];
            int nz = current.z() + off[2];
            if (!maze.inBounds(nx, ny, nz)) continue;
            int dist = ghost != null
                    ? Math.abs(nx - ghost.x()) + Math.abs(ny - ghost.y()) + Math.abs(nz - ghost.z())
                    : d;
            if (maze.isOpen(nx, ny, nz)) {
                if (dist < bestOpenDist) {
                    bestOpenDist = dist;
                    bestOpenDir = d;
                }
            }
            if (dist < bestAnyDist) {
                bestAnyDist = dist;
                bestAnyDir = d;
            }
        }
        if (bestOpenDir >= 0) return new PlanChoice(bestOpenDir, "recover");
        if (bestAnyDir >= 0) return new PlanChoice(bestAnyDir, "recover");
        return null;
    }

    private PlanChoice fallbackOpenNeighbor(Maze maze, Point3 current, Point3 ghost) {
        int size = maze.size();
        int ghostIdx = ghost != null ? ghost.toIndex(size) : -1;
        int fallback = -1;
        for (int dir = 0; dir < 6; dir++) {
            int nx = current.x() + Point3.DIR_OFFSETS[dir][0];
            int ny = current.y() + Point3.DIR_OFFSETS[dir][1];
            int nz = current.z() + Point3.DIR_OFFSETS[dir][2];
            if (!maze.isOpen(nx, ny, nz)) continue;
            int nIdx = (nz * size + ny) * size + nx;
            if (nIdx != ghostIdx) {
                return new PlanChoice(dir, "explore");
            }
            fallback = dir;
        }
        return fallback >= 0 ? new PlanChoice(fallback, "explore") : null;
    }

    private static int[] computeBfsField(Maze maze, Point3 target) {
        int size = maze.size();
        int sq = size * size;
        int total = maze.totalCells();
        int[] dist = new int[total];
        Arrays.fill(dist, UNREACHABLE);
        int tIdx = target.toIndex(size);
        if (!maze.inBounds(target.x(), target.y(), target.z())) {
            return dist;
        }
        int[] queue = new int[total];
        int head = 0, tail = 0;
        dist[tIdx] = 0;
        queue[tail++] = tIdx;

        while (head < tail) {
            int cur = queue[head++];
            int nd = dist[cur] + 1;
            int z = cur / sq;
            int rem = cur - z * sq;
            int y = rem / size;
            int x = rem - y * size;

            if (x + 1 < size) { int n = cur + 1; if (dist[n] == UNREACHABLE && maze.isOpenIndex(n)) { dist[n] = nd; queue[tail++] = n; } }
            if (x > 0)        { int n = cur - 1; if (dist[n] == UNREACHABLE && maze.isOpenIndex(n)) { dist[n] = nd; queue[tail++] = n; } }
            if (y + 1 < size) { int n = cur + size; if (dist[n] == UNREACHABLE && maze.isOpenIndex(n)) { dist[n] = nd; queue[tail++] = n; } }
            if (y > 0)        { int n = cur - size; if (dist[n] == UNREACHABLE && maze.isOpenIndex(n)) { dist[n] = nd; queue[tail++] = n; } }
            if (z + 1 < size) { int n = cur + sq; if (dist[n] == UNREACHABLE && maze.isOpenIndex(n)) { dist[n] = nd; queue[tail++] = n; } }
            if (z > 0)        { int n = cur - sq; if (dist[n] == UNREACHABLE && maze.isOpenIndex(n)) { dist[n] = nd; queue[tail++] = n; } }
        }
        return dist;
    }

    private record SearchNode(int f, int cost, int tick, long stateKey, int pos, int ghost, int acc)
            implements Comparable<SearchNode> {
        @Override
        public int compareTo(SearchNode o) {
            int c = Integer.compare(f, o.f);
            if (c != 0) return c;
            c = Integer.compare(cost, o.cost);
            return c != 0 ? c : Integer.compare(tick, o.tick);
        }
    }

    private static long packState(int pos, int ghost, int acc) {
        return (((long) pos) << 25) | (((long) ghost) << 1) | (acc & 1L);
    }

    private static List<int[]> smartLookahead(Maze maze, int startIdx, int goalIdx, int ghostIdx,
                                              int halfSteps, int[] goalField, FastGhost fg,
                                              int maxNodes, long maxNanos) {
        int size = maze.size();
        int sq = size * size;
        long s0 = packState(startIdx, ghostIdx, 1);

        PriorityQueue<SearchNode> heap = new PriorityQueue<>();
        Map<Long, Integer> best = new HashMap<>(1024);
        Map<Long, Long> came = new HashMap<>(1024);

        heap.add(new SearchNode(goalField[startIdx], 0, 0, s0, startIdx, ghostIdx, 1));
        best.put(s0, 0);

        int tick = 0;
        int expanded = 0;
        long deadline = System.nanoTime() + maxNanos;

        while (!heap.isEmpty()) {
            SearchNode cur = heap.poll();
            Integer recorded = best.get(cur.stateKey);
            if (recorded != null && cur.cost > recorded) continue;

            expanded++;
            if (expanded > maxNodes) break;
            if ((expanded & 31) == 0 && System.nanoTime() > deadline) break;

            Long prevKey = came.get(cur.stateKey);
            int prevPos = prevKey != null ? (int) (prevKey >>> 25) : -1;

            int steps = (cur.acc + halfSteps) / 2;
            int nacc = (cur.acc + halfSteps) & 1;

            int z = cur.pos / sq;
            int rem = cur.pos - z * sq;
            int y = rem / size;
            int x = rem - y * size;

            for (int dir = 0; dir < 6; dir++) {
                int nx = x + Point3.DIR_OFFSETS[dir][0];
                int ny = y + Point3.DIR_OFFSETS[dir][1];
                int nz = z + Point3.DIR_OFFSETS[dir][2];
                if (!maze.isOpen(nx, ny, nz)) continue;
                int nIdx = (nz * size + ny) * size + nx;
                if (goalField[nIdx] >= UNREACHABLE) continue;

                if (nIdx == goalIdx) {
                    List<int[]> states = new ArrayList<>();
                    states.add(new int[]{nIdx, cur.ghost});
                    long k = cur.stateKey;
                    while (true) {
                        int p = (int) (k >>> 25);
                        int g = (int) ((k >>> 1) & 0xFFFFFFL);
                        states.add(new int[]{p, g});
                        Long parent = came.get(k);
                        if (parent == null) break;
                        k = parent;
                    }
                    Collections.reverse(states);
                    return states;
                }
                if (nIdx == cur.ghost) continue;

                long adv = fg.advance(cur.ghost, nIdx, steps);
                if ((adv & 1L) != 0) continue; // ghost catches miner on this move
                int ng = (int) (adv >>> 1);

                long ns = packState(nIdx, ng, nacc);
                int nc = cur.cost + 1 + (nIdx == prevPos ? 2 : 0);
                Integer prevBest = best.get(ns);
                if (prevBest == null || nc < prevBest) {
                    best.put(ns, nc);
                    came.put(ns, cur.stateKey);
                    tick++;
                    heap.add(new SearchNode(nc + goalField[nIdx], nc, tick, ns, nIdx, ng, nacc));
                }
            }
        }
        return null;
    }

    /**
     * Exact node ghost stepping with early-exit BFS + memoized steps/distances.
     */
    private static final class FastGhost {
        private final Maze maze;
        private final int size;
        private final int sq;
        private final int total;
        private final int[] seen;
        private final int[] distBuf;
        private final int[] queue;
        private int epoch = 1;
        private final Map<Long, Integer> stepCache = new HashMap<>(4096);
        private final Map<Long, Integer> distCache = new HashMap<>(4096);

        FastGhost(Maze maze) {
            this.maze = maze;
            this.size = maze.size();
            this.sq = size * size;
            this.total = maze.totalCells();
            this.seen = new int[total];
            this.distBuf = new int[total];
            this.queue = new int[total];
        }

        int dist(int a, int b) {
            if (a == b) return 0;
            int lo = Math.min(a, b);
            int hi = Math.max(a, b);
            long key = (((long) lo) << 24) | hi;
            Integer cached = distCache.get(key);
            if (cached != null) return cached;

            int ep = ++epoch;
            int head = 0, tail = 0;
            seen[a] = ep;
            distBuf[a] = 0;
            queue[tail++] = a;
            int found = UNREACHABLE;

            while (head < tail) {
                int cur = queue[head++];
                int nd = distBuf[cur] + 1;
                int z = cur / sq;
                int rem = cur - z * sq;
                int y = rem / size;
                int x = rem - y * size;

                for (int dir = 0; dir < 6; dir++) {
                    int nx = x + Point3.DIR_OFFSETS[dir][0];
                    int ny = y + Point3.DIR_OFFSETS[dir][1];
                    int nz = z + Point3.DIR_OFFSETS[dir][2];
                    if (!maze.isOpen(nx, ny, nz)) continue;
                    int n = (nz * size + ny) * size + nx;
                    if (seen[n] == ep) continue;
                    if (n == b) {
                        found = nd;
                        head = tail;
                        break;
                    }
                    seen[n] = ep;
                    distBuf[n] = nd;
                    queue[tail++] = n;
                }
            }
            if (distCache.size() < MAX_CACHE_ENTRIES) {
                distCache.put(key, found);
            }
            return found;
        }

        int step(int ghost, int target) {
            if (ghost == target) return ghost;
            long key = (((long) ghost) << 24) | target;
            Integer cached = stepCache.get(key);
            if (cached != null) return cached;

            int gz = ghost / sq;
            int grem = ghost - gz * sq;
            int gy = grem / size;
            int gx = grem - gy * size;

            int[] need = new int[7];
            int needCount = 0;
            need[needCount++] = ghost;
            for (int dir = 0; dir < 6; dir++) {
                int nx = gx + Point3.DIR_OFFSETS[dir][0];
                int ny = gy + Point3.DIR_OFFSETS[dir][1];
                int nz = gz + Point3.DIR_OFFSETS[dir][2];
                if (maze.isOpen(nx, ny, nz)) {
                    need[needCount++] = (nz * size + ny) * size + nx;
                }
            }

            int ep = ++epoch;
            int head = 0, tail = 0;
            seen[target] = ep;
            distBuf[target] = 0;
            queue[tail++] = target;
            int remaining = needCount;
            for (int i = 0; i < needCount; i++) {
                if (need[i] == target) {
                    remaining--;
                    break;
                }
            }

            while (head < tail && remaining > 0) {
                int cur = queue[head++];
                int nd = distBuf[cur] + 1;
                int z = cur / sq;
                int rem = cur - z * sq;
                int y = rem / size;
                int x = rem - y * size;

                for (int dir = 0; dir < 6; dir++) {
                    int nx = x + Point3.DIR_OFFSETS[dir][0];
                    int ny = y + Point3.DIR_OFFSETS[dir][1];
                    int nz = z + Point3.DIR_OFFSETS[dir][2];
                    if (!maze.isOpen(nx, ny, nz)) continue;
                    int n = (nz * size + ny) * size + nx;
                    if (seen[n] == ep) continue;
                    seen[n] = ep;
                    distBuf[n] = nd;
                    queue[tail++] = n;
                    for (int i = 0; i < needCount; i++) {
                        if (need[i] == n) {
                            remaining--;
                            break;
                        }
                    }
                }
            }

            int nxt = ghost;
            if (seen[ghost] == ep && distBuf[ghost] > 0) {
                int want = distBuf[ghost] - 1;
                for (int dir = 0; dir < 6; dir++) {
                    int nx = gx + Point3.DIR_OFFSETS[dir][0];
                    int ny = gy + Point3.DIR_OFFSETS[dir][1];
                    int nz = gz + Point3.DIR_OFFSETS[dir][2];
                    if (!maze.isOpen(nx, ny, nz)) continue;
                    int n = (nz * size + ny) * size + nx;
                    if (seen[n] == ep && distBuf[n] == want) {
                        nxt = n;
                        break;
                    }
                }
            }

            if (stepCache.size() < MAX_CACHE_ENTRIES) {
                stepCache.put(key, nxt);
            }
            return nxt;
        }

        /**
         * Returns {@code (finalGhostIdx << 1) | (caught ? 1 : 0)}.
         */
        long advance(int ghost, int target, int steps) {
            int g = ghost;
            boolean caught = false;
            for (int i = 0; i < steps; i++) {
                if (g == target) {
                    caught = true;
                    break;
                }
                g = step(g, target);
                if (g == target) {
                    caught = true;
                    break;
                }
            }
            return (((long) g) << 1) | (caught ? 1L : 0L);
        }
    }
}
