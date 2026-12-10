package ltm.lb.balancer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

import ltm.lb.balancer.admin.AdminServer;
import ltm.lb.balancer.admin.CommandHandler;
import ltm.lb.balancer.admin.DashboardHub;
import ltm.lb.balancer.admin.RegistrationHandler;
import ltm.lb.balancer.admin.SnapshotBuilder;
import ltm.lb.balancer.config.LbConfig;
import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendPool;
import ltm.lb.balancer.core.EventSink;
import ltm.lb.balancer.core.Router;
import ltm.lb.balancer.health.HealthChecker;
import ltm.lb.balancer.health.HealthProbe;
import ltm.lb.balancer.limit.ConnectionLimiter;
import ltm.lb.balancer.limit.RateLimiter;
import ltm.lb.balancer.metrics.AccessLog;
import ltm.lb.balancer.metrics.Metrics;
import ltm.lb.balancer.proxy.HeaderRewriter;
import ltm.lb.balancer.proxy.ProxyContext;
import ltm.lb.balancer.proxy.ProxyServer;
import ltm.lb.balancer.strategy.Strategies;
import ltm.lb.common.util.Clock;
import ltm.lb.common.util.Ids;

/** All LB components wired together; no static state, so tests can run several instances on port 0. */
public final class LoadBalancer {
    private static final Logger LOG = Logger.getLogger(LoadBalancer.class.getName());
    private static final long RATE_WINDOW_SEC = 5;
    private static final long REMOVAL_SWEEP_MS = 250;

    private final LbConfig cfg;
    private final Clock clock;
    private final BackendPool pool;
    private final Metrics metrics;
    private final RateLimiter rateLimiter;
    private final DashboardHub hub;
    private final HealthChecker health;
    private final ProxyContext proxyCtx;
    private final ProxyServer proxy;
    private final AdminServer admin;
    private final SnapshotBuilder snapshots;
    private final CommandHandler commands;
    private ScheduledExecutorService scheduler;
    private volatile boolean stopped;

    public LoadBalancer(LbConfig cfg) {
        this(cfg, Clock.SYSTEM);
    }

    public LoadBalancer(LbConfig cfg, Clock clock) {
        this.cfg = cfg;
        this.clock = clock;
        List<Backend> backends = new ArrayList<>();
        for (LbConfig.BackendDef d : cfg.backends) {
            backends.add(new Backend(d.id, d.host, d.port, d.weight));
        }
        this.pool = new BackendPool("default", backends, Strategies.create(cfg.algorithm));
        this.metrics = new Metrics(clock);
        this.rateLimiter = new RateLimiter(new RateLimiter.Settings(cfg.rateLimit.enabled, cfg.rateLimit.capacity,
                cfg.rateLimit.refillPerSecond, cfg.rateLimit.exemptLoopback), clock);
        this.hub = new DashboardHub(clock, cfg.stickyCookie != null && cfg.stickyCookie.enabled);
        this.health = new HealthChecker(pool, new HealthProbe(cfg.healthCheck.path, cfg.healthCheck.timeoutMs),
                cfg.healthCheck.healthyThreshold, cfg.healthCheck.unhealthyThreshold, hub);
        ConnectionLimiter connLimiter = new ConnectionLimiter(cfg.limits.maxConnectionsPerIp, cfg.limits.maxConnectionsTotal, rateLimiter::isExempt);
        this.proxyCtx = new ProxyContext(cfg, new Router(pool), rateLimiter, connLimiter, metrics, new AccessLog(cfg.logging.accessLog),
                new HeaderRewriter(new Ids()), hub);
        this.proxy = new ProxyServer(proxyCtx);
        this.snapshots = new SnapshotBuilder(pool, metrics, rateLimiter, clock);
        this.commands = new CommandHandler(pool, rateLimiter, hub);
        hub.wire(snapshots, commands);
        this.admin = new AdminServer(hub, snapshots, new RegistrationHandler(commands), cfg.admin.token);
    }

    /** Startup order (ARCHITECTURE §15): scheduler → first health round → admin plane → data plane. */
    public LoadBalancer start() throws IOException {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "lb-scheduler");
            t.setDaemon(true);
            return t;
        });
        health.runRoundBlocking(cfg.healthCheck.timeoutMs + 200L);
        schedule(health::runRound, cfg.healthCheck.intervalMs, cfg.healthCheck.intervalMs);
        schedule(hub::broadcastSnapshot, cfg.admin.snapshotIntervalMs, cfg.admin.snapshotIntervalMs);
        schedule(() -> rateLimiter.evictIdle(120_000), 60_000, 60_000);
        schedule(this::rateLimitWindow, RATE_WINDOW_SEC * 1000, RATE_WINDOW_SEC * 1000);
        schedule(() -> hub.pingAll(20_000, 10_000), 5_000, 5_000);
        schedule(() -> removeIdleBackends(pool, hub), REMOVAL_SWEEP_MS, REMOVAL_SWEEP_MS);
        admin.start(cfg.admin.host, cfg.admin.port);
        proxy.start(cfg.listen.host, cfg.listen.port);
        return this;
    }

    private void schedule(Runnable r, long initialMs, long periodMs) {
        scheduler.scheduleAtFixedRate(() -> {
            try {
                r.run();
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "scheduled task failed", e);
            }
        }, initialMs, periodMs, TimeUnit.MILLISECONDS);
    }

    /** remove_backend sweep (FR-31): drop backends scheduled for removal once they have no requests or tunnels. */
    static List<Backend> removeIdleBackends(BackendPool pool, EventSink events) {
        List<Backend> removed = pool.removeIdle();
        for (Backend b : removed) {
            LOG.info("backend " + b.id() + " removed (" + b.host() + ":" + b.port() + ")");
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("host", b.host());
            d.put("port", b.port());
            d.put("weight", b.weight());
            events.emit("INFO", "BACKEND_REMOVED", b.id(), "Backend " + b.id() + " removed from the pool", d);
        }
        return removed;
    }

    private void rateLimitWindow() {
        for (Map.Entry<String, Long> e : rateLimiter.drainWindow().entrySet()) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("ip", e.getKey());
            d.put("denied", e.getValue());
            d.put("windowSec", RATE_WINDOW_SEC);
            hub.emit("WARN", "RATE_LIMITED", null, "Client " + e.getKey() + " was rate-limited " + e.getValue() + " times in the last "
                    + RATE_WINDOW_SEC + " s", d);
        }
    }

    /**
     * Graceful shutdown (ARCHITECTURE §15): stop accepting, answer in-flight requests with Connection: close, wait ≤ 5 s,
     * close tunnels and dashboards, stop the scheduler.
     */
    public void stop() {
        stop(5000);
    }

    public synchronized void stop(long graceMs) {
        if (stopped) {
            return;
        }
        stopped = true;
        LOG.info("shutting down: no longer accepting connections");
        proxy.stopAccepting();
        proxyCtx.shuttingDown(true);
        long deadline = System.currentTimeMillis() + graceMs;
        while (metrics.activeRequests.get() > 0 && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        int tunnels = 0;
        for (Backend b : pool.all()) {
            tunnels += b.closeAllTunnels();
        }
        hub.closeAll();
        admin.stop();
        proxy.closeAll();
        health.stop();
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        LOG.info("shutdown complete (closed " + tunnels + " tunnels, " + metrics.activeRequests.get() + " requests still active)");
    }

    public int port() {
        return proxy.port();
    }

    public int adminPort() {
        return admin.port();
    }

    public BackendPool pool() {
        return pool;
    }

    public Metrics metrics() {
        return metrics;
    }

    public RateLimiter rateLimiter() {
        return rateLimiter;
    }

    public DashboardHub hub() {
        return hub;
    }

    public HealthChecker health() {
        return health;
    }

    public SnapshotBuilder snapshots() {
        return snapshots;
    }

    public LbConfig config() {
        return cfg;
    }
}
