package ltm.lb.balancer.metrics;

import java.util.concurrent.atomic.AtomicLongArray;

import ltm.lb.common.util.Clock;

/**
 * Requests per second: 10 one-second buckets; reports the average of the last 3 complete seconds.
 *
 * <p>Lock-free: each bucket is one {@code long} packing (second key &lt;&lt; 32 | count), updated with CAS, so
 * {@link #mark()} on the request path takes no monitor and a bucket roll-over cannot lose a concurrent increment.
 */
public final class RpsMeter {
    private static final int BUCKETS = 10;
    private static final long KEY_MASK = 0x7FFF_FFFFL;
    private static final long EMPTY = -1L; // key 0xFFFFFFFF never equals (second & KEY_MASK)
    private final Clock clock;
    private final AtomicLongArray buckets = new AtomicLongArray(BUCKETS);

    public RpsMeter(Clock clock) {
        this.clock = clock;
        for (int i = 0; i < BUCKETS; i++) {
            buckets.set(i, EMPTY);
        }
    }

    private long nowSec() {
        return Math.floorDiv(clock.nanoTime(), 1_000_000_000L);
    }

    private static long key(long second) {
        return second & KEY_MASK;
    }

    public void mark() {
        long s = nowSec();
        int i = (int) Math.floorMod(s, BUCKETS);
        long k = key(s);
        while (true) {
            long cur = buckets.get(i);
            long next = (cur >>> 32) == k ? cur + 1 : (k << 32) | 1L;
            if (buckets.compareAndSet(i, cur, next)) {
                return;
            }
        }
    }

    public double rate() {
        long s = nowSec();
        long sum = 0;
        for (long sec = s - 3; sec <= s - 1; sec++) {
            long v = buckets.get((int) Math.floorMod(sec, BUCKETS));
            if ((v >>> 32) == key(sec)) {
                sum += v & 0xFFFF_FFFFL;
            }
        }
        return sum / 3.0;
    }
}
