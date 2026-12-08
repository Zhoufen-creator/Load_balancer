package ltm.lb.balancer.strategy;

import java.util.List;
import java.util.Optional;

import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.RequestContext;

public interface LoadBalancingStrategy {
    String name();

    Optional<Backend> select(List<Backend> candidates, RequestContext ctx);

    /** Reset internal state after backends/weights changed. */
    default void onTopologyChange(List<Backend> all) {
    }
}
