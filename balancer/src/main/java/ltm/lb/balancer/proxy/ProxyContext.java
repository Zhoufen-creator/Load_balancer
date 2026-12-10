package ltm.lb.balancer.proxy;

import ltm.lb.balancer.config.LbConfig;
import ltm.lb.balancer.core.EventSink;
import ltm.lb.balancer.core.Router;
import ltm.lb.balancer.limit.ConnectionLimiter;
import ltm.lb.balancer.limit.RateLimiter;
import ltm.lb.balancer.metrics.AccessLog;
import ltm.lb.balancer.metrics.Metrics;

/** Everything a client connection needs; built once in App. */
public final class ProxyContext {
    public final LbConfig config;
    public final Router router;
    public final RateLimiter rateLimiter;
    public final ConnectionLimiter connectionLimiter;
    public final Metrics metrics;
    public final AccessLog accessLog;
    public final HeaderRewriter rewriter;
    public final EventSink events;
    /** Sticky-cookie settings (FR-32), copied from {@link LbConfig.StickyCookie}. */
    public final boolean stickyEnabled;
    public final String stickyName;
    /** Idle keep-alive sockets to backends (FR-35); {@code null} when {@code backendPool.enabled} is off. */
    public final BackendConnectionPool backendConnections;
    private volatile boolean shuttingDown;

    public ProxyContext(LbConfig config, Router router, RateLimiter rateLimiter, ConnectionLimiter connectionLimiter, Metrics metrics,
                        AccessLog accessLog, HeaderRewriter rewriter, EventSink events) {
        this(config, router, rateLimiter, connectionLimiter, metrics, accessLog, rewriter, events, null);
    }

    public ProxyContext(LbConfig config, Router router, RateLimiter rateLimiter, ConnectionLimiter connectionLimiter, Metrics metrics,
                        AccessLog accessLog, HeaderRewriter rewriter, EventSink events, BackendConnectionPool backendConnections) {
        this.config = config;
        this.router = router;
        this.rateLimiter = rateLimiter;
        this.connectionLimiter = connectionLimiter;
        this.metrics = metrics;
        this.accessLog = accessLog;
        this.rewriter = rewriter;
        this.events = events;
        this.stickyEnabled = config.stickyCookie != null && config.stickyCookie.enabled;
        this.stickyName = config.stickyCookie != null ? config.stickyCookie.name : null;
        this.backendConnections = backendConnections;
    }

    public boolean shuttingDown() {
        return shuttingDown;
    }

    public void shuttingDown(boolean v) {
        this.shuttingDown = v;
    }
}
