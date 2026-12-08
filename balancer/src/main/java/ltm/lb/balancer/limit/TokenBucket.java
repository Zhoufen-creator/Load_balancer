package ltm.lb.balancer.limit;

import ltm.lb.common.util.Clock;

/** Classic token bucket (ARCHITECTURE §11). CPU-only critical section. */
public final class TokenBucket {
    private final double capacity;
    private final double refillPerSec;
    private final Clock clock;
    private double tokens;
    private long lastRefillNanos;
    private volatile long lastUsedNanos;

    public TokenBucket(double capacity, double refillPerSec, Clock clock) {
        this.capacity = capacity;
        this.refillPerSec = refillPerSec;
        this.clock = clock;
        this.tokens = capacity;
        this.lastRefillNanos = clock.nanoTime();
        this.lastUsedNanos = lastRefillNanos;
    }

    /** @return 0 when allowed, otherwise the Retry-After seconds (≥ 1). */
    public synchronized long tryAcquire() {
        long now = clock.nanoTime();
        lastUsedNanos = now;
        double elapsed = (now - lastRefillNanos) / 1e9;
        if (elapsed > 0) {
            tokens = Math.min(capacity, tokens + elapsed * refillPerSec);
            lastRefillNanos = now;
        }
        if (tokens >= 1.0) {
            tokens -= 1.0;
            return 0;
        }
        return Math.max(1, (long) Math.ceil((1.0 - tokens) / refillPerSec));
    }

    public synchronized double tokens() {
        return tokens;
    }

    public long lastUsedNanos() {
        return lastUsedNanos;
    }
}
