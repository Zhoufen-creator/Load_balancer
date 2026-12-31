package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import ltm.lb.balancer.config.LbConfig;
import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.RequestContext;
import ltm.lb.balancer.monitor.BackendMetrics;
import ltm.lb.balancer.strategy.DynamicWeightedScoring;
import ltm.lb.balancer.strategy.ScoreCalculator;
import ltm.lb.balancer.strategy.ScoringSettings;
import ltm.lb.common.util.FakeClock;

/** ScoreCalculator and DWS selection. */
class ScoringTest {
    private static final double EPS = 1e-9;
    private static final RequestContext CTX = RequestContext.of("10.0.0.1");

    private final FakeClock clock = new FakeClock();
    private final ScoreCalculator calc = new ScoreCalculator();
    private final ScoringSettings defaults = ScoringSettings.defaults();

    // ---- helpers ----

    private Backend backend(String id) {
        return new Backend(id, "127.0.0.1", 1, 1, clock);
    }

    /** Applies one metrics sample at the current fake time (alpha 1 = value as-is) via the collector's writer hook. */
    private void metrics(Backend b, Double cpu, Double mem, Double capacity) {
        try {
            Method apply = BackendMetrics.class.getDeclaredMethod("apply", BackendMetrics.Sample.class, double.class,
                    long.class);
            apply.setAccessible(true);
            apply.invoke(b.metrics(), new BackendMetrics.Sample(cpu, mem, capacity, null), 1.0,
                    clock.currentTimeMillis());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private ScoreCalculator.Score score(Backend b, ScoringSettings s) {
        return calc.score(b, s, clock.currentTimeMillis());
    }

    private DynamicWeightedScoring dws(ScoringSettings s, Supplier<? extends Random> rnd) {
        return new DynamicWeightedScoring(new AtomicReference<>(s), clock, rnd, calc);
    }

    private DynamicWeightedScoring dws(ScoringSettings s, long seed) {
        Random r = new Random(seed);
        return dws(s, () -> r);
    }

    private static Map<String, Integer> pick(DynamicWeightedScoring d, List<Backend> cands, int times) {
        Map<String, Integer> counts = new HashMap<>();
        for (Backend b : cands) {
            counts.put(b.id(), 0);
        }
        for (int i = 0; i < times; i++) {
            counts.merge(d.select(cands, CTX).orElseThrow().id(), 1, Integer::sum);
        }
        return counts;
    }

    // ---- ScoreCalculator ----

    @Test
    void loadComponentIsLOverLPlusK() {
        int k = (int) defaults.defaultCapacity();
        double[] expected = {0, 0.5, 0.75};
        int[] loads = {0, k, 3 * k};
        for (int i = 0; i < loads.length; i++) {
            Backend b = backend("b" + i);
            b.activeRequests().set(loads[i]);
            assertEquals(expected[i], score(b, defaults).a(), EPS, "L=" + loads[i]);
        }
        Backend t = backend("t");
        t.activeRequests().set(k / 2);
        t.activeTunnels().set(k / 2);
        assertEquals(0.5, score(t, defaults).a(), EPS, "tunnels count in L");
        assertTrue(score(t, defaults).isFresh(ScoreCalculator.A));
    }

    @Test
    void latencyComponentIsLatOverLatPlusRef() {
        double ref = defaults.latencyRefMs();
        double[] lats = {0, ref, 3 * ref};
        double[] expected = {0, 0.5, 0.75};
        for (int i = 0; i < lats.length; i++) {
            Backend b = backend("b" + i);
            b.recordLatency(lats[i]);
            ScoreCalculator.Score s = score(b, defaults);
            assertEquals(expected[i], s.r(), EPS, "lat=" + lats[i]);
            assertTrue(s.isFresh(ScoreCalculator.R));
        }
    }

    @Test
    void cpuAndMemAreClampedToUnitRange() {
        Backend hi = backend("hi");
        metrics(hi, 1.7, 2.5, null);
        assertEquals(1.0, score(hi, defaults).c(), EPS);
        assertEquals(1.0, score(hi, defaults).m(), EPS);
        Backend lo = backend("lo");
        metrics(lo, -0.3, -1.0, null);
        assertEquals(0.0, score(lo, defaults).c(), EPS);
        assertEquals(0.0, score(lo, defaults).m(), EPS);
        Backend mid = backend("mid");
        metrics(mid, 0.42, 0.66, null);
        assertEquals(0.42, score(mid, defaults).c(), EPS);
        assertEquals(0.66, score(mid, defaults).m(), EPS);
    }

    @Test
    void workedExampleOfArchitecture71() {
        Backend a = backend("A");
        metrics(a, 0.08, 0.30, 8.0);
        a.activeRequests().set(3);
        a.recordLatency(25);
        Backend c = backend("C");
        metrics(c, 0.20, 0.30, 4.0);
        c.activeRequests().set(4);
        c.recordLatency(90);

        ScoreCalculator.Score sa = score(a, defaults);
        ScoreCalculator.Score sc = score(c, defaults);
        assertEquals(0.177, sa.score(), 0.001);
        assertEquals(0.327, sc.score(), 0.001);
        assertEquals(List.of(), sa.stale());
        assertEquals(0.27, sa.a(), 0.01);
        assertEquals(0.11, sa.r(), 0.01);
        assertEquals(0.50, sc.a(), 0.01);
        assertEquals(0.31, sc.r(), 0.01);

        // P2C draws {A, C} -> A wins
        DynamicWeightedScoring d = dws(defaults, 7);
        for (int i = 0; i < 50; i++) {
            assertSame(a, d.select(List.of(a, c), CTX).orElseThrow());
        }
    }

    @Test
    void staleCpuAndMemAreDroppedAndRenormalizedOverAAndR() {
        Backend b = backend("b");
        metrics(b, 0.9, 0.8, null);
        b.activeRequests().set(8); // A = 0.5
        clock.advanceMillis(defaults.metricStaleMs());
        b.recordLatency(defaults.latencyRefMs()); // R = 0.5... make R differ from A below
        b.recordLatency(defaults.latencyRefMs());
        // exactly metricStaleMs old: still fresh
        ScoreCalculator.Score fresh = score(b, defaults);
        assertEquals(List.of(), fresh.stale());

        clock.advanceMillis(1);
        b.activeRequests().set(24); // A = 0.75, R = 0.5
        ScoreCalculator.Score s = score(b, defaults);
        assertEquals(List.of(ScoreCalculator.C, ScoreCalculator.M), s.stale());
        double expected = (defaults.wLoad() * 0.75 + defaults.wLatency() * 0.5) / (defaults.wLoad() + defaults.wLatency());
        assertEquals(expected, s.score(), EPS);
        assertEquals(0.9, s.c(), EPS, "stale value is still reported for display");
    }

    @Test
    void staleOrMissingLatencyIsDropped() {
        ScoringSettings w = defaults.withWeights(0, 0, 1, 1); // A and R only
        Backend none = backend("none");
        none.activeRequests().set(8); // A = 0.5
        ScoreCalculator.Score s0 = score(none, w);
        assertTrue(s0.stale().contains(ScoreCalculator.R), "no sample yet -> R stale");
        assertEquals(0.5, s0.score(), EPS);

        Backend old = backend("old");
        old.activeRequests().set(8);
        old.recordLatency(3 * w.latencyRefMs()); // R = 0.75
        clock.advanceMillis(w.latencyStaleMs());
        assertEquals((0.5 + 0.75) / 2, score(old, w).score(), EPS, "exactly latencyStaleMs: fresh");
        clock.advanceMillis(1);
        ScoreCalculator.Score s1 = score(old, w);
        assertTrue(s1.stale().contains(ScoreCalculator.R));
        assertEquals(0.5, s1.score(), EPS, "R dropped, S over A only");
    }

    @Test
    void onlyStaleWeightedComponentsGiveSEqualsA() {
        ScoringSettings cpuOnly = defaults.withWeights(1, 0, 0, 0);
        Backend b = backend("b");
        metrics(b, 0.9, 0.1, null);
        b.activeRequests().set(2); // A = 2/10
        clock.advanceMillis(cpuOnly.metricStaleMs() + 1);
        ScoreCalculator.Score s = score(b, cpuOnly);
        assertTrue(s.stale().contains(ScoreCalculator.C));
        assertEquals(0.2, s.score(), EPS);
        assertEquals(s.a(), s.score(), EPS);

        Backend never = backend("never"); // no metrics at all
        never.activeRequests().set(8);
        assertEquals(0.5, score(never, cpuOnly).score(), EPS);
    }

    @Test
    void capacityNullUsesDefaultAndSmallerCapacityGivesHigherA() {
        Backend noCap = backend("noCap");
        metrics(noCap, 0.1, 0.1, null);
        noCap.activeRequests().set(4);
        ScoreCalculator.Score s = score(noCap, defaults);
        assertEquals(defaults.defaultCapacity(), s.capacity(), EPS);
        assertEquals(4.0 / (4 + defaults.defaultCapacity()), s.a(), EPS);

        Backend zeroCap = backend("zeroCap");
        metrics(zeroCap, 0.1, 0.1, 0.0);
        assertEquals(defaults.defaultCapacity(), score(zeroCap, defaults).capacity(), EPS, "capacity 0 -> default");

        Backend k4 = backend("k4");
        metrics(k4, 0.1, 0.1, 4.0);
        k4.activeRequests().set(4);
        Backend k8 = backend("k8");
        metrics(k8, 0.1, 0.1, 8.0);
        k8.activeRequests().set(4);
        ScoreCalculator.Score s4 = score(k4, defaults);
        ScoreCalculator.Score s8 = score(k8, defaults);
        assertEquals(0.5, s4.a(), EPS);
        assertEquals(4.0 / 12, s8.a(), EPS);
        assertTrue(s4.a() > s8.a());
        assertTrue(s4.score() > s8.score());
    }

    // ---- DWS selection ----

    @Test
    void oneCandidateIsReturnedWithoutRandomness() {
        AtomicInteger rngCalls = new AtomicInteger();
        DynamicWeightedScoring d = dws(defaults, () -> {
            rngCalls.incrementAndGet();
            throw new AssertionError("Random must not be used for one candidate");
        });
        Backend only = backend("only");
        assertSame(only, d.select(List.of(only), CTX).orElseThrow());
        assertTrue(d.select(List.of(), CTX).isEmpty());

        // memory guard leaves one candidate -> returned without randomness either
        Backend hot = backend("hot");
        metrics(hot, 0.0, 0.95, null);
        assertSame(only, d.select(List.of(hot, only), CTX).orElseThrow());
        assertEquals(0, rngCalls.get());
        assertEquals(DynamicWeightedScoring.NAME, d.name());
        assertEquals("DYNAMIC_WEIGHTED_SCORING", d.name());
    }

    @Test
    void twoCandidatesAlwaysLowerScoreThenLowerLoad() {
        Backend good = backend("good");
        metrics(good, 0.1, 0.2, null);
        Backend bad = backend("bad");
        metrics(bad, 0.6, 0.2, null);
        bad.weight(100); // static weight must be ignored
        DynamicWeightedScoring d = dws(defaults, 42);
        for (int i = 0; i < 500; i++) {
            assertSame(good, d.select(List.of(good, bad), CTX).orElseThrow());
            assertSame(good, d.select(List.of(bad, good), CTX).orElseThrow());
        }

        // tie on S (cpu-only weights, same cpu) -> lower L
        ScoringSettings cpuOnly = defaults.withWeights(1, 0, 0, 0);
        Backend x = backend("x");
        metrics(x, 0.3, 0.3, null);
        x.activeRequests().set(5);
        Backend y = backend("y");
        metrics(y, 0.3, 0.3, null);
        y.activeRequests().set(2);
        assertEquals(score(x, cpuOnly).score(), score(y, cpuOnly).score(), 0.0);
        DynamicWeightedScoring d2 = dws(cpuOnly, 3);
        for (int i = 0; i < 500; i++) {
            assertSame(y, d2.select(List.of(x, y), CTX).orElseThrow());
        }

        // full tie -> random, both get picked
        y.activeRequests().set(5);
        Map<String, Integer> counts = pick(d2, List.of(x, y), 1000);
        assertTrue(counts.get("x") > 300 && counts.get("y") > 300, counts.toString());
    }

    @Test
    void p2cTreatsNearlyEqualScoresAsATie() {
        // healthy idle servers: S differs only by latency noise (0.005) -> no server is starved
        ScoringSettings cpuOnly = defaults.withWeights(1, 0, 0, 0);
        Backend a = backend("A");
        metrics(a, 0.010, 0.1, null);
        Backend b = backend("B");
        metrics(b, 0.015, 0.1, null);
        Backend c = backend("C");
        metrics(c, 0.020, 0.1, null);
        Map<String, Integer> counts = pick(dws(cpuOnly, 11), List.of(a, b, c), 9_000);
        for (String id : List.of("A", "B", "C")) {
            assertTrue(counts.get(id) > 2_600 && counts.get(id) < 3_400, counts.toString()); // ~1/3 each
        }

        // inside the band the lower load still wins
        c.activeRequests().set(1);
        for (int i = 0; i < 200; i++) {
            assertSame(a, dws(cpuOnly, i).select(List.of(a, c), CTX).orElseThrow());
        }

        // just outside the band the lower score wins every time
        Backend d = backend("D");
        metrics(d, 0.010 + DynamicWeightedScoring.P2C_TIE_BAND + 0.001, 0.1, null);
        DynamicWeightedScoring dd = dws(cpuOnly, 5);
        for (int i = 0; i < 500; i++) {
            assertSame(a, dd.select(List.of(d, a), CTX).orElseThrow());
        }
    }

    @Test
    void threeCandidatesP2CFavoursLowestScore() {
        ScoringSettings cpuOnly = defaults.withWeights(1, 0, 0, 0);
        Backend low = backend("low");
        metrics(low, 0.1, 0.1, null);
        Backend mid = backend("mid");
        metrics(mid, 0.2, 0.1, null);
        Backend high = backend("high");
        metrics(high, 0.9, 0.1, null);
        assertEquals(0.1, score(low, cpuOnly).score(), EPS);
        assertEquals(0.2, score(mid, cpuOnly).score(), EPS);
        assertEquals(0.9, score(high, cpuOnly).score(), EPS);

        Map<String, Integer> counts = pick(dws(cpuOnly, 2026), List.of(high, low, mid), 10_000);
        assertTrue(counts.get("low") > counts.get("mid"), counts.toString());
        assertTrue(counts.get("mid") > counts.get("high"), counts.toString());
        assertTrue(counts.get("low") > 5_000, counts.toString()); // ~2/3 expected, not all (no herding)
        assertTrue(counts.get("mid") > 2_000, counts.toString());
    }

    @Test
    void bestAlwaysReturnsMinimumScoreAndTiesRotate() {
        ScoringSettings best = defaults.withWeights(1, 0, 0, 0).withSelection(ScoringSettings.Selection.BEST);
        Backend a = backend("a");
        metrics(a, 0.3, 0.1, null);
        Backend b = backend("b");
        metrics(b, 0.1, 0.1, null);
        Backend c = backend("c");
        metrics(c, 0.5, 0.1, null);
        DynamicWeightedScoring d = dws(best, 1);
        for (int i = 0; i < 100; i++) {
            assertSame(b, d.select(List.of(a, b, c), CTX).orElseThrow());
        }

        metrics(a, 0.1, 0.1, null); // a and b tie on the minimum
        List<String> seq = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            seq.add(d.select(List.of(a, b, c), CTX).orElseThrow().id());
        }
        for (int i = 1; i < seq.size(); i++) {
            assertNotEquals(seq.get(i - 1), seq.get(i), "ties rotate: " + seq);
        }
        assertTrue(seq.contains("a") && seq.contains("b") && !seq.contains("c"), seq.toString());
    }

    @Test
    void guardToggleSurvivesReweightAndCountsOnlyRealExclusions() {
        Backend hot = backend("hot"), other = backend("other");
        metrics(hot, 0.0, 0.99, null);
        metrics(other, 0.8, 0.3, null);
        var cfg = new LbConfig.ScoringConfig();
        for (boolean enabled : List.of(false, true)) {
            cfg.memoryGuardEnabled = enabled;
            var settings = ScoringSettings.from(cfg).withSelection(ScoringSettings.Selection.BEST).withWeights(1, 0, 0, 0);
            var d = dws(settings, 1);
            assertSame(enabled ? other : hot, d.select(List.of(hot, other), CTX).orElseThrow());
            assertSame(hot, d.select(List.of(hot), CTX).orElseThrow());
            assertEquals(enabled ? 1 : 0, hot.metrics().memoryGuardExclusions.sum());
        }
    }

    @Test
    void staleEpisodeExcludesMissingLatencyAndCountsRecoveryOnce() {
        Backend b = backend("a");
        metrics(b, 0.1, 0.2, null);
        long start = clock.currentTimeMillis();
        var m = b.metrics();
        m.sampleStaleness(start + 3000, 3000);
        m.sampleStaleness(start + 3100, 3000);
        m.sampleStaleness(start + 3300, 3000);
        Map<String, Object> out = new HashMap<>();
        m.stale.write(out, "stale", start + 3400);
        assertEquals(300L, out.get("staleDurationMs"));
        clock.advanceMillis(3500);
        metrics(b, 0.2, 0.3, null);
        m.sampleStaleness(start + 3500, 3000);
        m.stale.write(out, "stale", start + 5000);
        assertEquals(400L, out.get("staleDurationMs"));
        assertEquals(1L, out.get("staleTransitions"));
    }

    @Test
    void memoryGuardExcludesFreshHighMemoryUnlessAllExceed() {
        Backend hot = backend("hot");
        metrics(hot, 0.0, 0.95, null); // otherwise the best on cpu
        Backend b1 = backend("b1");
        metrics(b1, 0.8, 0.2, null);
        Backend b2 = backend("b2");
        metrics(b2, 0.9, 0.2, null);
        for (ScoringSettings s : List.of(defaults, defaults.withSelection(ScoringSettings.Selection.BEST),
                defaults.withWeights(1, 0, 0, 0))) {
            Map<String, Integer> counts = pick(dws(s, 11), List.of(hot, b1, b2), 2_000);
            assertEquals(0, counts.get("hot"), s + " " + counts);
        }

        // all exceed -> guard does not apply, hot (lowest S) is picked
        Backend hot2 = backend("hot2");
        metrics(hot2, 0.9, 0.97, null);
        DynamicWeightedScoring d = dws(defaults, 5);
        for (int i = 0; i < 200; i++) {
            assertSame(hot, d.select(List.of(hot, hot2), CTX).orElseThrow());
        }

        // stale M does not trigger the guard
        clock.advanceMillis(defaults.metricStaleMs() + 1);
        Map<String, Integer> counts = pick(dws(defaults.withSelection(ScoringSettings.Selection.BEST), 9),
                List.of(hot, backend("idle1"), backend("idle2")), 30);
        assertTrue(counts.get("hot") > 0, counts.toString());
    }

    @Test
    void p2cScoresAtMostTwoBackendsPerSelect() {
        AtomicInteger calls = new AtomicInteger();
        ScoreCalculator counting = new ScoreCalculator() {
            @Override
            public Score score(Backend b, ScoringSettings s, long nowMillis) {
                calls.incrementAndGet();
                return super.score(b, s, nowMillis);
            }
        };
        List<Backend> cands = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Backend b = backend("b" + i);
            metrics(b, 0.1 * i, 0.2, null);
            cands.add(b);
        }
        Random r = new Random(99);
        DynamicWeightedScoring d = new DynamicWeightedScoring(new AtomicReference<>(defaults), clock, () -> r, counting);
        for (int i = 0; i < 1_000; i++) {
            calls.set(0);
            d.select(cands, CTX);
            assertTrue(calls.get() <= 2, "scored " + calls.get());
        }
    }

    @Test
    void settingsReadLiveFromAtomicReference() {
        ScoringSettings cpuOnly = defaults.withWeights(1, 0, 0, 0);
        AtomicReference<ScoringSettings> ref = new AtomicReference<>(cpuOnly);
        Random r = new Random(1);
        DynamicWeightedScoring d = new DynamicWeightedScoring(ref, clock, () -> r, calc);
        Backend lowCpuBusy = backend("lowCpuBusy");
        metrics(lowCpuBusy, 0.1, 0.1, null);
        lowCpuBusy.activeRequests().set(20);
        Backend highCpuIdle = backend("highCpuIdle");
        metrics(highCpuIdle, 0.6, 0.1, null);
        assertSame(lowCpuBusy, d.select(List.of(lowCpuBusy, highCpuIdle), CTX).orElseThrow());
        ref.set(cpuOnly.withWeights(0, 0, 1, 0));
        assertSame(highCpuIdle, d.select(List.of(lowCpuBusy, highCpuIdle), CTX).orElseThrow());
    }

    // ---- ScoringSettings ----

    @Test
    void settingsNormalizeWeightsAndRejectInvalid() {
        LbConfig.ScoringConfig c = new LbConfig.ScoringConfig();
        c.weights = new LbConfig.Weights(2, 1, 2, 1);
        c.selection = "best";
        ScoringSettings s = ScoringSettings.from(c);
        assertEquals(1.0 / 3, s.wCpu(), EPS);
        assertEquals(1.0 / 6, s.wMem(), EPS);
        assertEquals(1.0 / 3, s.wLoad(), EPS);
        assertEquals(1.0 / 6, s.wLatency(), EPS);
        assertEquals(ScoringSettings.Selection.BEST, s.selection());
        assertEquals(0.35, defaults.wCpu(), EPS);
        assertEquals(ScoringSettings.Selection.P2C, defaults.selection());
        assertEquals(3000, defaults.metricStaleMs());
        assertEquals(10000, defaults.latencyStaleMs());

        assertThrows(IllegalArgumentException.class, () -> defaults.withWeights(0, 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> defaults.withWeights(-1, 1, 1, 1));
        c.selection = "RANDOM";
        assertThrows(IllegalArgumentException.class, () -> ScoringSettings.from(c));
    }
}
