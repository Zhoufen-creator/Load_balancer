package ltm.lb.balancer.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import ltm.lb.balancer.metrics.Metrics;
import ltm.lb.balancer.strategy.LoadBalancingStrategy;

/** Named list of backends plus the active strategy. Backends can be added/removed at runtime (Ext 2, FR-31). */
public final class BackendPool {
    /** Notified after a backend joins or leaves the pool (e.g. the health checker). */
    public interface Listener {
        void added(Backend b);

        void removed(Backend b);
    }

    private final String name;
    private final List<Backend> backends = new CopyOnWriteArrayList<>();
    private final AtomicReference<LoadBalancingStrategy> strategy;
    /** Backends scheduled for removal once idle (identity set: a re-added id is a different instance). */
    private final Set<Backend> pendingRemoval = ConcurrentHashMap.newKeySet();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();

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
        return choose(ctx, excluded, null);
    }

    private Optional<Backend> choose(RequestContext ctx, Collection<Backend> excluded, String pinnedId) {
        List<Backend> c = eligible();
        if (excluded != null && !excluded.isEmpty()) {
            c.removeAll(excluded);
        }
        if (c.isEmpty()) {
            return Optional.empty();
        }
        var pinned = StickySessions.pinnedById(pinnedId, c, null);
        return pinned.isPresent() ? pinned : strategy.get().select(c, ctx);
    }

    /** One reservation per backend attempt. Socket work and cookie parsing stay outside the pool lock. */
    public synchronized Optional<SelectionResult> selectAndReserve(RequestContext ctx, Collection<Backend> excluded,
                                                                  String pinnedId, Metrics metrics) {
        return choose(ctx, excluded, pinnedId).map(b -> new SelectionResult(b, metrics));
    }

    /** Owned by the request thread, including during a synchronous WebSocket relay. */
    public final class SelectionResult implements AutoCloseable {
        private final Backend backend;
        private final Metrics metrics;
        private boolean tunnel;
        private boolean closed;

        private SelectionResult(Backend backend, Metrics metrics) {
            this.backend = backend;
            this.metrics = metrics;
            backend.activeRequests().incrementAndGet();
            metrics.activeRequests.incrementAndGet();
        }

        public Backend backend() {
            return backend;
        }

        public void upgradeToTunnel() {
            synchronized (BackendPool.this) {
                if (closed || tunnel) throw new IllegalStateException("No active HTTP reservation");
                // Publish the tunnel first so removeIdle never sees an idle backend during handoff.
                backend.activeTunnels().incrementAndGet();
                metrics.activeTunnels.incrementAndGet();
                backend.activeRequests().decrementAndGet();
                metrics.activeRequests.decrementAndGet();
                tunnel = true;
            }
        }

        @Override
        public void close() {
            synchronized (BackendPool.this) {
                if (closed) return;
                closed = true;
                if (tunnel) {
                    backend.activeTunnels().decrementAndGet();
                    metrics.activeTunnels.decrementAndGet();
                } else {
                    backend.activeRequests().decrementAndGet();
                    metrics.activeRequests.decrementAndGet();
                }
            }
        }
    }

    public void topologyChanged() {
        strategy.get().onTopologyChange(backends);
    }

    public void addListener(Listener l) {
        listeners.add(l);
    }

    /**
     * Add {@code b} unless a backend with the same id exists. Returns the existing backend (pool unchanged) or
     * empty when {@code b} was added.
     */
    public Optional<Backend> addIfAbsent(Backend b) {
        synchronized (this) {
            Optional<Backend> existing = find(b.id());
            if (existing.isPresent()) {
                return existing;
            }
            backends.add(b);
            topologyChanged();
        }
        for (Listener l : listeners) {
            l.added(b);
        }
        return Optional.empty();
    }

    /** Remove this exact backend instance; returns false if it was not in the pool. */
    public boolean remove(Backend b) {
        synchronized (this) {
            pendingRemoval.remove(b);
            if (!backends.remove(b)) {
                return false;
            }
            topologyChanged();
        }
        for (Listener l : listeners) {
            l.removed(b);
        }
        return true;
    }

    /** Schedule {@code b} for removal once it has no active requests or tunnels; returns false if already scheduled. */
    public synchronized boolean markForRemoval(Backend b) {
        if (!backends.contains(b)) {
            return false;
        }
        return pendingRemoval.add(b);
    }

    public boolean isPendingRemoval(Backend b) {
        return pendingRemoval.contains(b);
    }

    /** Remove every backend scheduled for removal that is now idle; returns the removed backends. */
    public List<Backend> removeIdle() {
        List<Backend> out = new ArrayList<>();
        for (Backend b : pendingRemoval) {
            if (b.activeRequests().get() == 0 && b.activeTunnels().get() == 0 && remove(b)) {
                out.add(b);
            }
        }
        return out;
    }
}
