package ltm.lb.balancer.strategy;

import java.util.List;

public final class Strategies {
    /** Canonical names only; the v1 alias is accepted via {@link #canonicalName}. */
    public static final List<String> NAMES = List.of("ROUND_ROBIN", "WEIGHTED_ROUND_ROBIN", "LEAST_ACTIVE_REQUESTS", "IP_HASH");

    private Strategies() {
    }

    /** Maps the v1 alias to LEAST_ACTIVE_REQUESTS (D-018); other values are returned unchanged. */
    public static String canonicalName(String name) {
        return "LEAST_CONNECTIONS".equals(name) ? "LEAST_ACTIVE_REQUESTS" : name;
    }

    /** True if the name (or its alias) denotes a known algorithm. */
    public static boolean isKnown(String name) {
        return name != null && NAMES.contains(canonicalName(name));
    }

    /** New instance with fresh state; accepts the alias. */
    public static LoadBalancingStrategy byName(String name) {
        return switch (canonicalName(name)) {
            case "ROUND_ROBIN" -> new RoundRobin();
            case "WEIGHTED_ROUND_ROBIN" -> new WeightedRoundRobin();
            case "LEAST_ACTIVE_REQUESTS" -> new LeastActiveRequests();
            case "IP_HASH" -> new IpHash();
            default -> throw new IllegalArgumentException("unknown algorithm " + name);
        };
    }

    /** Same as {@link #byName}. */
    public static LoadBalancingStrategy create(String name) {
        return byName(name);
    }
}
