package ltm.lb.balancer.strategy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.metrics.LatencyEwma;
import ltm.lb.balancer.monitor.BackendMetrics;

/**
 * Computes the DWS score {@code S = Σ w_k·X_k / Σ w_k} over fresh components with {@code w_k > 0} (ARCHITECTURE §7.1,
 * D-021, D-023). Stateless and thread-safe: it reads only volatile/atomic fields of {@link Backend} and its
 * {@link BackendMetrics}; no I/O, no locks. Not final so tests can count calls.
 */
public class ScoreCalculator {
    /** Component names used in {@link Score#stale()}. */
    public static final String C = "C";
    public static final String M = "M";
    public static final String A = "A";
    public static final String R = "R";

    /**
     * Result for one backend. {@code c}, {@code m}, {@code r} are NaN when never received; they may be present but
     * stale (see {@link #stale()}). {@code load} is L, {@code capacity} is the K actually used.
     */
    public record Score(double c, double m, double a, double r, double score, int load, double capacity,
            List<String> stale) {
        public boolean isFresh(String component) {
            return !stale.contains(component);
        }
    }

    /** Score of {@code b} at {@code nowMillis} (same time base as the collector's / backend's {@code Clock}). */
    public Score score(Backend b, ScoringSettings s, long nowMillis) {
        BackendMetrics metrics = b.metrics();

        BackendMetrics.Reading cpu = metrics.cpuEwma();
        double c = cpu == null ? Double.NaN : clamp01(cpu.value());
        boolean cFresh = cpu != null && nowMillis - cpu.atMillis() <= s.metricStaleMs();

        BackendMetrics.Reading mem = metrics.memEwma();
        double m = mem == null ? Double.NaN : clamp01(mem.value());
        boolean mFresh = mem != null && nowMillis - mem.atMillis() <= s.metricStaleMs();

        int load = Math.max(0, b.load());
        double k = capacity(metrics, s);
        double a = load / (load + k);

        LatencyEwma ewma = b.latency();
        double lat = ewma.value();
        long latAt = ewma.lastSampleMillis();
        boolean rFresh = !Double.isNaN(lat) && latAt >= 0 && nowMillis - latAt <= s.latencyStaleMs();
        double r = Double.isNaN(lat) ? Double.NaN : latencyComponent(lat, s.latencyRefMs());

        double sum = 0;
        double wsum = 0;
        if (cFresh && s.wCpu() > 0) {
            sum += s.wCpu() * c;
            wsum += s.wCpu();
        }
        if (mFresh && s.wMem() > 0) {
            sum += s.wMem() * m;
            wsum += s.wMem();
        }
        if (s.wLoad() > 0) {
            sum += s.wLoad() * a;
            wsum += s.wLoad();
        }
        if (rFresh && s.wLatency() > 0) {
            sum += s.wLatency() * r;
            wsum += s.wLatency();
        }
        double score = wsum > 0 ? sum / wsum : a;

        List<String> stale;
        if (cFresh && mFresh && rFresh) {
            stale = List.of();
        } else {
            List<String> l = new ArrayList<>(3);
            if (!cFresh) {
                l.add(C);
            }
            if (!mFresh) {
                l.add(M);
            }
            if (!rFresh) {
                l.add(R);
            }
            stale = Collections.unmodifiableList(l);
        }
        return new Score(c, m, a, r, score, load, k, stale);
    }

    /**
     * Memory guard input (D-024): true when {@code b} has a fresh M above {@code s.memGuard()}. Reads only the memory
     * reading, so the guard does not cost a full score per candidate.
     */
    public static boolean memoryOverGuard(Backend b, ScoringSettings s, long nowMillis) {
        BackendMetrics.Reading mem = b.metrics().memEwma();
        return mem != null && nowMillis - mem.atMillis() <= s.metricStaleMs() && clamp01(mem.value()) > s.memGuard();
    }

    /** K = reported capacity if > 0, else {@code defaultCapacity}. */
    static double capacity(BackendMetrics metrics, ScoringSettings s) {
        BackendMetrics.Reading cap = metrics.capacity();
        return cap != null && cap.value() > 0 && !Double.isInfinite(cap.value()) ? cap.value() : s.defaultCapacity();
    }

    /** R = lat / (lat + ref), lat clamped to >= 0. */
    static double latencyComponent(double latMs, double refMs) {
        double lat = Math.max(0, latMs);
        return Double.isInfinite(lat) ? 1 : lat / (lat + refMs);
    }

    static double clamp01(double v) {
        if (Double.isNaN(v)) {
            return 0;
        }
        return Math.max(0, Math.min(1, v));
    }
}
