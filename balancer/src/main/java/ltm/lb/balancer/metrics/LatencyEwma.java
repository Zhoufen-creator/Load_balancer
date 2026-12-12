package ltm.lb.balancer.metrics;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Exponentially weighted moving average of latency in ms. Lock-free (CAS on the double's bits): no monitor per request.
 * Also keeps the time of the last sample so DWS can drop a stale R (D-023).
 * <p>
 * A sample that arrives more than {@code restartAfterMs} after the previous one restarts the average instead of being
 * blended in: an old value says nothing about the server now. Without this, a server that DWS stopped choosing (it was
 * slow) gets one fast request when its R goes stale, the fast sample only moves the old average by alpha, R is fresh
 * and high again, and the server keeps losing for many more stale periods although it is fast now.
 */
public final class LatencyEwma {
    private final double alpha;
    private final long restartAfterMs;
    private final AtomicLong bits = new AtomicLong(Double.doubleToRawLongBits(Double.NaN));
    private volatile long lastSampleMillis = -1;

    /** Never restarts. */
    public LatencyEwma(double alpha) {
        this(alpha, Long.MAX_VALUE);
    }

    /** @param restartAfterMs gap after which the next sample replaces the average */
    public LatencyEwma(double alpha, long restartAfterMs) {
        this.alpha = alpha;
        this.restartAfterMs = restartAfterMs;
    }

    /** Records a sample stamped with {@link System#currentTimeMillis()}. */
    public void record(double ms) {
        record(ms, System.currentTimeMillis());
    }

    /** Records a sample taken at {@code atMillis} (a {@code Clock.currentTimeMillis()} value). */
    public void record(double ms, long atMillis) {
        long last = lastSampleMillis;
        boolean restart = last >= 0 && atMillis - last > restartAfterMs;
        while (true) {
            long cur = bits.get();
            double v = Double.longBitsToDouble(cur);
            double next = Double.isNaN(v) || restart ? ms : alpha * ms + (1 - alpha) * v;
            if (bits.compareAndSet(cur, Double.doubleToRawLongBits(next))) {
                break;
            }
        }
        lastSampleMillis = atMillis;
    }

    /** NaN when nothing recorded yet. */
    public double value() {
        return Double.longBitsToDouble(bits.get());
    }

    /** Time of the last recorded sample, or -1 when nothing recorded yet. */
    public long lastSampleMillis() {
        return lastSampleMillis;
    }
}
