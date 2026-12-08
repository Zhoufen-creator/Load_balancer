package ltm.lb.balancer.limit;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/** Concurrent connection caps: per client IP and in total. */
public final class ConnectionLimiter {
    public enum Result { OK, PER_IP, TOTAL }

    private final int maxPerIp;
    private final int maxTotal;
    private final Predicate<String> exemptFromPerIp;
    private final ConcurrentHashMap<String, Integer> perIp = new ConcurrentHashMap<>();
    private final AtomicInteger total = new AtomicInteger();

    public ConnectionLimiter(int maxPerIp, int maxTotal, Predicate<String> exemptFromPerIp) {
        this.maxPerIp = maxPerIp;
        this.maxTotal = maxTotal;
        this.exemptFromPerIp = exemptFromPerIp;
    }

    /** Try to open; on OK the caller must call {@link #release(String)} exactly once. */
    public Result tryOpen(String ip) {
        if (total.incrementAndGet() > maxTotal) {
            total.decrementAndGet();
            return Result.TOTAL;
        }
        boolean exempt = exemptFromPerIp.test(ip);
        boolean[] denied = {false};
        perIp.compute(ip, (k, v) -> {
            int cur = v == null ? 0 : v;
            if (!exempt && cur >= maxPerIp) {
                denied[0] = true;
                return v;
            }
            return cur + 1;
        });
        if (denied[0]) {
            total.decrementAndGet();
            return Result.PER_IP;
        }
        return Result.OK;
    }

    public void release(String ip) {
        total.decrementAndGet();
        perIp.computeIfPresent(ip, (k, v) -> v <= 1 ? null : v - 1);
    }

    public int total() {
        return total.get();
    }

    public int perIp(String ip) {
        Integer c = perIp.get(ip);
        return c == null ? 0 : c;
    }
}
