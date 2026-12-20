package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendPool;
import ltm.lb.balancer.core.BackendStatus;
import ltm.lb.balancer.core.RequestContext;
import ltm.lb.balancer.metrics.Metrics;
import ltm.lb.balancer.strategy.LeastActiveRequests;
import ltm.lb.common.util.FakeClock;

class ReservationTest {
    private final Backend a = new Backend("A", "localhost", 9001, 1);
    private final Backend b = new Backend("B", "localhost", 9002, 1);
    private final BackendPool pool = new BackendPool("test", List.of(a, b), new LeastActiveRequests());
    private final Metrics metrics = new Metrics(new FakeClock());
    private final RequestContext request = RequestContext.of("127.0.0.1");

    ReservationTest() {
        a.status(BackendStatus.UP);
        b.status(BackendStatus.UP);
    }

    @Test
    void simultaneousReservationsSeePreviousSelections() throws Exception {
        var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = IntStream.range(0, 128).mapToObj(i -> executor.submit(() -> {
                start.await();
                return pool.selectAndReserve(request, List.of(), null, metrics).orElseThrow();
            })).toList();
            start.countDown();
            for (var f : futures) f.get(5, TimeUnit.SECONDS);
            assertEquals(64, a.load());
            assertEquals(64, b.load());
            assertEquals(128, metrics.activeRequests.get());
            for (var f : futures) f.get().close();
        }
        assertEquals(0, a.load() + b.load());
        assertEquals(0, metrics.activeRequests.get());
    }

    @Test
    void retryExcludesStickyTargetAndReleasesOnlyItsOwnAttempt() {
        try (var first = pool.selectAndReserve(request, List.of(), "B", metrics).orElseThrow()) {
            assertSame(b, first.backend());
            assertEquals(1, b.load());
        }
        try (var retry = pool.selectAndReserve(request, List.of(b), "B", metrics).orElseThrow()) {
            assertSame(a, retry.backend());
            assertEquals(0, b.load());
            assertEquals(1, metrics.activeRequests.get());
        }
        assertTrue(pool.selectAndReserve(request, List.of(a, b), "B", metrics).isEmpty());
        assertEquals(0, metrics.activeRequests.get());
    }

    @Test
    void tunnelOwnsOneSlotUntilClosed() {
        var slot = pool.selectAndReserve(request, List.of(), "A", metrics).orElseThrow();
        slot.upgradeToTunnel();
        assertEquals(0, a.activeRequests().get());
        assertEquals(1, a.activeTunnels().get());
        assertEquals(0, metrics.activeRequests.get());
        assertEquals(1, metrics.activeTunnels.get());
        assertThrows(IllegalStateException.class, slot::upgradeToTunnel);
        pool.markForRemoval(a);
        assertTrue(pool.removeIdle().isEmpty());
        slot.close();
        slot.close();
        assertEquals(0, a.load());
        assertEquals(0, metrics.activeTunnels.get());
        assertEquals(List.of(a), pool.removeIdle());
    }
}
