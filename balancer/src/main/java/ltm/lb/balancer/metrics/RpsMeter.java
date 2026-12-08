package ltm.lb.balancer.metrics;

import ltm.lb.common.util.Clock;

/** Requests per second: 10 one-second buckets; reports the average of the last 3 complete seconds. */
public final class RpsMeter {
    private static final int BUCKETS = 10;
    private final Clock clock;
    private final long[] seconds = new long[BUCKETS];
    private final long[] counts = new long[BUCKETS];

    public RpsMeter(Clock clock) {
        this.clock = clock;
        java.util.Arrays.fill(seconds, Long.MIN_VALUE);
    }

    private long nowSec() {
        return Math.floorDiv(clock.nanoTime(), 1_000_000_000L);
    }

    public synchronized void mark() {
        long s = nowSec();
        int i = (int) Math.floorMod(s, BUCKETS);
        if (seconds[i] != s) {
            seconds[i] = s;
            counts[i] = 0;
        }
        counts[i]++;
    }

    public synchronized double rate() {
        long s = nowSec();
        long sum = 0;
        for (long k = s - 3; k <= s - 1; k++) {
            int i = (int) Math.floorMod(k, BUCKETS);
            if (seconds[i] == k) {
                sum += counts[i];
            }
        }
        return sum / 3.0;
    }
}
