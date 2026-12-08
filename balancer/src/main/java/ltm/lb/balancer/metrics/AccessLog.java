package ltm.lb.balancer.metrics;

import java.util.logging.Logger;

import ltm.lb.common.util.Clock;

/** One line per request and per closed tunnel (ARCHITECTURE §13). */
public final class AccessLog {
    private static final Logger LOG = Logger.getLogger("ltm.lb.access");
    private final boolean enabled;

    public AccessLog(boolean enabled) {
        this.enabled = enabled;
    }

    public void request(String rid, String ip, String requestLine, String backend, int status, long bytes, long ms, int attempts) {
        if (!enabled) {
            return;
        }
        LOG.info(Clock.SYSTEM.isoNow() + " rid=" + rid + " ip=" + ip + " \"" + requestLine + "\" backend=" + (backend == null ? "-" : backend)
                + " status=" + status + " bytes=" + bytes + " ms=" + ms + " attempts=" + attempts);
    }

    public void tunnel(String rid, String backend, long durationMs, long up, long down, String reason) {
        if (!enabled) {
            return;
        }
        LOG.info(Clock.SYSTEM.isoNow() + " tunnel closed rid=" + rid + " backend=" + backend + " duration=" + durationMs + "ms up="
                + up + "B down=" + down + "B reason=" + reason);
    }
}
