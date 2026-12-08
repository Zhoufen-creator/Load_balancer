package ltm.lb.balancer.strategy;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.RequestContext;

public final class RoundRobin implements LoadBalancingStrategy {
    private final AtomicInteger counter;

    public RoundRobin() {
        this(0);
    }

    public RoundRobin(int start) {
        this.counter = new AtomicInteger(start);
    }

    @Override
    public String name() {
        return "ROUND_ROBIN";
    }

    @Override
    public Optional<Backend> select(List<Backend> candidates, RequestContext ctx) {
        int n = candidates.size();
        if (n == 0) {
            return Optional.empty();
        }
        return Optional.of(candidates.get(Math.floorMod(counter.getAndIncrement(), n)));
    }
}
