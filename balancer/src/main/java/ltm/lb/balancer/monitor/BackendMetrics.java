package ltm.lb.balancer.monitor;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * Metrics pulled from one backend's {@code GET /metrics}. One instance per {@code Backend}
 * instance, so a removed and re-added backend (same id) starts empty.
 *
 * <p>Readers never lock: every field is a volatile reference to an immutable {@link Reading} (value + time of its
 * last successful update, from the collector's {@code Clock}). Writes come only from {@link MetricsCollector}, which
 * runs at most one poll per backend at a time, so the EWMA read-modify-write has a single writer.
 */
public final class BackendMetrics {
    /** One field value and the {@code Clock.currentTimeMillis()} of its last successful update. */
    public record Reading(double value, long atMillis) {
    }

    /** Values parsed from one 200 response; {@code null} = not provided. */
    public record Sample(Double cpu, Double mem, Double capacity, Double inFlight, Map<String, Long> runtime) {
        public Sample(Double cpu, Double mem, Double capacity, Double inFlight) {
            this(cpu, mem, capacity, inFlight, Map.of());
        }
    }

    public final LongAdder memoryGuardExclusions = new LongAdder();
    public final LongAdder healthTimeouts = new LongAdder();
    public final LongAdder metricsTimeouts = new LongAdder();
    public final Episode down = new Episode();
    public final Episode stale = new Episode();
    private volatile Map<String, Long> runtime = Map.of();

    public Map<String, Long> runtime() { return runtime; }

    /** Cumulative duration includes an episode still in progress at snapshot time. */
    public static final class Episode {
        private long since = -1, transitions, duration;

        public synchronized void update(boolean active, long now) {
            if (active && since < 0) {
                since = now;
                transitions++;
            } else if (!active && since >= 0) {
                duration += Math.max(0, now - since);
                since = -1;
            }
        }

        public synchronized void write(Map<String, Object> target, String name, long now) {
            target.put(name + "Transitions", transitions);
            target.put(name + "DurationMs", duration + (since < 0 ? 0 : Math.max(0, now - since)));
        }
    }

    public void sampleStaleness(long now, long threshold) {
        Reading c = cpuEwma, m = memEwma;
        stale.update((c != null && now - c.atMillis() > threshold)
                || (m != null && now - m.atMillis() > threshold), now);
    }

    private volatile Reading cpuEwma;
    private volatile Reading memEwma;
    private volatile Reading capacity;
    private volatile Reading inFlight;
    private volatile long lastSuccessMillis = -1;
    private volatile boolean supported = true;
    private volatile long unsupportedAtMillis = -1;
    private final AtomicBoolean pollInFlight = new AtomicBoolean();

    /** Smoothed CPU (0–1), or {@code null} if never received. */
    public Reading cpuEwma() {
        return cpuEwma;
    }

    /** Smoothed memory ratio (0–1), or {@code null} if never received. */
    public Reading memEwma() {
        return memEwma;
    }

    /** Backend {@code capacity} (max concurrent), as-is, or {@code null} if never received. */
    public Reading capacity() {
        return capacity;
    }

    /** Backend {@code inFlight}, as-is, or {@code null} if never received. */
    public Reading inFlight() {
        return inFlight;
    }

    /** Time of the last successful poll (200 + valid JSON), or -1 if none yet. */
    public long lastSuccessMillis() {
        return lastSuccessMillis;
    }

    /** False after a {@code 404} on the metrics path (backend has no {@code /metrics}); true again on a later 200. */
    public boolean supported() {
        return supported;
    }

    /** Time of the last {@code 404}, or -1. */
    public long unsupportedAtMillis() {
        return unsupportedAtMillis;
    }

    /** True while a poll of this backend is running. */
    public boolean pollInFlight() {
        return pollInFlight.get();
    }

    /** True when nothing has ever been received (fresh instance). */
    public boolean isEmpty() {
        return cpuEwma == null && memEwma == null && capacity == null && inFlight == null && lastSuccessMillis < 0;
    }

    // ---- writer side (MetricsCollector only) ----

    boolean tryStartPoll() {
        return pollInFlight.compareAndSet(false, true);
    }

    void endPoll() {
        pollInFlight.set(false);
    }

    /** Apply one successful sample: EWMA for cpu/mem (first sample initializes), capacity/inFlight as-is. */
    void apply(Sample s, double alpha, long nowMillis) {
        if (s.cpu() != null) {
            cpuEwma = smooth(cpuEwma, s.cpu(), alpha, nowMillis);
        }
        if (s.mem() != null) {
            memEwma = smooth(memEwma, s.mem(), alpha, nowMillis);
        }
        if (s.capacity() != null) {
            capacity = new Reading(s.capacity(), nowMillis);
        }
        if (s.inFlight() != null) {
            inFlight = new Reading(s.inFlight(), nowMillis);
        }
        runtime = s.runtime();
        lastSuccessMillis = nowMillis;
        supported = true;
    }

    void markUnsupported(long nowMillis) {
        unsupportedAtMillis = nowMillis;
        supported = false;
    }

    private static Reading smooth(Reading prev, double sample, double alpha, long nowMillis) {
        double v = prev == null ? sample : alpha * sample + (1 - alpha) * prev.value();
        return new Reading(v, nowMillis);
    }
}
