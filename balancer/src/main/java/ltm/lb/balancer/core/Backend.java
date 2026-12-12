package ltm.lb.balancer.core;

import java.io.Closeable;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

import ltm.lb.balancer.metrics.LatencyEwma;
import ltm.lb.balancer.metrics.LatencyHistogram;
import ltm.lb.balancer.monitor.BackendMetrics;
import ltm.lb.common.util.Clock;
import ltm.lb.common.util.IoUtil;

/** One backend server: identity, health status and live counters. Thread-safe. */
public final class Backend {
    /** Last health probe result. */
    public record Probe(boolean ok, long ms, long atMillis, String error) {
    }

    private final String id;
    private final String host;
    private final int port;
    private volatile int weight;
    private volatile BackendStatus status = BackendStatus.UNKNOWN;
    private volatile boolean draining;
    private volatile Probe lastProbe;
    private final AtomicInteger activeRequests = new AtomicInteger();
    private final AtomicInteger activeTunnels = new AtomicInteger();
    private final LongAdder totalRequests = new LongAdder();
    private final LongAdder failures = new LongAdder();
    /** Restarts after the default {@code scoring.latencyStaleMs} (10 s): a stale average is not blended into new samples. */
    private final LatencyEwma latency = new LatencyEwma(0.2, 10_000);
    private final LatencyHistogram latencyHistogram;
    private final Clock clock;
    private final Set<Closeable> tunnels = ConcurrentHashMap.newKeySet();
    private volatile Runnable passiveFailureListener = () -> { };
    /** V2 pulled metrics; per instance, so a re-added backend with the same id starts empty. */
    private final BackendMetrics metrics = new BackendMetrics();

    public Backend(String id, String host, int port, int weight) {
        this(id, host, port, weight, Clock.SYSTEM);
    }

    /** {@code clock} drives the latency percentile window and the latency sample time (tests pass a FakeClock). */
    public Backend(String id, String host, int port, int weight, Clock clock) {
        this.id = id;
        this.host = host;
        this.port = port;
        this.weight = weight;
        this.clock = clock;
        this.latencyHistogram = new LatencyHistogram(clock);
    }

    public String id() {
        return id;
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public int weight() {
        return weight;
    }

    public void weight(int w) {
        this.weight = w;
    }

    public BackendStatus status() {
        return status;
    }

    public void status(BackendStatus s) {
        this.status = s;
    }

    /** Admin flag: a draining backend receives no new requests or tunnels; health status is unaffected. */
    public boolean draining() {
        return draining;
    }

    public void draining(boolean d) {
        this.draining = d;
    }

    public boolean isUp() {
        return status == BackendStatus.UP;
    }

    public Probe lastProbe() {
        return lastProbe;
    }

    public void lastProbe(Probe p) {
        this.lastProbe = p;
    }

    public AtomicInteger activeRequests() {
        return activeRequests;
    }

    public AtomicInteger activeTunnels() {
        return activeTunnels;
    }

    /** Load used by LEAST_ACTIVE_REQUESTS. */
    public int load() {
        return activeRequests.get() + activeTunnels.get();
    }

    public LongAdder totalRequests() {
        return totalRequests;
    }

    public LongAdder failures() {
        return failures;
    }

    public LatencyEwma latency() {
        return latency;
    }

    /** Latency histogram (30 s window) for p50/p95/p99. */
    public LatencyHistogram latencyHistogram() {
        return latencyHistogram;
    }

    /** Records one request latency into both the EWMA (stamped with this backend's clock) and the percentile histogram. */
    public void recordLatency(double ms) {
        latency.record(ms, clock.currentTimeMillis());
        latencyHistogram.record(ms);
    }

    /** Metrics pulled from this backend's {@code /metrics} by {@code MetricsCollector}. */
    public BackendMetrics metrics() {
        return metrics;
    }

    public void registerTunnel(Closeable t) {
        tunnels.add(t);
    }

    public void unregisterTunnel(Closeable t) {
        tunnels.remove(t);
    }

    /** Close every tunnel to this backend; returns how many were closed. */
    public int closeAllTunnels() {
        int n = 0;
        for (Closeable t : tunnels) {
            IoUtil.closeQuietly(t);
            tunnels.remove(t);
            n++;
        }
        return n;
    }

    public void onPassiveFailure(Runnable r) {
        this.passiveFailureListener = r;
    }

    /** Data-path connect failure / pre-response EOF: counts a failure and asks for an immediate probe. */
    public void recordPassiveFailure() {
        failures.increment();
        passiveFailureListener.run();
    }

    @Override
    public String toString() {
        return id + "(" + host + ":" + port + ")";
    }
}
