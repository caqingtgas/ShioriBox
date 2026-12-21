package com.winlator.cmod.xserver;

/**
 * Monotonic X11 server millisecond clock (never steps backwards on wall-clock NTP adjustments,
 * and skips the single 32-bit zero value reserved for X11 CurrentTime without introducing drift).
 */
public final class XServerClock {
    private static final long ORIGIN_NANOS = System.nanoTime();

    private XServerClock() {}

    /** Monotonic server time in milliseconds whose low 32 bits are never 0 (CurrentTime). */
    public static long nowMillis() {
        long ms = Math.max(0L, (System.nanoTime() - ORIGIN_NANOS) / 1_000_000L) + 1L;
        return ((int)ms == 0) ? ms + 1L : ms;
    }

    /** 32-bit X11 TIMESTAMP derived from a monotonic millisecond value (never 0 / CurrentTime). */
    public static int toX11Timestamp(long monotonicMillis) {
        int ts = (int)monotonicMillis;
        return ts == 0 ? 1 : ts;
    }

    /** Current 32-bit X11 TIMESTAMP (never 0 / CurrentTime). */
    public static int currentTimestamp() {
        return (int)nowMillis();
    }
}
