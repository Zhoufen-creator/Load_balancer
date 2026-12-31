package ltm.lb.balancer.health;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendPool;
import ltm.lb.balancer.core.BackendStatus;
import ltm.lb.balancer.core.EventSink;

/** Periodic + on-demand health probes driving each backend's state machine. */
public final class HealthChecker {
    private static final Logger LOG = Logger.getLogger(HealthChecker.class.getName());

    private final BackendPool pool;
    private final HealthProbe probe;
    private final int healthyThreshold;
    private final int unhealthyThreshold;
    private final EventSink events;
    private final Map<String, HealthStateMachine> machines = new ConcurrentHashMap<>();
    private final Map<String, AtomicBoolean> inFlight = new ConcurrentHashMap<>();
    private final AtomicBoolean allDownReported = new AtomicBoolean(false);
    private volatile boolean stopped;

    public HealthChecker(BackendPool pool, HealthProbe probe, int healthyThreshold, int unhealthyThreshold, EventSink events) {
        this.pool = pool;
        this.probe = probe;
        this.healthyThreshold = healthyThreshold;
        this.unhealthyThreshold = unhealthyThreshold;
        this.events = events;
        for (Backend b : pool.all()) {
            attach(b);
        }
        pool.addListener(new BackendPool.Listener() {
            @Override
            public void added(Backend b) {
                attach(b);
                probeNow(b);
            }

            @Override
            public void removed(Backend b) {
                detach(b);
            }
        });
    }

    private void attach(Backend b) {
        machines.computeIfAbsent(b.id(), k -> new HealthStateMachine(healthyThreshold, unhealthyThreshold));
        inFlight.computeIfAbsent(b.id(), k -> new AtomicBoolean());
        b.onPassiveFailure(() -> probeNow(b));
    }

    /** Forget a removed backend: drop its state machine so a later backend with the same id starts UNKNOWN. */
    private void detach(Backend b) {
        b.onPassiveFailure(() -> { });
        machines.remove(b.id());
        inFlight.remove(b.id());
    }

    /** True if this exact instance is still in the pool (removed backends are never probed or updated). */
    private boolean inPool(Backend b) {
        return pool.find(b.id()).orElse(null) == b;
    }

    /** One round: one virtual thread per backend (scheduler thread only dispatches). */
    public void runRound() {
        if (stopped) {
            return;
        }
        for (Backend b : pool.all()) {
            probeNow(b);
        }
    }

    /** Start a probe unless one is already in flight for this backend. */
    public void probeNow(Backend b) {
        if (stopped || !inPool(b)) {
            return;
        }
        AtomicBoolean flag = inFlight.computeIfAbsent(b.id(), k -> new AtomicBoolean());
        if (!flag.compareAndSet(false, true)) {
            return;
        }
        Thread.ofVirtual().name("health-" + b.id()).start(() -> {
            try {
                HealthProbe.Result r = probe.probe(b);
                apply(b, r);
            } catch (RuntimeException e) {
                LOG.warning("health probe crashed for " + b.id() + ": " + e);
            } finally {
                flag.set(false);
            }
        });
    }

    /** Synchronous round (used at startup so the LB starts with known states). */
    public void runRoundBlocking(long timeoutMs) {
        runRound();
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline && inFlight.values().stream().anyMatch(AtomicBoolean::get)) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    void apply(Backend b, HealthProbe.Result r) {
        if (!inPool(b)) {
            return;
        }
        if ("timeout".equals(r.error())) b.metrics().healthTimeouts.increment();
        b.lastProbe(new Backend.Probe(r.ok(), r.ms(), System.currentTimeMillis(), r.error()));
        HealthStateMachine m = machines.computeIfAbsent(b.id(), k -> new HealthStateMachine(healthyThreshold, unhealthyThreshold));
        BackendStatus before = m.status();
        BackendStatus next = m.onResult(r.ok());
        if (next == null) {
            return;
        }
        b.metrics().down.update(next == BackendStatus.DOWN, System.currentTimeMillis());
        b.status(next);
        pool.topologyChanged();
        if (next == BackendStatus.UP) {
            LOG.info("backend " + b.id() + " is UP (probe " + r.ms() + " ms)");
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("probeMs", r.ms());
            events.emit("INFO", "BACKEND_UP", b.id(), "Backend " + b.id() + " is UP" + (before == BackendStatus.UNKNOWN ? "" : " again"), d);
            allDownReported.set(false);
        } else {
            int closed = b.closeAllTunnels();
            String reason = r.error() == null ? "unhealthy" : r.error();
            int n = before == BackendStatus.UNKNOWN ? 1 : unhealthyThreshold;
            LOG.warning("backend " + b.id() + " is DOWN (" + reason + "), closed " + closed + " tunnels");
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("reason", reason);
            d.put("tunnelsClosed", closed);
            events.emit("WARN", "BACKEND_DOWN", b.id(),
                    "Backend " + b.id() + " is DOWN (" + n + " consecutive failed health check" + (n > 1 ? "s" : "") + ": " + reason + ")", d);
            if (pool.eligible().isEmpty() && allDownReported.compareAndSet(false, true)) {
                LOG.severe("all backends are DOWN");
                events.emit("ERROR", "ALL_BACKENDS_DOWN", null, "All backends are DOWN: requests get 503", new LinkedHashMap<>());
            }
        }
    }

    public void stop() {
        stopped = true;
    }
}
