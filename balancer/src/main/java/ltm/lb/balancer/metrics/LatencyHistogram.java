package ltm.lb.balancer.metrics;

import java.util.concurrent.atomic.AtomicLongArray;

import ltm.lb.common.util.Clock;

/**
 * Latency percentiles over a 30 s sliding window (FR-34): fixed logarithmic buckets from 1 ms to 10 s.
 *
 * <p>Buckets: index 0 holds every sample {@code <= 1 ms} (so also {@code < 1 ms}); index {@code i} (1..80) holds
 * {@code (10^((i-1)/20), 10^(i/20)]} ms, i.e. 20 buckets per decade (ratio ~1.12); the last bucket (upper bound
 * 10 000 ms) also takes everything {@code >= 10 s}. A percentile is reported as the upper bound of the bucket that
 * holds its rank, rounded to 1 decimal.
 *
 * <p>Window: a ring of 30 one-second slots, each a row of {@value #BUCKETS} cells. Like {@link RpsMeter}, every cell
 * is one {@code long} packing {@code (second key << 32 | count)}, so there is no separate "clear the slot" step:
 * a cell whose key is not the current second counts as 0 for readers and is reset by the writer's CAS to
 * {@code (key << 32 | 1)}. Rotation therefore cannot race with a clear: concurrent writers of the new second either
 * win the reset CAS or retry and increment the fresh value, so no sample is lost. A writer that stalled long enough
 * for its slot to be reused by a newer second (&gt;= 30 s) drops its now-expired sample instead of wiping the newer
 * counts. {@link #record} is lock-free (no monitor, ARCHITECTURE §4.3 R3); readers take a best-effort snapshot.
 */
public final class LatencyHistogram {
    public static final int WINDOW_SECONDS = 30;
    /** Buckets per decade. */
    private static final int PER_DECADE = 20;
    /** Number of buckets: index 0 (&lt;= 1 ms) plus 4 decades (1 ms .. 10 s). */
    public static final int BUCKETS = 4 * PER_DECADE + 1;
    private static final double[] UPPER = new double[BUCKETS];
    private static final long KEY_MASK = 0x7FFF_FFFFL;
    private static final long COUNT_MASK = 0xFFFF_FFFFL;
    private static final long EMPTY = -1L; // key 0xFFFFFFFF never equals (second & KEY_MASK)

    static {
        for (int i = 0; i < BUCKETS; i++) {
            UPPER[i] = Math.pow(10, (double) i / PER_DECADE);
        }
        UPPER[0] = 1.0;
        UPPER[BUCKETS - 1] = 10_000.0;
    }

    /** Percentiles in ms (bucket upper bounds, 1 decimal). */
    public record Percentiles(double p50, double p95, double p99) {
    }

    private final Clock clock;
    private final AtomicLongArray cells = new AtomicLongArray(WINDOW_SECONDS * BUCKETS);

    public LatencyHistogram(Clock clock) {
        this.clock = clock;
        for (int i = 0; i < cells.length(); i++) {
            cells.set(i, EMPTY);
        }
    }

    /** Bucket index for a latency in ms: 0 for {@code <= 1 ms} (and NaN/negative), last for {@code >= 10 s}. */
    public static int bucketIndex(double ms) {
        if (!(ms > 1.0)) {
            return 0;
        }
        if (ms >= 10_000.0) {
            return BUCKETS - 1;
        }
        int i = (int) Math.ceil(Math.log10(ms) * PER_DECADE);
        // guard against log10 rounding right at a bound
        if (i > 1 && ms <= UPPER[i - 1]) {
            i--;
        } else if (i < BUCKETS - 1 && ms > UPPER[i]) {
            i++;
        }
        return Math.min(Math.max(i, 1), BUCKETS - 1);
    }

    /** Upper bound (ms) of bucket {@code i}. */
    public static double upperBound(int i) {
        return UPPER[i];
    }

    private long nowSec() {
        return Math.floorDiv(clock.nanoTime(), 1_000_000_000L);
    }

    private static long key(long second) {
        return second & KEY_MASK;
    }

    private static int base(long second) {
        return (int) Math.floorMod(second, WINDOW_SECONDS) * BUCKETS;
    }

    /** Records one sample (ms). Lock-free. */
    public void record(double ms) {
        long s = nowSec();
        int idx = base(s) + bucketIndex(ms);
        long k = key(s);
        while (true) {
            long cur = cells.get(idx);
            long next;
            if (cur != EMPTY && (cur >>> 32) == k) {
                next = cur + 1;
            } else {
                if (cur != EMPTY && isNewer(cur >>> 32, k)) {
                    return; // stalled writer: slot already reused by a newer second, sample is outside the window
                }
                next = (k << 32) | 1L;
            }
            if (cells.compareAndSet(idx, cur, next)) {
                return;
            }
        }
    }

    /** True when masked key {@code a} is a later second than {@code b} (by less than half the key range). */
    private static boolean isNewer(long a, long b) {
        long d = (a - b) & KEY_MASK;
        return d != 0 && d < (KEY_MASK >>> 1);
    }

    /** Merged bucket counts of the last 30 seconds (current second included). */
    public long[] counts() {
        long s = nowSec();
        long[] out = new long[BUCKETS];
        for (long sec = s - WINDOW_SECONDS + 1; sec <= s; sec++) {
            long k = key(sec);
            int b = base(sec);
            for (int i = 0; i < BUCKETS; i++) {
                long v = cells.get(b + i);
                if (v != EMPTY && (v >>> 32) == k) {
                    out[i] += v & COUNT_MASK;
                }
            }
        }
        return out;
    }

    /** Number of samples in the window. */
    public long count() {
        long n = 0;
        for (long c : counts()) {
            n += c;
        }
        return n;
    }

    /** p50/p95/p99 over the window, or {@code null} when the window is empty. Always p50 &lt;= p95 &lt;= p99. */
    public Percentiles percentiles() {
        long[] c = counts();
        long total = 0;
        for (long x : c) {
            total += x;
        }
        if (total == 0) {
            return null;
        }
        return new Percentiles(at(c, total, 0.50), at(c, total, 0.95), at(c, total, 0.99));
    }

    private static double at(long[] c, long total, double q) {
        long rank = Math.max(1, (long) Math.ceil(q * total));
        long cum = 0;
        int i = 0;
        for (; i < BUCKETS - 1; i++) {
            cum += c[i];
            if (cum >= rank) {
                break;
            }
        }
        return Math.round(UPPER[i] * 10) / 10.0;
    }
}
