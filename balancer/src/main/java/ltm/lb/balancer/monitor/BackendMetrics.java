package ltm.lb.balancer.monitor;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Metrics pulled from one backend's {@code GET /metrics} (ARCHITECTURE §10.1). One instance per {@code Backend}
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
    public record Sample(Double cpu, Double mem, Double capacity, Double inFlight) {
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
