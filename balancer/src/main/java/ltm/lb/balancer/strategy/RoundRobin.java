package ltm.lb.balancer.strategy;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.RequestContext;

public final class RoundRobin implements LoadBalancingStrategy {
    /** long counter: never overflows in practice, so the rotation never skips or repeats. */
    private final AtomicLong counter;

    public RoundRobin() {
        this(0);
    }

    public RoundRobin(long start) {
        this.counter = new AtomicLong(start);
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
        return Optional.of(candidates.get((int) Math.floorMod(counter.getAndIncrement(), (long) n)));
    }
}
