package ltm.lb.balancer.metrics;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Exponentially weighted moving average of latency in ms. Lock-free (CAS on the double's bits): no monitor per request.
 * Also keeps the time of the last sample so DWS can drop a stale R (D-023).
 */
public final class LatencyEwma {
    private final double alpha;
    private final AtomicLong bits = new AtomicLong(Double.doubleToRawLongBits(Double.NaN));
    private volatile long lastSampleMillis = -1;

    public LatencyEwma(double alpha) {
        this.alpha = alpha;
    }

    /** Records a sample stamped with {@link System#currentTimeMillis()}. */
    public void record(double ms) {
        record(ms, System.currentTimeMillis());
    }

    /** Records a sample taken at {@code atMillis} (a {@code Clock.currentTimeMillis()} value). */
    public void record(double ms, long atMillis) {
        while (true) {
            long cur = bits.get();
            double v = Double.longBitsToDouble(cur);
            double next = Double.isNaN(v) ? ms : alpha * ms + (1 - alpha) * v;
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
