package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.Test;

import ltm.lb.balancer.admin.DashboardHub;
import ltm.lb.balancer.admin.SnapshotBuilder;
import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendPool;
import ltm.lb.balancer.limit.RateLimiter;
import ltm.lb.balancer.metrics.LatencyHistogram;
import ltm.lb.balancer.metrics.Metrics;
import ltm.lb.balancer.strategy.RoundRobin;
import ltm.lb.common.util.FakeClock;

class LatencyHistogramTest {
    private static int idx(double ms) {
        return LatencyHistogram.bucketIndex(ms);
    }

    private static void assertWithinOneBucket(double expectedMs, double actualMs) {
        int d = Math.abs(idx(expectedMs) - idx(actualMs));
        assertTrue(d <= 1, "expected ~" + expectedMs + " ms, got " + actualMs + " ms (" + d + " buckets off)");
    }

    @Test
    void percentilesOf1To100() {
        FakeClock c = new FakeClock();
        LatencyHistogram h = new LatencyHistogram(c);
        for (int i = 1; i <= 100; i++) {
            h.record(i);
        }
        assertEquals(100, h.count());
        LatencyHistogram.Percentiles p = h.percentiles();
        assertNotNull(p);
        assertWithinOneBucket(50, p.p50());
        assertWithinOneBucket(95, p.p95());
        assertWithinOneBucket(99, p.p99());
        // 1 decimal place
        assertEquals(p.p50(), Math.round(p.p50() * 10) / 10.0, 0.0);
    }

    @Test
    void percentilesAreMonotonic() {
        FakeClock c = new FakeClock();
        LatencyHistogram h = new LatencyHistogram(c);
        java.util.Random r = new java.util.Random(42);
        for (int round = 0; round < 200; round++) {
            int n = 1 + r.nextInt(50);
            for (int i = 0; i < n; i++) {
                h.record(Math.exp(r.nextDouble() * 12) / 10); // ~0.1 ms .. ~16 s
            }
            LatencyHistogram.Percentiles p = h.percentiles();
            assertTrue(p.p50() <= p.p95() && p.p95() <= p.p99(), p.toString());
            c.advanceMillis(r.nextInt(3000));
        }
        LatencyHistogram single = new LatencyHistogram(c);
        single.record(7);
        LatencyHistogram.Percentiles p = single.percentiles();
        assertEquals(p.p50(), p.p99(), 0.0);
    }

    @Test
    void samplesOlderThan30sAreDropped() {
        FakeClock c = new FakeClock();
        LatencyHistogram h = new LatencyHistogram(c);
        assertNull(h.percentiles());
        h.record(5);
        c.advanceMillis(10_000);
        h.record(500);
        c.advanceMillis(19_000); // 29 s after the first sample: both still in the window
        assertEquals(2, h.count());
        c.advanceMillis(1_000); // 30 s: first sample gone
        assertEquals(1, h.count());
        assertEquals(LatencyHistogram.upperBound(idx(500)), h.percentiles().p50(), 0.05);
        c.advanceMillis(10_000); // 30 s after the second sample: window empty
        assertEquals(0, h.count());
        assertNull(h.percentiles());
        // slot reuse: the ring slot of an expired second starts from zero
        h.record(3);
        assertEquals(1, h.count());
    }

    @Test
    void outOfRangeSamplesGoToFirstAndLastBucket() {
        FakeClock c = new FakeClock();
        LatencyHistogram h = new LatencyHistogram(c);
        h.record(0.0);
        h.record(0.4);
        h.record(0.999);
        h.record(10_000);
        h.record(60_000);
        long[] counts = h.counts();
        assertEquals(3, counts[0]);
        assertEquals(2, counts[LatencyHistogram.BUCKETS - 1]);
        assertEquals(5, h.count());
        LatencyHistogram.Percentiles p = h.percentiles();
        assertEquals(1.0, p.p50(), 0.0);
        assertEquals(10_000.0, p.p99(), 0.0);
        assertEquals(0, idx(-1));
        assertEquals(1, idx(1.01));
        assertEquals(LatencyHistogram.BUCKETS - 1, idx(9_999));
        assertEquals(LatencyHistogram.BUCKETS - 2, idx(8_900));
    }

    @Test
    void bucketBoundsAreConsistent() {
        for (int i = 1; i < LatencyHistogram.BUCKETS; i++) {
            double ub = LatencyHistogram.upperBound(i);
            assertTrue(ub > LatencyHistogram.upperBound(i - 1));
            if (i < LatencyHistogram.BUCKETS - 1) {
                assertEquals(i, idx(ub), "upper bound belongs to its bucket");
                assertEquals(i + 1, idx(ub * 1.0001), "just above goes to next bucket");
            }
        }
    }

    @Test
    void concurrentWritesLoseNoSample() throws Exception {
        FakeClock c = new FakeClock();
        LatencyHistogram h = new LatencyHistogram(c);
        int threads = 8;
        int each = 20_000;
        // Phase 1: writers race while the clock crosses second boundaries (total < 30 s, so nothing expires).
        runWriters(h, threads, each, () -> {
            for (int i = 0; i < 10; i++) {
                c.advanceMillis(1_000);
                Thread.onSpinWait();
            }
        });
        assertEquals((long) threads * each, h.count());

        // Phase 2: rotation race. Every slot now holds stale counts; after 30 s each write must reset its cell
        // and concurrent writers of the same new second must not lose increments.
        c.advanceMillis(30_000);
        assertEquals(0, h.count());
        runWriters(h, threads, each, () -> { });
        assertEquals((long) threads * each, h.count());
    }

    private static void runWriters(LatencyHistogram h, int threads, int each, Runnable during) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> ts = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int seed = t;
            ts.add(Thread.ofPlatform().start(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < each; i++) {
                    h.record(1 + (i + seed) % 4); // few buckets -> heavy contention on the same cells
                }
            }));
        }
        start.countDown();
        during.run();
        for (Thread t : ts) {
            t.join();
        }
    }

    // ------------------------------------------------------------------ snapshot / hello

    @SuppressWarnings("unchecked")
    private static Map<String, Object> entry(SnapshotBuilder sb, String id) {
        for (Map<String, Object> b : (List<Map<String, Object>>) sb.build().get("backends")) {
            if (id.equals(b.get("id"))) {
                return b;
            }
        }
        throw new AssertionError("no backend " + id);
    }

    @Test
    @SuppressWarnings("unchecked")
    void snapshotHasLatencyPercentiles() {
        FakeClock c = new FakeClock();
        Backend a = new Backend("A", "127.0.0.1", 1, 1, c);
        Backend b = new Backend("B", "127.0.0.1", 2, 1, c);
        BackendPool pool = new BackendPool("default", List.of(a, b), new RoundRobin());
        SnapshotBuilder sb = new SnapshotBuilder(pool, new Metrics(c),
                new RateLimiter(new RateLimiter.Settings(false, 20, 10, true), c), c);
        Map<String, Object> ea = entry(sb, "A");
        assertTrue(ea.containsKey("latencyMs"));
        assertNull(ea.get("latencyMs"));
        for (int i = 1; i <= 100; i++) {
            a.recordLatency(i);
        }
        Map<String, Object> lm = (Map<String, Object>) entry(sb, "A").get("latencyMs");
        assertNotNull(lm);
        assertEquals(List.of("p50", "p95", "p99"), new ArrayList<>(lm.keySet()));
        assertWithinOneBucket(50, (Double) lm.get("p50"));
        assertWithinOneBucket(99, (Double) lm.get("p99"));
        assertNotNull(entry(sb, "A").get("latencyMsEwma"));
        Map<String, Object> eb = entry(sb, "B");
        assertTrue(eb.containsKey("latencyMs"));
        assertNull(eb.get("latencyMs"));
        // no traffic for 30 s -> null again
        c.advanceMillis(30_000);
        assertNull(entry(sb, "A").get("latencyMs"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void helloAdvertisesLatencyPercentiles() {
        Map<String, Object> hello = new DashboardHub(new FakeClock()).hello();
        assertEquals("hello", hello.get("type"));
        assertEquals(Boolean.TRUE, ((Map<String, Object>) hello.get("features")).get("latencyPercentiles"));
    }
}
