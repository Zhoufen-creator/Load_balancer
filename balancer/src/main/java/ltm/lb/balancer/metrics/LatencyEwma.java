package ltm.lb.balancer.metrics;

import java.util.concurrent.atomic.AtomicLong;

/** Exponentially weighted moving average of latency in ms. Lock-free (CAS on the double's bits): no monitor per request. */
public final class LatencyEwma {
    private final double alpha;
    private final AtomicLong bits = new AtomicLong(Double.doubleToRawLongBits(Double.NaN));

    public LatencyEwma(double alpha) {
        this.alpha = alpha;
    }

    public void record(double ms) {
        while (true) {
            long cur = bits.get();
            double v = Double.longBitsToDouble(cur);
            double next = Double.isNaN(v) ? ms : alpha * ms + (1 - alpha) * v;
            if (bits.compareAndSet(cur, Double.doubleToRawLongBits(next))) {
                return;
            }
        }
    }

    /** NaN when nothing recorded yet. */
    public double value() {
        return Double.longBitsToDouble(bits.get());
    }
}
