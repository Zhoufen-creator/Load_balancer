package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.Test;

import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.RequestContext;
import ltm.lb.balancer.strategy.IpHash;
import ltm.lb.balancer.strategy.LeastActiveRequests;
import ltm.lb.balancer.strategy.LoadBalancingStrategy;
import ltm.lb.balancer.strategy.RoundRobin;
import ltm.lb.balancer.strategy.Strategies;
import ltm.lb.balancer.strategy.WeightedRoundRobin;

class StrategiesTest {
    static final RequestContext CTX = RequestContext.of("10.0.0.1");

    static List<Backend> abc(int wa, int wb, int wc) {
        return new ArrayList<>(List.of(new Backend("A", "h", 1, wa), new Backend("B", "h", 2, wb), new Backend("C", "h", 3, wc)));
    }

    static String seq(LoadBalancingStrategy s, List<Backend> c, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(s.select(c, CTX).orElseThrow().id());
        }
        return sb.toString();
    }

    @Test
    void roundRobin() {
        assertEquals("ABCABC", seq(new RoundRobin(), abc(1, 1, 1), 6));
    }

    @Test
    void roundRobinSurvivesOverflow() {
        String s = seq(new RoundRobin(Integer.MAX_VALUE - 1), abc(1, 1, 1), 6);
        // no exception and still cycles through all three
        assertTrue(s.contains("A") && s.contains("B") && s.contains("C"));
        for (int i = 1; i < s.length(); i++) {
            assertTrue(s.charAt(i) != s.charAt(i - 1), s);
        }
    }

    @Test
    void smoothWeighted() {
        assertEquals("AABACAA".repeat(2), seq(new WeightedRoundRobin(), abc(5, 1, 1), 14));
        Map<String, Integer> count = new HashMap<>();
        WeightedRoundRobin w = new WeightedRoundRobin();
        List<Backend> c = abc(3, 1, 1);
        for (int i = 0; i < 500; i++) {
            count.merge(w.select(c, CTX).orElseThrow().id(), 1, Integer::sum);
        }
        assertEquals(Map.of("A", 300, "B", 100, "C", 100), count);
    }

    @Test
    void weightChangeResetsSequence() {
        WeightedRoundRobin w = new WeightedRoundRobin();
        List<Backend> c = abc(5, 1, 1);
        seq(w, c, 3);
        w.onTopologyChange(c);
        assertEquals("AABACAA", seq(w, c, 7));
    }

    @Test
    void leastActiveRequests() {
        List<Backend> c = abc(1, 1, 1);
        c.get(0).activeRequests().set(5);
        c.get(1).activeRequests().set(1);
        c.get(2).activeTunnels().set(3);
        assertEquals("B", new LeastActiveRequests().select(c, CTX).orElseThrow().id());
        // weighted: A load 4 weight 4 (=1) beats B load 2 weight 1 (=2)
        List<Backend> w = abc(4, 1, 1);
        w.get(0).activeRequests().set(4);
        w.get(1).activeRequests().set(2);
        w.get(2).activeRequests().set(2);
        assertEquals("A", new LeastActiveRequests().select(w, CTX).orElseThrow().id());
        // ties rotate
        assertEquals("ABCABC", seq(new LeastActiveRequests(), abc(1, 1, 1), 6));
    }

    @Test
    void ipHashStickyAndMinimalDisruption() {
        IpHash h = new IpHash();
        List<Backend> c = abc(1, 1, 1);
        String first = h.select(c, RequestContext.of("192.168.1.20")).orElseThrow().id();
        for (int i = 0; i < 1000; i++) {
            assertEquals(first, h.select(c, RequestContext.of("192.168.1.20")).orElseThrow().id());
        }
        Random r = new Random(42);
        Map<String, String> before = new HashMap<>();
        for (int i = 0; i < 1000; i++) {
            String ip = r.nextInt(256) + "." + r.nextInt(256) + "." + r.nextInt(256) + "." + r.nextInt(256);
            before.put(ip, h.select(c, RequestContext.of(ip)).orElseThrow().id());
        }
        List<Backend> withoutB = new ArrayList<>(c);
        withoutB.remove(1);
        int moved = 0;
        for (Map.Entry<String, String> e : before.entrySet()) {
            String after = h.select(withoutB, RequestContext.of(e.getKey())).orElseThrow().id();
            if (e.getValue().equals("B")) {
                moved++;
            } else {
                assertEquals(e.getValue(), after, "client not on B must stay");
            }
        }
        assertTrue(moved > 200 && moved < 470, "about a third of clients were on B: " + moved);
    }

    @Test
    void byNameMapsLegacyAlias() {
        assertEquals("LEAST_ACTIVE_REQUESTS", Strategies.byName("LEAST_CONNECTIONS").name());
        assertEquals("LEAST_ACTIVE_REQUESTS", Strategies.byName("LEAST_ACTIVE_REQUESTS").name());
        assertEquals("LEAST_ACTIVE_REQUESTS", Strategies.canonicalName("LEAST_CONNECTIONS"));
        assertTrue(Strategies.NAMES.contains("LEAST_ACTIVE_REQUESTS"));
        assertTrue(!Strategies.NAMES.contains("LEAST_CONNECTIONS"));
        assertTrue(Strategies.isKnown("LEAST_CONNECTIONS"));
        assertTrue(!Strategies.isKnown("NOPE"));
    }

    @Test
    void emptyCandidates() {
        for (String n : Strategies.NAMES) {
            assertTrue(Strategies.create(n).select(List.of(), CTX).isEmpty(), n);
        }
    }
}
