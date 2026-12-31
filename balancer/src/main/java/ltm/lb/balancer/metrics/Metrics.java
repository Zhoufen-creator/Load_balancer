package ltm.lb.balancer.metrics;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

import ltm.lb.common.util.Clock;

/** Global counters and gauges. */
public final class Metrics {
    public final LongAdder requests = new LongAdder();
    public final LongAdder status2xx = new LongAdder();
    public final LongAdder status3xx = new LongAdder();
    public final LongAdder status4xx = new LongAdder();
    public final LongAdder status5xx = new LongAdder();
    public final LongAdder rateLimited = new LongAdder();
    public final LongAdder connectTimeouts = new LongAdder();
    public final LongAdder readTimeouts = new LongAdder();
    public final LongAdder retrySuccesses = new LongAdder();
    public final LongAdder retryFailures = new LongAdder();
    public volatile Double processCpu;
    public final LongAdder retries = new LongAdder();
    public final LongAdder clientAborts = new LongAdder();
    public final AtomicInteger activeConnections = new AtomicInteger();
    public final AtomicInteger activeRequests = new AtomicInteger();
    public final AtomicInteger activeTunnels = new AtomicInteger();
    public final RpsMeter rps;
    private final long startNanos;
    private final Clock clock;

    public Metrics(Clock clock) {
        this.clock = clock;
        this.rps = new RpsMeter(clock);
        this.startNanos = clock.nanoTime();
    }

    public void recordStatus(int status) {
        requests.increment();
        rps.mark();
        if (status >= 500) {
            status5xx.increment();
        } else if (status >= 400) {
            status4xx.increment();
        } else if (status >= 300) {
            status3xx.increment();
        } else if (status >= 200) {
            status2xx.increment();
        }
    }

    public long uptimeSec() {
        return (clock.nanoTime() - startNanos) / 1_000_000_000L;
    }
}
