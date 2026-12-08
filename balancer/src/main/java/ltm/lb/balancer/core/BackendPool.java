package ltm.lb.balancer.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import ltm.lb.balancer.strategy.LoadBalancingStrategy;

/** Named list of backends plus the active strategy. */
public final class BackendPool {
    private final String name;
    private final List<Backend> backends = new CopyOnWriteArrayList<>();
    private final AtomicReference<LoadBalancingStrategy> strategy;

    public BackendPool(String name, List<Backend> backends, LoadBalancingStrategy strategy) {
        this.name = name;
        this.backends.addAll(backends);
        this.strategy = new AtomicReference<>(strategy);
        strategy.onTopologyChange(this.backends);
    }

    public String name() {
        return name;
    }

    public List<Backend> all() {
        return backends;
    }

    public Optional<Backend> find(String id) {
        return backends.stream().filter(b -> b.id().equals(id)).findFirst();
    }

    public LoadBalancingStrategy strategy() {
        return strategy.get();
    }

    /** Swap the strategy; returns the previous one. */
    public LoadBalancingStrategy setStrategy(LoadBalancingStrategy s) {
        s.onTopologyChange(backends);
        return strategy.getAndSet(s);
    }

    /** UP, non-draining backends in config order. */
    public List<Backend> eligible() {
        List<Backend> out = new ArrayList<>(backends.size());
        for (Backend b : backends) {
            if (b.isUp() && !b.draining()) {
                out.add(b);
            }
        }
        return out;
    }

    public Optional<Backend> select(RequestContext ctx, Collection<Backend> excluded) {
        List<Backend> c = eligible();
        if (excluded != null && !excluded.isEmpty()) {
            c.removeAll(excluded);
        }
        if (c.isEmpty()) {
            return Optional.empty();
        }
        return strategy.get().select(c, ctx);
    }

    public void topologyChanged() {
        strategy.get().onTopologyChange(backends);
    }
}
