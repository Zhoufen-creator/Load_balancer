package ltm.lb.balancer.strategy;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.RequestContext;

/** Weighted least active requests: minimum (activeRequests + activeTunnels) / weight; ties rotate. */
public final class LeastActiveRequests implements LoadBalancingStrategy {
    private final AtomicInteger tie = new AtomicInteger();

    @Override
    public String name() {
        return "LEAST_ACTIVE_REQUESTS";
    }

    @Override
    public Optional<Backend> select(List<Backend> candidates, RequestContext ctx) {
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        List<Backend> best = new ArrayList<>(candidates.size());
        long bestLoad = 0;
        int bestW = 1;
        for (Backend b : candidates) {
            long load = b.load();
            int w = Math.max(1, b.weight());
            if (best.isEmpty()) {
                best.add(b);
                bestLoad = load;
                bestW = w;
                continue;
            }
            long lhs = load * bestW;
            long rhs = bestLoad * w;
            if (lhs < rhs) {
                best.clear();
                best.add(b);
                bestLoad = load;
                bestW = w;
            } else if (lhs == rhs) {
                best.add(b);
            }
        }
        return Optional.of(best.get(Math.floorMod(tie.getAndIncrement(), best.size())));
    }
}
