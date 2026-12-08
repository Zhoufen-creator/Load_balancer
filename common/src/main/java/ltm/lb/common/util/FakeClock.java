package ltm.lb.common.util;

import java.util.concurrent.atomic.AtomicLong;

/** Manually advanced clock for tests. */
public final class FakeClock implements Clock {
    private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
    private final AtomicLong millis = new AtomicLong(1_700_000_000_000L);

    @Override
    public long nanoTime() {
        return nanos.get();
    }

    @Override
    public long currentTimeMillis() {
        return millis.get();
    }

    public void advanceMillis(long ms) {
        nanos.addAndGet(ms * 1_000_000L);
        millis.addAndGet(ms);
    }

    public void advanceNanos(long ns) {
        nanos.addAndGet(ns);
        millis.addAndGet(ns / 1_000_000L);
    }
}
