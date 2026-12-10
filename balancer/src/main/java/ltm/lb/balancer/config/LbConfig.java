package ltm.lb.balancer.config;

import java.util.ArrayList;
import java.util.List;

/** Configuration model (API.md §5). Plain classes with defaults so Gson keeps them for missing keys. */
public final class LbConfig {
    public Listen listen = new Listen();
    public Admin admin = new Admin();
    public String algorithm = "ROUND_ROBIN";
    public List<BackendDef> backends = new ArrayList<>();
    public HealthCheck healthCheck = new HealthCheck();
    public Timeouts timeouts = new Timeouts();
    public Limits limits = new Limits();
    public Retry retry = new Retry();
    public RateLimit rateLimit = new RateLimit();
    public StickyCookie stickyCookie = new StickyCookie();
    public BackendPoolConfig backendPool = new BackendPoolConfig();
    public Logging logging = new Logging();

    public static final class Listen {
        public String host = "0.0.0.0";
        public int port = 8080;
    }

    public static final class Admin {
        public String host = "127.0.0.1";
        public int port = 8081;
        public String token = null;
        public int snapshotIntervalMs = 500;
    }

    public static final class BackendDef {
        public String id;
        public String host = "127.0.0.1";
        public int port;
        public int weight = 1;

        public BackendDef() {
        }

        public BackendDef(String id, String host, int port, int weight) {
            this.id = id;
            this.host = host;
            this.port = port;
            this.weight = weight;
        }
    }

    public static final class HealthCheck {
        public String path = "/health";
        public int intervalMs = 2000;
        public int timeoutMs = 1000;
        public int healthyThreshold = 2;
        public int unhealthyThreshold = 2;
    }

    public static final class Timeouts {
        public int clientHeaderMs = 10000;
        public int clientIdleMs = 30000;
        public int backendConnectMs = 2000;
        public int backendReadMs = 30000;
        public int tunnelIdleMs = 600000;
    }

    public static final class Limits {
        public int maxHeaderBytes = 16384;
        public long maxBodyBytes = 10485760;
        public int maxRequestsPerConnection = 1000;
        public int maxConnectionsPerIp = 100;
        public int maxConnectionsTotal = 10000;
    }

    public static final class Retry {
        public int maxAttempts = 3;
        public boolean retryIdempotentOnEmptyResponse = true;
    }

    public static final class RateLimit {
        public boolean enabled = true;
        public double capacity = 20;
        public double refillPerSecond = 10;
        public boolean exemptLoopback = true;
    }

    public static final class StickyCookie {
        public boolean enabled = false;
        public String name = "LB_STICKY";
    }

    /** Backend keep-alive connection pooling (FR-35); named to avoid clashing with core.BackendPool. */
    public static final class BackendPoolConfig {
        public boolean enabled = false;
    }

    public static final class Logging {
        public String dir = "logs";
        public String level = "INFO";
        public boolean accessLog = true;
    }
}
