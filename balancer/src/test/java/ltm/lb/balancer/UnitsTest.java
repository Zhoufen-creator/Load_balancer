package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import ltm.lb.balancer.core.BackendStatus;
import ltm.lb.balancer.health.HealthStateMachine;
import ltm.lb.balancer.limit.ConnectionLimiter;
import ltm.lb.balancer.limit.RateLimiter;
import ltm.lb.balancer.limit.TokenBucket;
import ltm.lb.balancer.metrics.RpsMeter;
import ltm.lb.common.util.FakeClock;
import ltm.lb.common.util.IoUtil;

class UnitsTest {
    @Test
    void tokenBucket() {
        FakeClock c = new FakeClock();
        TokenBucket b = new TokenBucket(10, 5, c);
        for (int i = 0; i < 10; i++) {
            assertEquals(0, b.tryAcquire());
        }
        assertEquals(1, b.tryAcquire()); // ceil(1/5) = 1
        c.advanceMillis(1000);
        int ok = 0;
        for (int i = 0; i < 20; i++) {
            if (b.tryAcquire() == 0) {
                ok++;
            }
        }
        assertEquals(5, ok);
        c.advanceMillis(60_000);
        assertTrue(b.tryAcquire() == 0 && b.tokens() <= 10);
        TokenBucket slow = new TokenBucket(1, 0.5, c);
        slow.tryAcquire();
        assertEquals(2, slow.tryAcquire()); // ceil(1/0.5)
    }

    @Test
    void rateLimiterPerIpExemptAndEviction() {
        FakeClock c = new FakeClock();
        RateLimiter r = new RateLimiter(new RateLimiter.Settings(true, 2, 1, true), c);
        assertEquals(0, r.tryAcquire("10.0.0.1"));
        assertEquals(0, r.tryAcquire("10.0.0.1"));
        assertTrue(r.tryAcquire("10.0.0.1") > 0);
        assertEquals(0, r.tryAcquire("10.0.0.2"), "separate bucket per IP");
        for (int i = 0; i < 100; i++) {
            assertEquals(0, r.tryAcquire("127.0.0.1"), "loopback exempt");
        }
        assertEquals(1, r.drainWindow().get("10.0.0.1"));
        assertEquals("10.0.0.1", r.topOffenders(5).get(0).ip());
        c.advanceMillis(130_000);
        assertEquals(2, r.evictIdle(120_000));
        r.update(new RateLimiter.Settings(true, 2, 1, false));
        assertEquals(0, r.tryAcquire("127.0.0.1"));
        assertEquals(0, r.tryAcquire("127.0.0.1"));
        assertTrue(r.tryAcquire("127.0.0.1") > 0, "loopback limited when not exempt");
        r.update(new RateLimiter.Settings(false, 2, 1, false));
        assertEquals(0, r.tryAcquire("127.0.0.1"), "disabled");
    }

    @Test
    void connectionLimiter() {
        ConnectionLimiter l = new ConnectionLimiter(2, 3, IoUtil::isLoopback);
        assertEquals(ConnectionLimiter.Result.OK, l.tryOpen("10.0.0.1"));
        assertEquals(ConnectionLimiter.Result.OK, l.tryOpen("10.0.0.1"));
        assertEquals(ConnectionLimiter.Result.PER_IP, l.tryOpen("10.0.0.1"));
        assertEquals(ConnectionLimiter.Result.OK, l.tryOpen("127.0.0.1"));
        assertEquals(ConnectionLimiter.Result.TOTAL, l.tryOpen("10.0.0.9"));
        l.release("10.0.0.1");
        l.release("10.0.0.1");
        l.release("127.0.0.1");
        assertEquals(0, l.total());
        assertEquals(0, l.perIp("10.0.0.1"));
    }

    @Test
    void healthStateMachine() {
        HealthStateMachine m = new HealthStateMachine(2, 2);
        assertEquals(BackendStatus.UP, m.onResult(true));
        assertNull(m.onResult(false));
        assertEquals(BackendStatus.DOWN, m.onResult(false));
        assertNull(m.onResult(true));
        assertEquals(BackendStatus.UP, m.onResult(true));
        HealthStateMachine d = new HealthStateMachine(2, 2);
        assertEquals(BackendStatus.DOWN, d.onResult(false));
        HealthStateMachine alt = new HealthStateMachine(2, 2);
        alt.onResult(true);
        for (int i = 0; i < 20; i++) {
            assertNull(alt.onResult(i % 2 == 0 ? false : true), "alternating never flips");
        }
        assertEquals(BackendStatus.UP, alt.status());
    }

    @Test
    void rpsMeter() {
        FakeClock c = new FakeClock();
        RpsMeter r = new RpsMeter(c);
        for (int s = 0; s < 5; s++) {
            for (int i = 0; i < 10; i++) {
                r.mark();
                c.advanceMillis(100);
            }
        }
        assertEquals(10.0, r.rate(), 0.001);
        c.advanceMillis(3000);
        assertEquals(0.0, r.rate(), 0.001);
    }

    @Test
    void loopbackDetection() {
        assertTrue(IoUtil.isLoopback("127.0.0.1"));
        assertTrue(IoUtil.isLoopback("0:0:0:0:0:0:0:1"));
        assertFalse(IoUtil.isLoopback("192.168.1.2"));
        assertFalse(List.of().contains("x"));
    }
}
