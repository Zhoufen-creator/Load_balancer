package ltm.lb.balancer.core;

/** Maps a request to a pool. MVP: always the default pool (Ext 2 would add path prefixes). */
public final class Router {
    private final BackendPool defaultPool;

    public Router(BackendPool defaultPool) {
        this.defaultPool = defaultPool;
    }

    public BackendPool route(RequestContext ctx) {
        return defaultPool;
    }

    public BackendPool defaultPool() {
        return defaultPool;
    }
}
