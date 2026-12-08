package ltm.lb.backend;

/** Runtime-changeable fault injection: fake unhealthy, artificial delay. */
public final class FaultState {
    private volatile boolean healthy = true;
    private volatile int delayMs;

    public FaultState(int delayMs) {
        this.delayMs = delayMs;
    }

    public boolean healthy() {
        return healthy;
    }

    public void healthy(boolean h) {
        this.healthy = h;
    }

    public int delayMs() {
        return delayMs;
    }

    public void delayMs(int ms) {
        this.delayMs = ms;
    }
}
