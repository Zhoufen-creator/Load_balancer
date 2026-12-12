package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import ltm.lb.balancer.admin.ExperimentStore;

/** TESTING §6.1: ExperimentStore keeps the newest 200 results, newest last; clear empties it. */
class ExperimentStoreTest {

    static Map<String, Object> result(int n) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("scenario", "S1");
        r.put("label", "main");
        r.put("algorithm", "ROUND_ROBIN");
        r.put("repeat", (long) n);
        r.put("p95", 1.0 * n);
        return r;
    }

    @Test
    void keepsNewest200InOrder() {
        ExperimentStore s = new ExperimentStore();
        assertEquals(200, s.capacity());
        for (int i = 1; i <= 201; i++) {
            s.add(result(i));
        }
        List<Map<String, Object>> l = s.list();
        assertEquals(200, l.size());
        assertEquals(200, s.size());
        for (int i = 0; i < 200; i++) {
            assertEquals((long) (i + 2), l.get(i).get("repeat"), "index " + i);
        }
        assertEquals(201L, l.get(l.size() - 1).get("repeat"), "newest last");
    }

    @Test
    void clearEmptiesAndReportsRemovedCount() {
        ExperimentStore s = new ExperimentStore();
        s.add(result(1));
        s.add(result(2));
        assertEquals(2, s.clear());
        assertTrue(s.list().isEmpty());
        assertEquals(0, s.size());
        s.add(result(3));
        assertEquals(1, s.size());
    }

    @Test
    void listenersNotifiedOnEveryChangeAndVersionIncreases() {
        ExperimentStore s = new ExperimentStore();
        AtomicInteger calls = new AtomicInteger();
        List<Integer> sizesSeen = new ArrayList<>();
        s.addListener(() -> {
            calls.incrementAndGet();
            sizesSeen.add(s.size());
        });
        long v0 = s.version();
        s.add(result(1));
        s.add(result(2));
        s.clear();
        assertEquals(3, calls.get());
        assertEquals(List.of(1, 2, 0), sizesSeen);
        assertEquals(v0 + 3, s.version());
    }

    @Test
    void storedResultsAreCopiesAndListIsASnapshot() {
        ExperimentStore s = new ExperimentStore();
        Map<String, Object> r = result(1);
        s.add(r);
        r.put("p95", 999.0);
        List<Map<String, Object>> l = s.list();
        assertEquals(1.0, l.get(0).get("p95"));
        assertThrows(UnsupportedOperationException.class, () -> l.get(0).put("x", 1));
        s.add(result(2));
        assertEquals(1, l.size(), "earlier list() result is not affected by later adds");
    }

    @Test
    void concurrentAddsNeverExceedCapacity() throws InterruptedException {
        ExperimentStore s = new ExperimentStore(50);
        List<Thread> ts = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            ts.add(Thread.ofVirtual().start(() -> {
                for (int i = 0; i < 100; i++) {
                    s.add(result(i));
                }
            }));
        }
        for (Thread t : ts) {
            t.join();
        }
        assertEquals(50, s.size());
        assertEquals(800, s.version());
    }

    @Test
    void capacityMustBePositive() {
        assertThrows(IllegalArgumentException.class, () -> new ExperimentStore(0));
    }
}
