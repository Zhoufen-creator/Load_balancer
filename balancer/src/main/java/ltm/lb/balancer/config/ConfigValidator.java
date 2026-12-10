package ltm.lb.balancer.config;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;
import java.util.regex.Pattern;

import ltm.lb.balancer.strategy.Strategies;

/** Validates a config and reports every problem at once (ARCHITECTURE §14). */
public final class ConfigValidator {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,16}");

    private ConfigValidator() {
    }

    public static List<String> validate(LbConfig c) {
        List<String> e = new ArrayList<>();
        if (c.listen == null || c.admin == null || c.healthCheck == null || c.timeouts == null || c.limits == null
                || c.retry == null || c.rateLimit == null || c.logging == null || c.stickyCookie == null
                || c.backendPool == null) {
            e.add("config sections must not be null");
            return e;
        }
        port(e, "listen.port", c.listen.port);
        port(e, "admin.port", c.admin.port);
        if (c.listen.port == c.admin.port && c.listen.port != 0) {
            e.add("admin.port must differ from listen.port");
        }
        if (c.admin.token != null && c.admin.token.length() < 8) {
            e.add("admin.token must be at least 8 characters when set");
        }
        if (c.admin.token == null && c.admin.host != null && !isLoopbackHost(c.admin.host)) {
            e.add("admin.host '" + c.admin.host + "' is not loopback: set admin.token");
        }
        if (c.admin.snapshotIntervalMs < 100 || c.admin.snapshotIntervalMs > 5000) {
            e.add("admin.snapshotIntervalMs must be 100..5000 (got " + c.admin.snapshotIntervalMs + ")");
        }
        if (c.algorithm == null || !Strategies.NAMES.contains(c.algorithm)) {
            e.add("algorithm must be one of " + Strategies.NAMES + " (got " + c.algorithm + ")");
        }
        if (c.backends == null || c.backends.isEmpty()) {
            e.add("backends must contain at least one entry");
        } else {
            Set<String> ids = new HashSet<>();
            for (int i = 0; i < c.backends.size(); i++) {
                LbConfig.BackendDef b = c.backends.get(i);
                String p = "backends[" + i + "]";
                if (b == null) {
                    e.add(p + " is null");
                    continue;
                }
                if (b.id == null || !ID.matcher(b.id).matches()) {
                    e.add(p + ".id must match [A-Za-z0-9_-]{1,16} (got " + b.id + ")");
                } else if (!ids.add(b.id)) {
                    e.add("duplicate backend id '" + b.id + "'");
                }
                if (b.host == null || b.host.isBlank()) {
                    e.add(p + ".host is required");
                }
                if (b.port < 1 || b.port > 65535) {
                    e.add(p + ".port must be 1..65535 (got " + b.port + ")");
                }
                if (b.weight < 1 || b.weight > 100) {
                    e.add(p + ".weight must be 1..100 (got " + b.weight + ")");
                }
            }
        }
        var hc = c.healthCheck;
        if (hc.path == null || !hc.path.startsWith("/")) {
            e.add("healthCheck.path must start with '/'");
        }
        positive(e, "healthCheck.intervalMs", hc.intervalMs);
        positive(e, "healthCheck.timeoutMs", hc.timeoutMs);
        if (hc.timeoutMs >= hc.intervalMs) {
            e.add("healthCheck.timeoutMs (" + hc.timeoutMs + ") must be < healthCheck.intervalMs (" + hc.intervalMs + ")");
        }
        if (hc.healthyThreshold < 1) {
            e.add("healthCheck.healthyThreshold must be >= 1");
        }
        if (hc.unhealthyThreshold < 1) {
            e.add("healthCheck.unhealthyThreshold must be >= 1");
        }
        var t = c.timeouts;
        positive(e, "timeouts.clientHeaderMs", t.clientHeaderMs);
        positive(e, "timeouts.clientIdleMs", t.clientIdleMs);
        positive(e, "timeouts.backendConnectMs", t.backendConnectMs);
        positive(e, "timeouts.backendReadMs", t.backendReadMs);
        positive(e, "timeouts.tunnelIdleMs", t.tunnelIdleMs);
        var l = c.limits;
        positive(e, "limits.maxHeaderBytes", l.maxHeaderBytes);
        positive(e, "limits.maxBodyBytes", l.maxBodyBytes);
        positive(e, "limits.maxRequestsPerConnection", l.maxRequestsPerConnection);
        positive(e, "limits.maxConnectionsPerIp", l.maxConnectionsPerIp);
        positive(e, "limits.maxConnectionsTotal", l.maxConnectionsTotal);
        if (c.retry.maxAttempts < 1 || c.retry.maxAttempts > 10) {
            e.add("retry.maxAttempts must be 1..10 (got " + c.retry.maxAttempts + ")");
        }
        if (!(c.rateLimit.capacity > 0)) {
            e.add("rateLimit.capacity must be > 0");
        }
        if (!(c.rateLimit.refillPerSecond > 0)) {
            e.add("rateLimit.refillPerSecond must be > 0");
        }
        try {
            Level.parse(c.logging.level);
        } catch (RuntimeException ex) {
            e.add("logging.level must be SEVERE..FINEST (got " + c.logging.level + ")");
        }
        return e;
    }

    private static boolean isLoopbackHost(String h) {
        return h.equals("localhost") || h.startsWith("127.") || h.equals("::1");
    }

    private static void port(List<String> e, String k, int p) {
        if (p < 0 || p > 65535) {
            e.add(k + " must be 1..65535 (got " + p + ")");
        }
    }

    private static void positive(List<String> e, String k, long v) {
        if (v <= 0) {
            e.add(k + " must be > 0 (got " + v + ")");
        }
    }
}
