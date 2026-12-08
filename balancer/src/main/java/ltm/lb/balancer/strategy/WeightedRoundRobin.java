package ltm.lb.balancer.strategy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.RequestContext;

/** Smooth weighted round robin (nginx): weights 5:1:1 → A A B A C A A. */
public final class WeightedRoundRobin implements LoadBalancingStrategy {
    private final Map<String, Integer> current = new HashMap<>();

    @Override
    public String name() {
        return "WEIGHTED_ROUND_ROBIN";
    }

    @Override
    public synchronized Optional<Backend> select(List<Backend> candidates, RequestContext ctx) {
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        int total = 0;
        Backend best = null;
        int bestCw = Integer.MIN_VALUE;
        for (Backend b : candidates) {
            int w = b.weight();
            total += w;
            int cw = current.getOrDefault(b.id(), 0) + w;
            current.put(b.id(), cw);
            if (cw > bestCw) {
                bestCw = cw;
                best = b;
            }
        }
        current.put(best.id(), bestCw - total);
        return Optional.of(best);
    }

    @Override
    public synchronized void onTopologyChange(List<Backend> all) {
        current.clear();
    }
}
