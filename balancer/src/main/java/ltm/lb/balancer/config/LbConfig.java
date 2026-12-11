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
    public MetricsConfig metrics = new MetricsConfig();
    public ScoringConfig scoring = new ScoringConfig();
    public Logging logging = new Logging();

    /** V2 backend metrics polling (API.md §5). */
    public static final class MetricsConfig {
        public boolean enabled = true;
        public String path = "/metrics";
        public int intervalMs = 1000;
        public int timeoutMs = 500;
        public double ewmaAlpha = 0.3;
    }

    /** V2 dynamic weighted scoring (API.md §5, D-025). */
    public static final class ScoringConfig {
        public Weights weights = new Weights();
        public String selection = "P2C";
        public double latencyRefMs = 200;
        public double defaultCapacity = 8;
        public double memGuard = 0.90;
        public int metricStaleMs = 3000;
        public int latencyStaleMs = 10000;
    }

    /** Scoring weights; each >= 0 and not all 0, divided by their sum so they total 1. */
    public static final class Weights {
        public double cpu = 0.35;
        public double mem = 0.15;
        public double load = 0.30;
        public double latency = 0.20;

        public Weights() {
        }

        public Weights(double cpu, double mem, double load, double latency) {
            this.cpu = cpu;
            this.mem = mem;
            this.load = load;
            this.latency = latency;
        }

        /** True when all four are finite and >= 0 and their sum is > 0. */
        public static boolean isValid(double cpu, double mem, double load, double latency) {
            double[] v = {cpu, mem, load, latency};
            double sum = 0;
            for (double x : v) {
                if (Double.isNaN(x) || Double.isInfinite(x) || x < 0) {
                    return false;
                }
                sum += x;
            }
            return sum > 0 && !Double.isInfinite(sum);
        }

        public boolean isValid() {
            return isValid(cpu, mem, load, latency);
        }

        /**
         * Divides the four weights by their sum (reusable by set_scoring_weights).
         *
         * @return {cpu, mem, load, latency} totalling 1
         * @throws IllegalArgumentException if any is negative/non-finite or all are zero
         */
        public static double[] normalize(double cpu, double mem, double load, double latency) {
            if (!isValid(cpu, mem, load, latency)) {
                throw new IllegalArgumentException("weights must each be >= 0 and not all 0");
            }
            double sum = cpu + mem + load + latency;
            return new double[] {cpu / sum, mem / sum, load / sum, latency / sum};
        }

        /** Returns a normalized copy of this instance. */
        public Weights normalized() {
            double[] n = normalize(cpu, mem, load, latency);
            return new Weights(n[0], n[1], n[2], n[3]);
        }
    }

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
