package ltm.lb.loadgen;

import java.util.ArrayList;
import java.util.List;

/** Pure helpers for the experiment mode: percentiles, mean, sample standard deviation and order rotation. */
public final class ExperimentSummary {

    private ExperimentSummary() {
    }

    /**
     * Nearest-rank percentile of an ascending-sorted list (same method as the {@code http} mode report).
     *
     * @param p percentile in (0, 100]
     * @return the value, or 0 for an empty list
     */
    public static double percentile(List<Double> sorted, double p) {
        if (sorted.isEmpty()) {
            return 0;
        }
        int idx = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, idx)));
    }

    /** Arithmetic mean; 0 for an empty array. */
    public static double mean(double[] v) {
        if (v.length == 0) {
            return 0;
        }
        double s = 0;
        for (double x : v) {
            s += x;
        }
        return s / v.length;
    }

    /** Sample standard deviation (divides by n - 1); 0 when fewer than 2 values. */
    public static double sd(double[] v) {
        if (v.length < 2) {
            return 0;
        }
        double m = mean(v);
        double s = 0;
        for (double x : v) {
            s += (x - m) * (x - m);
        }
        return Math.sqrt(s / (v.length - 1));
    }

    /**
     * The list rotated left by {@code r} positions (r = 0: a, b, c; r = 1: b, c, a; r = 2: c, a, b), EXPERIMENTS §4.
     */
    public static <T> List<T> rotate(List<T> list, int r) {
        List<T> out = new ArrayList<>(list.size());
        int n = list.size();
        for (int i = 0; i < n; i++) {
            out.add(list.get(Math.floorMod(i + r, n)));
        }
        return out;
    }
}
