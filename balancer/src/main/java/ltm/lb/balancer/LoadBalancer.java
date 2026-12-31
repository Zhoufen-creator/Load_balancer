package ltm.lb.balancer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

import ltm.lb.balancer.admin.AdminServer;
import ltm.lb.balancer.admin.CommandHandler;
import ltm.lb.balancer.admin.DashboardHub;
import ltm.lb.balancer.admin.ExperimentStore;
import ltm.lb.balancer.admin.RegistrationHandler;
import ltm.lb.balancer.admin.SnapshotBuilder;
import ltm.lb.balancer.config.LbConfig;
import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendPool;
import ltm.lb.balancer.core.BackendStatus;
import ltm.lb.balancer.core.EventSink;
import ltm.lb.balancer.core.Router;
import ltm.lb.balancer.health.HealthChecker;
import ltm.lb.balancer.health.HealthProbe;
import ltm.lb.balancer.limit.ConnectionLimiter;
import ltm.lb.balancer.limit.RateLimiter;
import ltm.lb.balancer.metrics.AccessLog;
import ltm.lb.balancer.metrics.Metrics;
import ltm.lb.balancer.monitor.MetricsCollector;
import ltm.lb.balancer.proxy.BackendConnectionPool;
import ltm.lb.balancer.proxy.HeaderRewriter;
import ltm.lb.balancer.proxy.ProxyContext;
import ltm.lb.balancer.proxy.ProxyServer;
import ltm.lb.balancer.proxy.TlsListener;
import ltm.lb.balancer.strategy.ScoringSettings;
import ltm.lb.balancer.strategy.Strategies;
import ltm.lb.common.util.Clock;
import ltm.lb.common.util.Ids;

/** All LB components wired together; no static state, so tests can run several instances on port 0. */
public final class LoadBalancer {
    private static final Logger LOG = Logger.getLogger(LoadBalancer.class.getName());
    private static final long RATE_WINDOW_SEC = 5;
    private static final long REMOVAL_SWEEP_MS = 250;
    /** How often idle pooled backend sockets are swept (at most 1 s). */
    static final long CONN_POOL_SWEEP_MS = 500;

    private final LbConfig cfg;
    private final Clock clock;
    private final BackendPool pool;
    private final Metrics metrics;
    private final RateLimiter rateLimiter;
    private final DashboardHub hub;
    private final HealthChecker health;
    private final ProxyContext proxyCtx;
    private final ProxyServer proxy;
    private ProxyServer https;
    private final AdminServer admin;
    private final SnapshotBuilder snapshots;
    private final CommandHandler commands;
    /** Idle keep-alive backend sockets; {@code null} when {@code backendPool.enabled} is off. */
    private final BackendConnectionPool backendConnections;
    /** Every backend id ever in the pool, so idle sockets of removed backends are found by the sweep. */
    private final Set<String> knownBackendIds = ConcurrentHashMap.newKeySet();
    /** Backend {@code /metrics} poller; {@code null} when {@code metrics.enabled} is off. */
    private final MetricsCollector collector;
    /** Live DWS settings (from {@code cfg.scoring}), shared by DWS instances, commands and snapshots. */
    private final AtomicReference<ScoringSettings> scoring;
    /** Last experiment results from {@code loadgen experiment}, in memory only. */
    private final ExperimentStore experiments;
    private Thread cpuSampler;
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
        this.scoring = new AtomicReference<>(cfg.scoring != null ? ScoringSettings.from(cfg.scoring) : ScoringSettings.defaults());
        this.pool = new BackendPool("default", backends, Strategies.create(cfg.algorithm, scoring, clock));
        this.metrics = new Metrics(clock);
        this.rateLimiter = new RateLimiter(new RateLimiter.Settings(cfg.rateLimit.enabled, cfg.rateLimit.capacity,
                cfg.rateLimit.refillPerSecond, cfg.rateLimit.exemptLoopback), clock);
        boolean metricsOn = cfg.metrics != null && cfg.metrics.enabled;
        this.experiments = new ExperimentStore();
        // hello.defaultAlgorithm = the config file's algorithm at startup, canonical name; set_algorithm leaves it alone
        this.hub = new DashboardHub(clock, cfg.stickyCookie != null && cfg.stickyCookie.enabled, metricsOn, experiments,
                Strategies.canonicalName(cfg.algorithm));
        this.collector = metricsOn ? new MetricsCollector(pool, cfg.metrics, clock) : null;
        this.health = new HealthChecker(pool, new HealthProbe(cfg.healthCheck.path, cfg.healthCheck.timeoutMs),
                cfg.healthCheck.healthyThreshold, cfg.healthCheck.unhealthyThreshold, hub);
        this.backendConnections = cfg.backendPool != null && cfg.backendPool.enabled ? new BackendConnectionPool(clock) : null;
        if (backendConnections != null) {
            pool.all().forEach(b -> knownBackendIds.add(b.id()));
            pool.addListener(new BackendPool.Listener() {
                @Override
                public void added(Backend b) {
                    knownBackendIds.add(b.id());
                    backendConnections.closeAll(b.id()); // sockets of an earlier backend with the same id
                }

                @Override
                public void removed(Backend b) {
                    backendConnections.closeAll(b.id());
                }
            });
        }
        ConnectionLimiter connLimiter = new ConnectionLimiter(cfg.limits.maxConnectionsPerIp, cfg.limits.maxConnectionsTotal, rateLimiter::isExempt);
        this.proxyCtx = new ProxyContext(cfg, new Router(pool), rateLimiter, connLimiter, metrics, new AccessLog(cfg.logging.accessLog),
                new HeaderRewriter(new Ids()), hub, backendConnections);
        this.proxy = new ProxyServer(proxyCtx);
        this.snapshots = new SnapshotBuilder(pool, metrics, rateLimiter, clock, scoring);
        this.commands = new CommandHandler(pool, rateLimiter, hub, scoring, clock, experiments);
        hub.wire(snapshots, commands);
        this.admin = new AdminServer(hub, snapshots, new RegistrationHandler(commands), cfg.admin.token);
    }

    /** Startup order: scheduler → first health round → admin plane → data plane. */
    public LoadBalancer start() throws IOException {
        return start(null);
    }

    public LoadBalancer start(TlsListener tls) throws IOException {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "lb-scheduler");
            t.setDaemon(true);
            return t;
        });
        health.runRoundBlocking(cfg.healthCheck.timeoutMs + 200L);
        schedule(health::runRound, cfg.healthCheck.intervalMs, cfg.healthCheck.intervalMs);
        if (collector != null) {
            schedule(collector::pollRound, 0, cfg.metrics.intervalMs); // only dispatches virtual threads
        }
        if (collector != null) {
            schedule(() -> {
                long now = clock.currentTimeMillis();
                long threshold = scoring.get().metricStaleMs();
                for (Backend b : pool.all()) b.metrics().sampleStaleness(now, threshold);
            }, 250, 250);
        }
        // Keep the potentially blocking OS call off the health/metrics scheduler.
        if (java.lang.management.ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
            cpuSampler = Thread.ofPlatform().daemon().name("lb-cpu").start(() -> {
                try {
                    while (!Thread.currentThread().isInterrupted()) {
                        double value = os.getProcessCpuLoad();
                        metrics.processCpu = value < 0 ? null : value;
                        Thread.sleep(1000);
                    }
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        schedule(hub::broadcastSnapshot, cfg.admin.snapshotIntervalMs, cfg.admin.snapshotIntervalMs);
        schedule(() -> rateLimiter.evictIdle(120_000), 60_000, 60_000);
        schedule(this::rateLimitWindow, RATE_WINDOW_SEC * 1000, RATE_WINDOW_SEC * 1000);
        schedule(() -> hub.pingAll(20_000, 10_000), 5_000, 5_000);
        schedule(() -> removeIdleBackends(pool, hub), REMOVAL_SWEEP_MS, REMOVAL_SWEEP_MS);
        if (backendConnections != null) {
            schedule(() -> sweepBackendConnections(backendConnections, pool, knownBackendIds), CONN_POOL_SWEEP_MS, CONN_POOL_SWEEP_MS);
        }
        try {
            admin.start(cfg.admin.host, cfg.admin.port);
            if (tls != null) {
                https = new ProxyServer(proxyCtx);
                https.start(cfg.listen.host, tls);
            }
            proxy.start(cfg.listen.host, cfg.listen.port);
        } catch (IOException e) {
            stop(0);
            throw e;
        }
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

    /** remove_backend sweep: drop backends scheduled for removal once they have no requests or tunnels. */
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

    /**
     * Pooled-socket sweep: close idle sockets past their idle timeout, and every idle socket of a backend that
     * is DOWN or no longer in the pool.
     */
    static void sweepBackendConnections(BackendConnectionPool conns, BackendPool pool, Set<String> knownIds) {
        conns.evictExpired();
        Set<String> live = new HashSet<>();
        for (Backend b : pool.all()) {
            knownIds.add(b.id());
            if (b.status() == BackendStatus.DOWN) {
                conns.closeAll(b.id());
            } else {
                live.add(b.id());
            }
        }
        for (String id : knownIds) {
            if (!live.contains(id)) {
                conns.closeAll(id);
            }
        }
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
     * Graceful shutdown: stop accepting, answer in-flight requests with Connection: close, wait ≤ 5 s,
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
        if (collector != null) {
            collector.stop();
        }
        LOG.info("shutting down: no longer accepting connections");
        proxy.stopAccepting();
        if (https != null) https.stopAccepting();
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
        if (https != null) https.closeAll();
        if (backendConnections != null) {
            backendConnections.closeAll();
        }
        health.stop();
        if (scheduler != null) {
            if (cpuSampler != null) cpuSampler.interrupt();
            scheduler.shutdownNow();
        }
        if (collector != null) {
            collector.awaitIdle(cfg.metrics.timeoutMs + 100L); // a poll already started may still finish; no new ones begin
        }
        LOG.info("shutdown complete (closed " + tunnels + " tunnels, " + metrics.activeRequests.get() + " requests still active)");
    }

    public int port() {
        return proxy.port();
    }

    public int httpsPort() {
        return https == null ? -1 : https.port();
    }

    public int adminPort() {
        return admin.port();
    }

    public BackendPool pool() {
        return pool;
    }

    /** Idle backend socket pool, or {@code null} when {@code backendPool.enabled} is off. */
    public BackendConnectionPool backendConnections() {
        return backendConnections;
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

    /** Live DWS settings reference. */
    public AtomicReference<ScoringSettings> scoring() {
        return scoring;
    }

    /** Experiment result store shared by the command handler and the dashboard hub. */
    public ExperimentStore experiments() {
        return experiments;
    }

    public LbConfig config() {
        return cfg;
    }
}
