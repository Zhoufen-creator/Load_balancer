package ltm.lb.balancer.health;

import ltm.lb.balancer.core.BackendStatus;

/**
 * UNKNOWN →UP on 1 success, →DOWN on 1 failure; UP→DOWN after unhealthyThreshold consecutive failures;
 * DOWN→UP after healthyThreshold consecutive successes. An opposite result resets the streak.
 */
public final class HealthStateMachine {
    private final int healthyThreshold;
    private final int unhealthyThreshold;
    private BackendStatus status = BackendStatus.UNKNOWN;
    private int successStreak;
    private int failureStreak;

    public HealthStateMachine(int healthyThreshold, int unhealthyThreshold) {
        this.healthyThreshold = healthyThreshold;
        this.unhealthyThreshold = unhealthyThreshold;
    }

    public synchronized BackendStatus status() {
        return status;
    }

    /** Feed one probe result; returns the new status if it changed, else null. */
    public synchronized BackendStatus onResult(boolean ok) {
        if (ok) {
            successStreak++;
            failureStreak = 0;
        } else {
            failureStreak++;
            successStreak = 0;
        }
        BackendStatus next = status;
        switch (status) {
            case UNKNOWN -> next = ok ? BackendStatus.UP : BackendStatus.DOWN;
            case UP -> {
                if (!ok && failureStreak >= unhealthyThreshold) {
                    next = BackendStatus.DOWN;
                }
            }
            case DOWN -> {
                if (ok && successStreak >= healthyThreshold) {
                    next = BackendStatus.UP;
                }
            }
        }
        if (next != status) {
            status = next;
            successStreak = 0;
            failureStreak = 0;
            return next;
        }
        return null;
    }
}
