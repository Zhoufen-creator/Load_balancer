package ltm.lb.balancer.metrics;

/** Exponentially weighted moving average of latency in ms. */
public final class LatencyEwma {
    private final double alpha;
    private double value = Double.NaN;

    public LatencyEwma(double alpha) {
        this.alpha = alpha;
    }

    public synchronized void record(double ms) {
        value = Double.isNaN(value) ? ms : alpha * ms + (1 - alpha) * value;
    }

    /** NaN when nothing recorded yet. */
    public synchronized double value() {
        return value;
    }
}
