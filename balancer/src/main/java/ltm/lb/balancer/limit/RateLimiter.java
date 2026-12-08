package ltm.lb.balancer.limit;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import ltm.lb.common.util.Clock;
import ltm.lb.common.util.IoUtil;

/** Per-client-IP token buckets with live-tunable settings, plus denial statistics for events and the snapshot. */
public final class RateLimiter {
    /** Immutable settings snapshot. */
    public record Settings(boolean enabled, double capacity, double refillPerSecond, boolean exemptLoopback) {
    }

    private final Clock clock;
    private volatile Settings settings;
    private final ConcurrentHashMap<String, TokenBucket> buckets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> windowDenied = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> totalDenied = new ConcurrentHashMap<>();

    public RateLimiter(Settings settings, Clock clock) {
        this.settings = settings;
        this.clock = clock;
    }

    public Settings settings() {
        return settings;
    }

    /** Apply new settings; existing buckets are cleared. */
    public void update(Settings s) {
        this.settings = s;
        buckets.clear();
    }

    public boolean isExempt(String ip) {
        return settings.exemptLoopback() && IoUtil.isLoopback(ip);
    }

    /** @return 0 if allowed, otherwise Retry-After seconds. */
    public long tryAcquire(String ip) {
        Settings s = settings;
        if (!s.enabled() || isExempt(ip)) {
            return 0;
        }
        TokenBucket b = buckets.computeIfAbsent(ip, k -> new TokenBucket(s.capacity(), s.refillPerSecond(), clock));
        long r = b.tryAcquire();
        if (r > 0) {
            windowDenied.computeIfAbsent(ip, k -> new AtomicLong()).incrementAndGet();
            totalDenied.computeIfAbsent(ip, k -> new AtomicLong()).incrementAndGet();
            if (totalDenied.size() > 10_000) {
                totalDenied.clear();
            }
        }
        return r;
    }

    /** Remove buckets idle for longer than {@code idleMs}. */
    public int evictIdle(long idleMs) {
        long cutoff = clock.nanoTime() - idleMs * 1_000_000L;
        int[] n = {0};
        buckets.entrySet().removeIf(e -> {
            boolean old = e.getValue().lastUsedNanos() < cutoff;
            if (old) {
                n[0]++;
            }
            return old;
        });
        return n[0];
    }

    public int bucketCount() {
        return buckets.size();
    }

    /** Denials per IP since the previous call (the 5 s window), then reset. */
    public Map<String, Long> drainWindow() {
        Map<String, Long> out = new LinkedHashMap<>();
        for (String ip : new ArrayList<>(windowDenied.keySet())) {
            AtomicLong a = windowDenied.remove(ip);
            if (a != null && a.get() > 0) {
                out.put(ip, a.get());
            }
        }
        return out;
    }

    public record Offender(String ip, long denied) {
    }

    public List<Offender> topOffenders(int n) {
        List<Offender> l = new ArrayList<>();
        totalDenied.forEach((ip, c) -> l.add(new Offender(ip, c.get())));
        l.sort(Comparator.comparingLong(Offender::denied).reversed());
        return l.size() > n ? l.subList(0, n) : l;
    }
}
