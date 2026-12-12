package ltm.lb.balancer.admin;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendPool;
import ltm.lb.balancer.limit.RateLimiter;
import ltm.lb.balancer.monitor.BackendMetrics;
import ltm.lb.balancer.metrics.LatencyHistogram;
import ltm.lb.balancer.metrics.Metrics;
import ltm.lb.common.util.Clock;

/** Builds the snapshot message (API.md §3.3). */
public final class SnapshotBuilder {
    private final BackendPool pool;
    private final Metrics metrics;
    private final RateLimiter rateLimiter;
    private final Clock clock;

    public SnapshotBuilder(BackendPool pool, Metrics metrics, RateLimiter rateLimiter, Clock clock) {
        this.pool = pool;
        this.metrics = metrics;
        this.rateLimiter = rateLimiter;
        this.clock = clock;
    }

    /** {@code backends[].metrics} (API.md §3.3): smoothed cpu/mem to 3 decimals, ageMs since the last successful poll. */
    private Map<String, Object> metricsOf(BackendMetrics bmx) {
        Map<String, Object> mm = new LinkedHashMap<>();
        mm.put("supported", bmx.supported());
        mm.put("cpu", ratio(bmx.cpuEwma()));
        mm.put("mem", ratio(bmx.memEwma()));
        mm.put("capacity", count(bmx.capacity()));
        mm.put("inFlight", count(bmx.inFlight()));
        long last = bmx.lastSuccessMillis();
        mm.put("ageMs", last < 0 ? null : Long.valueOf(Math.max(0, clock.currentTimeMillis() - last)));
        return mm;
    }

    private static Double ratio(BackendMetrics.Reading r) {
        return r == null ? null : Double.valueOf(Math.round(r.value() * 1000) / 1000.0);
    }

    private static Number count(BackendMetrics.Reading r) {
        if (r == null) {
            return null;
        }
        double v = r.value();
        return v == Math.rint(v) && Math.abs(v) < 1e15 ? (Number) Long.valueOf((long) v) : (Number) Double.valueOf(v);
    }

    public Map<String, Object> build() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "snapshot");
        m.put("ts", clock.isoNow());
        m.put("uptimeSec", metrics.uptimeSec());
        m.put("algorithm", pool.strategy().name());
        RateLimiter.Settings s = rateLimiter.settings();
        Map<String, Object> rl = new LinkedHashMap<>();
        rl.put("enabled", s.enabled());
        rl.put("capacity", s.capacity());
        rl.put("refillPerSecond", s.refillPerSecond());
        rl.put("exemptLoopback", s.exemptLoopback());
        m.put("rateLimit", rl);

        Map<String, Object> t = new LinkedHashMap<>();
        t.put("requests", metrics.requests.sum());
        t.put("rps", Math.round(metrics.rps.rate() * 10) / 10.0);
        t.put("activeConnections", metrics.activeConnections.get());
        t.put("activeRequests", metrics.activeRequests.get());
        t.put("activeTunnels", metrics.activeTunnels.get());
        t.put("status2xx", metrics.status2xx.sum());
        t.put("status3xx", metrics.status3xx.sum());
        t.put("status4xx", metrics.status4xx.sum());
        t.put("status5xx", metrics.status5xx.sum());
        t.put("rateLimited", metrics.rateLimited.sum());
        t.put("retries", metrics.retries.sum());
        t.put("clientAborts", metrics.clientAborts.sum());
        m.put("totals", t);

        long sum = 0;
        for (Backend b : pool.all()) {
            sum += b.totalRequests().sum();
        }
        List<Map<String, Object>> bl = new ArrayList<>();
        for (Backend b : pool.all()) {
            Map<String, Object> bm = new LinkedHashMap<>();
            bm.put("id", b.id());
            bm.put("host", b.host());
            bm.put("port", b.port());
            bm.put("weight", b.weight());
            bm.put("status", b.status().name());
            bm.put("draining", b.draining());
            bm.put("activeRequests", b.activeRequests().get());
            bm.put("activeTunnels", b.activeTunnels().get());
            long tr = b.totalRequests().sum();
            bm.put("totalRequests", tr);
            bm.put("failures", b.failures().sum());
            bm.put("share", sum == 0 ? 0.0 : Math.round(tr * 1000.0 / sum) / 1000.0);
            double lat = b.latency().value();
            bm.put("latencyMsEwma", Double.isNaN(lat) ? null : Math.round(lat * 10) / 10.0);
            LatencyHistogram.Percentiles pc = b.latencyHistogram().percentiles();
            if (pc == null) {
                bm.put("latencyMs", null);
            } else {
                Map<String, Object> lm = new LinkedHashMap<>();
                lm.put("p50", pc.p50());
                lm.put("p95", pc.p95());
                lm.put("p99", pc.p99());
                bm.put("latencyMs", lm);
            }
            Backend.Probe p = b.lastProbe();
            if (p == null) {
                bm.put("lastProbe", null);
            } else {
                Map<String, Object> pm = new LinkedHashMap<>();
                pm.put("ok", p.ok());
                pm.put("ms", p.ms());
                pm.put("at", Clock.iso(p.atMillis()));
                if (p.error() != null) {
                    pm.put("error", p.error());
                }
                bm.put("lastProbe", pm);
            }
            bm.put("metrics", metricsOf(b.metrics()));
            bl.add(bm);
        }
        m.put("backends", bl);
        List<Map<String, Object>> top = new ArrayList<>();
        for (RateLimiter.Offender o : rateLimiter.topOffenders(5)) {
            Map<String, Object> om = new LinkedHashMap<>();
            om.put("ip", o.ip());
            om.put("denied", o.denied());
            top.add(om);
        }
        m.put("topRateLimited", top);
        return m;
    }
}
