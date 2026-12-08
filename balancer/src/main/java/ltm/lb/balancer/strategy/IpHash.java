package ltm.lb.balancer.strategy;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.RequestContext;

/** Rendezvous (highest random weight) hashing on the client IP (D-011). */
public final class IpHash implements LoadBalancingStrategy {
    @Override
    public String name() {
        return "IP_HASH";
    }

    @Override
    public Optional<Backend> select(List<Backend> candidates, RequestContext ctx) {
        Backend best = null;
        long bestScore = 0;
        String ip = ctx.clientIp() == null ? "" : ctx.clientIp();
        for (Backend b : candidates) {
            long score = mix64(fnv1a64(ip + "#" + b.id()));
            if (best == null || Long.compareUnsigned(score, bestScore) > 0) {
                best = b;
                bestScore = score;
            }
        }
        return Optional.ofNullable(best);
    }

    static long fnv1a64(String s) {
        long h = 0xcbf29ce484222325L;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            h ^= (b & 0xff);
            h *= 0x100000001b3L;
        }
        return h;
    }

    /** SplitMix64 finalizer. */
    static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }
}
