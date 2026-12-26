package com.winlator.cmod.renderer;

import java.util.Arrays;

/** Per-XServer counters. Only summary generation sorts or allocates sample arrays. */
public final class PresentationMetrics {
    private static final int PERIOD = 120;

    private static final class Samples {
        private final long[] times = new long[PERIOD];
        private int size, cursor;

        void add(long nanos) {
            times[cursor] = Math.max(0, nanos);
            cursor = (cursor + 1) % PERIOD;
            if (size < PERIOD) size++;
        }

        String summary() {
            if (size == 0) return "-";
            long[] sorted = Arrays.copyOf(times, size);
            Arrays.sort(sorted);
            long total = 0;
            for (long t : sorted) total += t;
            return (total / size / 1000) + "/" + (sorted[(95 * size - 1) / 100] / 1000)
                + "/" + (sorted[size - 1] / 1000);
        }
    }

    private final Samples intervals = new Samples(), locks = new Samples(), waits = new Samples(),
        copies = new Samples(), adoptions = new Samples();
    private long previousNs, arrivals, direct, copied, skipped, fallbacks, timeouts, errors, finishes;

    public synchronized void arrived(long nowNs) {
        if (arrivals++ > 0) intervals.add(nowNs - previousNs);
        previousNs = nowNs;
    }

    public synchronized void lockWait(long nanos) { locks.add(nanos); }

    public synchronized void fenceWait(long nanos, int status) {
        waits.add(nanos);
        if (status == GPUImage.FENCE_TIMEOUT) timeouts++;
        if (status == GPUImage.FENCE_ERROR) errors++;
    }

    public synchronized void glFinish() { finishes++; }
    public synchronized void fallback() { fallbacks++; }
    public synchronized void copy(long nanos) { copies.add(nanos); }

    /** Called once at the GL decision (including a skip). Caller logs only non-null summaries. */
    public synchronized String completed(boolean adopted, boolean zeroCopy, long nanos) {
        if (!adopted) skipped++;
        else {
            if (zeroCopy) direct++;
            else copied++;
            adoptions.add(nanos);
        }
        return (direct + copied + skipped) % PERIOD == 0 ? summary() : null;
    }

    public synchronized String summary() {
        return "present=" + arrivals + " zeroCopy=" + direct + " copy=" + copied + " skip=" + skipped
            + " fenceTimeout=" + timeouts + " fenceError=" + errors + " glFinish=" + finishes
            + " copyFallback=" + fallbacks + " last120Us(mean/p95/max) interval=" + intervals.summary() + " lock=" + locks.summary()
            + " eglWait=" + waits.summary() + " copyTime=" + copies.summary() + " glAdopt=" + adoptions.summary();
    }
}
