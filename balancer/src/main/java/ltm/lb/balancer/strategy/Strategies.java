package ltm.lb.balancer.strategy;

import java.util.List;

public final class Strategies {
    public static final List<String> NAMES = List.of("ROUND_ROBIN", "WEIGHTED_ROUND_ROBIN", "LEAST_CONNECTIONS", "IP_HASH");

    private Strategies() {
    }

    /** New instance with fresh state. */
    public static LoadBalancingStrategy create(String name) {
        return switch (name) {
            case "ROUND_ROBIN" -> new RoundRobin();
            case "WEIGHTED_ROUND_ROBIN" -> new WeightedRoundRobin();
            case "LEAST_CONNECTIONS" -> new LeastConnections();
            case "IP_HASH" -> new IpHash();
            default -> throw new IllegalArgumentException("unknown algorithm " + name);
        };
    }
}
