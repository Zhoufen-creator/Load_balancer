package ltm.lb.balancer.strategy;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.RequestContext;
import ltm.lb.common.util.Clock;

/**
 * Dynamic Weighted Scoring: memory guard, then P2C (default) or BEST over the
 * score of {@link ScoreCalculator}. The static backend weight is not used. The select path only reads volatile/atomic
 * fields and the settings reference: no I/O, no locks.
 */
public final class DynamicWeightedScoring implements LoadBalancingStrategy {
    public static final String NAME = "DYNAMIC_WEIGHTED_SCORING";

    private final AtomicReference<ScoringSettings> settings;
    private final Clock clock;
    private final Supplier<? extends Random> random;
    private final ScoreCalculator calculator;
    private final AtomicInteger bestTie = new AtomicInteger();

    /** Production: {@link ThreadLocalRandom}. */
    public DynamicWeightedScoring(AtomicReference<ScoringSettings> settings, Clock clock) {
        this(settings, clock, ThreadLocalRandom::current, new ScoreCalculator());
    }

    /** Tests: seeded {@code Random} (wrap it in a supplier) and optionally a counting calculator. */
    public DynamicWeightedScoring(AtomicReference<ScoringSettings> settings, Clock clock,
            Supplier<? extends Random> random, ScoreCalculator calculator) {
        this.settings = settings;
        this.clock = clock;
        this.random = random;
        this.calculator = calculator;
    }

    @Override
    public String name() {
        return NAME;
    }

    /** The live settings reference (replaced as a whole by admin commands). */
    public AtomicReference<ScoringSettings> settings() {
        return settings;
    }

    public ScoreCalculator calculator() {
        return calculator;
    }

    @Override
    public Optional<Backend> select(List<Backend> candidates, RequestContext ctx) {
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        ScoringSettings s = settings.get();
        long now = clock.currentTimeMillis();
        List<Backend> list = applyMemoryGuard(candidates, s, now);
        int n = list.size();
        if (n == 1) {
            return Optional.of(list.get(0));
        }
        return Optional.of(s.selection() == ScoringSettings.Selection.BEST ? best(list, s, now) : p2c(list, s, now));
    }

    /** Drop candidates whose fresh M exceeds the guard, unless that drops all of them. */
    private static List<Backend> applyMemoryGuard(List<Backend> candidates, ScoringSettings s, long now) {
        if (!s.memoryGuardEnabled()) return candidates;
        List<Backend> kept = null;
        List<Backend> excluded = null;
        for (int i = 0; i < candidates.size(); i++) {
            Backend b = candidates.get(i);
            if (ScoreCalculator.memoryOverGuard(b, s, now)) {
                if (kept == null) {
                    kept = new ArrayList<>(candidates.subList(0, i));
                    excluded = new ArrayList<>();
                }
                excluded.add(b);
            } else if (kept != null) {
                kept.add(b);
            }
        }
        if (kept == null || kept.isEmpty()) return candidates;
        for (Backend b : excluded) b.metrics().memoryGuardExclusions.increment();
        return kept;
    }

    /**
     * Scores closer than this count as a tie in P2C. Healthy idle backends differ by ~0.001–0.005 (latency jitter of a
     * few ms); a strict comparison then sends a whole 1/3 of the pairs to whichever is ahead by noise, so traffic swings
     * between servers and the one that is behind by noise gets nothing. A genuinely loaded backend differs by 0.03+
     * (one more in-flight request with K 8 adds 0.033 to S), so it is still avoided.
     */
    public static final double P2C_TIE_BAND = 0.02;

    /** Two distinct uniform picks; lower S wins (within {@link #P2C_TIE_BAND} it is a tie), tie → lower L, tie → random. */
    private Backend p2c(List<Backend> list, ScoringSettings s, long now) {
        Random rnd = random.get();
        int n = list.size();
        int i = rnd.nextInt(n);
        int j = rnd.nextInt(n - 1);
        if (j >= i) {
            j++;
        }
        Backend x = list.get(i);
        Backend y = list.get(j);
        ScoreCalculator.Score sx = calculator.score(x, s, now);
        ScoreCalculator.Score sy = calculator.score(y, s, now);
        double diff = sx.score() - sy.score();
        int cmp = Math.abs(diff) < P2C_TIE_BAND ? 0 : (diff < 0 ? -1 : 1);
        if (cmp == 0) {
            cmp = Integer.compare(sx.load(), sy.load());
        }
        if (cmp == 0) {
            return rnd.nextBoolean() ? x : y;
        }
        return cmp < 0 ? x : y;
    }

    /** Minimum S over all candidates; ties rotate. */
    private Backend best(List<Backend> list, ScoringSettings s, long now) {
        List<Backend> tied = new ArrayList<>(2);
        double min = Double.POSITIVE_INFINITY;
        for (Backend b : list) {
            double v = calculator.score(b, s, now).score();
            if (v < min) {
                min = v;
                tied.clear();
                tied.add(b);
            } else if (v == min) {
                tied.add(b);
            }
        }
        if (tied.isEmpty()) {
            return list.get(0); // only if every score were NaN, which ScoreCalculator does not produce
        }
        return tied.size() == 1 ? tied.get(0) : tied.get(Math.floorMod(bestTie.getAndIncrement(), tied.size()));
    }
}
