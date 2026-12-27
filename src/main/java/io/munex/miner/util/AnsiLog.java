package io.munex.miner.util;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/**
 * Coloured ANSI terminal logging and 5-minute status report formatting.
 */
public final class AnsiLog {

    public static final String RESET = "\033[0m";
    public static final String BOLD = "\033[1m";
    public static final String DIM = "\033[2m";
    public static final String RED = "\033[31m";
    public static final String GREEN = "\033[32m";
    public static final String YELLOW = "\033[33m";
    public static final String BLUE = "\033[34m";
    public static final String MAGENTA = "\033[35m";
    public static final String CYAN = "\033[36m";
    public static final String WHITE = "\033[37m";

    public static final String BG_RED = "\033[41m";
    public static final String BG_GREEN = "\033[42m";
    public static final String BG_YELLOW = "\033[43m";
    public static final String BG_BLUE = "\033[44m";
    public static final String BG_MAGENTA = "\033[45m";

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    private AnsiLog() {}

    public static void banner() {
        System.out.println(MAGENTA + BOLD +
                "  ███╗   ███╗██╗   ██╗███╗   ██╗███████╗██╗  ██╗\n" +
                "  ████╗ ████║██║   ██║████╗  ██║██╔════╝╚██╗██╔╝\n" +
                "  ██╔████╔██║██║   ██║██╔██╗ ██║█████╗   ╚███╔╝ \n" +
                "  ██║╚██╔╝██║██║   ██║██║╚██╗██║██╔══╝   ██╔██╗ \n" +
                "  ██║ ╚═╝ ██║╚██████╔╝██║ ╚████║███████╗██╔╝ ██╗\n" +
                "  ╚═╝     ╚═╝ ╚═════╝ ╚═╝  ╚═══╝╚══════╝╚═╝  ╚═╝" + RESET);
        System.out.println(CYAN + "  ───  PC Miner (Java 21) · PoG MOVEV1 · Exact-Ghost + R63 Local Gen  ───" + RESET + "\n");
    }

    private static void log(String bg, String fg, String tag, String msg) {
        System.out.printf("%s%s%s %s%s%s%s %s%s%s%n",
                DIM, LocalTime.now().format(TS), RESET,
                BOLD, bg, tag, RESET,
                fg, msg, RESET);
    }

    public static void info(String fmt, Object... args) {
        log(BG_BLUE, CYAN, " info ", String.format(fmt, args));
    }

    public static void ok(String fmt, Object... args) {
        log(BG_GREEN, GREEN, "  ok  ", String.format(fmt, args));
    }

    public static void warn(String fmt, Object... args) {
        log(BG_YELLOW, YELLOW, " warn ", String.format(fmt, args));
    }

    public static void err(String fmt, Object... args) {
        log(BG_RED, RED, " err  ", String.format(fmt, args));
    }

    public static void mine(String fmt, Object... args) {
        log(BG_MAGENTA, MAGENTA, " mine ", String.format(fmt, args));
    }

    public static String formatMRate(double rate) {
        double r = Math.max(0.0, rate);
        if (r >= 1_000_000.0) return String.format("%.2f MM/s", r / 1_000_000.0);
        if (r >= 1_000.0) return String.format("%.2f kM/s", r / 1_000.0);
        return String.format("%.0f M/s", r);
    }

    public static void moveLine(String tag, String share, int accepted, int attempts,
                                String pos, String dir, String method, long nonce,
                                double paceSec, int size, long gc, long balanceSubs, double mRate) {
        String bg, fg, sym;
        switch (share) {
            case "accept" -> { bg = BG_GREEN; fg = GREEN; sym = "accepted"; }
            case "wall"   -> { bg = BG_YELLOW; fg = YELLOW; sym = "wall hit"; }
            case "goal"   -> { bg = BG_GREEN; fg = CYAN; sym = " goal!  "; }
            case "ghost"  -> { bg = BG_RED; fg = RED; sym = " ghost! "; }
            default       -> { bg = BG_RED; fg = RED; sym = "rejected"; }
        }
        double sr = attempts > 0 ? (accepted * 100.0 / attempts) : 100.0;
        String bal = String.format("%,.1f MCX | %s", balanceSubs / 1_000_000.0, formatMRate(mRate));
        System.out.printf("%s%s%s  %s%s %s %s  %s%s%-8s%s  %s%4d/%-4d%s %s(%5.1f%%)%s  %s%-12s%s  %s%-5s%s %s%-8s%s  %sn:%-5d%s  %s%.2fs%s  %s%d³ gc=%d%s  %s%s%s%n",
                DIM, LocalTime.now().format(TS), RESET,
                BOLD, bg, tag, RESET,
                BOLD, fg, sym, RESET,
                WHITE, accepted, attempts, RESET,
                YELLOW, sr, RESET,
                BOLD + WHITE, pos, RESET,
                BLUE, dir, RESET,
                DIM, method, RESET,
                CYAN, nonce, RESET,
                DIM, paceSec, RESET,
                MAGENTA, size, gc, RESET,
                BOLD + BLUE, bal, RESET);
    }

    public static synchronized void statusBox(String minerId, long uptimeSec, int blocks, int goals,
                                 int accepted, int attempts, int walls, int size, long gc,
                                 String pos, String goalPos, double diff, String blockId,
                                 long balanceSubs, double mRate) {
        long hrs = uptimeSec / 3600;
        long mins = (uptimeSec % 3600) / 60;
        long secs = uptimeSec % 60;
        double sr = attempts > 0 ? (accepted * 100.0 / attempts) : 100.0;
        System.out.println();
        System.out.println(CYAN + BOLD + "  ╔═════════════════════════════════════════════════════════════════╗" + RESET);
        System.out.println(CYAN + BOLD + "  ║" + RESET + "           " + BG_MAGENTA + BOLD + WHITE + " ★ MCX JAVA 21 MINER STATUS ★ " + RESET + "            " + CYAN + BOLD + "║" + RESET);
        System.out.println(CYAN + BOLD + "  ╠═════════════════════════════════════════════════════════════════╣" + RESET);
        System.out.printf(CYAN + BOLD + "  ║" + RESET + "  ● Miner ID:        %-43s " + CYAN + BOLD + "║" + RESET + "%n", minerId);
        System.out.printf(CYAN + BOLD + "  ║" + RESET + "  ● Uptime:          %-43s " + CYAN + BOLD + "║" + RESET + "%n", String.format("%dh %02dm %02ds", hrs, mins, secs));
        System.out.printf(CYAN + BOLD + "  ║" + RESET + "  ● Balance / Rate:  %-43s " + CYAN + BOLD + "║" + RESET + "%n", String.format("%,.4f MCX | %s", balanceSubs / 1_000_000.0, formatMRate(mRate)));
        System.out.printf(CYAN + BOLD + "  ║" + RESET + "  ● Blocks / Goals:  %-43s " + CYAN + BOLD + "║" + RESET + "%n", String.format("%d blocks  ·  %d goals", blocks, goals));
        System.out.printf(CYAN + BOLD + "  ║" + RESET + "  ● Moves / Walls:   %-43s " + CYAN + BOLD + "║" + RESET + "%n", String.format("%d/%d (%.1f%%)  ·  %d wall PoWs", accepted, attempts, sr, walls));
        System.out.printf(CYAN + BOLD + "  ║" + RESET + "  ● Maze:            %-43s " + CYAN + BOLD + "║" + RESET + "%n", String.format("%d³ gc=%d pos=%s goal=%s", size, gc, pos, goalPos));
        System.out.printf(CYAN + BOLD + "  ║" + RESET + "  ● Diff / Block:    %-43s " + CYAN + BOLD + "║" + RESET + "%n", String.format("%.1f  #%s", diff, blockId));
        System.out.println(CYAN + BOLD + "  ╚═════════════════════════════════════════════════════════════════╝" + RESET);
        System.out.println();
    }
}
