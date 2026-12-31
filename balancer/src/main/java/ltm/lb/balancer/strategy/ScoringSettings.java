package ltm.lb.balancer.strategy;

import java.util.Locale;

import ltm.lb.balancer.config.LbConfig;

/**
 * Immutable scoring configuration for {@link DynamicWeightedScoring}. Weights are always
 * normalized to sum 1. Kept behind an {@code AtomicReference} and replaced as a whole on live changes.
 */
public record ScoringSettings(double wCpu, double wMem, double wLoad, double wLatency, Selection selection,
        double latencyRefMs, double defaultCapacity, double memGuard, long metricStaleMs, long latencyStaleMs, boolean memoryGuardEnabled) {

    /** Selection mode: power of two choices (default) or argmin over all candidates (experiments only). */
    public enum Selection {
        P2C, BEST;

        /** Case-insensitive parse; throws {@link IllegalArgumentException} for anything else. */
        public static Selection parse(String s) {
            if (s == null) {
                throw new IllegalArgumentException("selection must be P2C or BEST (got null)");
            }
            try {
                return valueOf(s.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("selection must be P2C or BEST (got " + s + ")");
            }
        }
    }

    /** Normalizes the weights; throws {@link IllegalArgumentException} for invalid weights or a non-positive ref/K. */
    public ScoringSettings {
        double[] n = LbConfig.Weights.normalize(wCpu, wMem, wLoad, wLatency);
        wCpu = n[0];
        wMem = n[1];
        wLoad = n[2];
        wLatency = n[3];
        if (selection == null) {
            throw new IllegalArgumentException("selection is required");
        }
        if (!(latencyRefMs > 0) || Double.isInfinite(latencyRefMs)) {
            throw new IllegalArgumentException("latencyRefMs must be > 0");
        }
        if (!(defaultCapacity > 0) || Double.isInfinite(defaultCapacity)) {
            throw new IllegalArgumentException("defaultCapacity must be > 0");
        }
    }

    /** Built from the config section ({@code ConfigValidator} has already checked the values). */
    public static ScoringSettings from(LbConfig.ScoringConfig c) {
        LbConfig.Weights w = c.weights;
        return new ScoringSettings(w.cpu, w.mem, w.load, w.latency, Selection.parse(c.selection), c.latencyRefMs,
                c.defaultCapacity, c.memGuard, c.metricStaleMs, c.latencyStaleMs, c.memoryGuardEnabled);
    }

    /** Scoring defaults (0.35/0.15/0.30/0.20, P2C, 200 ms, K 8, guard 0.90, 3 s, 10 s). */
    public static ScoringSettings defaults() {
        return from(new LbConfig.ScoringConfig());
    }

    /** Copy with new weights (normalized). */
    public ScoringSettings withWeights(double cpu, double mem, double load, double latency) {
        return new ScoringSettings(cpu, mem, load, latency, selection, latencyRefMs, defaultCapacity, memGuard,
                metricStaleMs, latencyStaleMs, memoryGuardEnabled);
    }

    /** Copy with a new selection mode. */
    public ScoringSettings withSelection(Selection sel) {
        return new ScoringSettings(wCpu, wMem, wLoad, wLatency, sel, latencyRefMs, defaultCapacity, memGuard,
                metricStaleMs, latencyStaleMs, memoryGuardEnabled);
    }
}
