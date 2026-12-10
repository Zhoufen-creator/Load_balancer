package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import ltm.lb.balancer.proxy.BackendConnectionPool;
import ltm.lb.common.util.FakeClock;

class BackendConnectionPoolTest {
    final FakeClock clock = new FakeClock();
    final BackendConnectionPool pool = new BackendConnectionPool(clock);
    final List<Socket> opened = new ArrayList<>();
    ServerSocket server;

    @BeforeEach
    void start() throws IOException {
        server = new ServerSocket(0, 200, InetAddress.getLoopbackAddress());
    }

    @AfterEach
    void stop() throws IOException {
        pool.closeAll();
        for (Socket s : opened) {
            s.close();
        }
        server.close();
    }

    Socket connect() throws IOException {
        Socket s = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
        opened.add(s);
        return s;
    }

    @Test
    void emptyPoolReturnsNothing() {
        assertTrue(pool.acquire("A").isEmpty());
        assertEquals(0, pool.idleCount("A"));
    }

    @Test
    void acquireReturnsMostRecentlyReleased() throws IOException {
        Socket s1 = connect();
        Socket s2 = connect();
        pool.release("A", s1);
        pool.release("A", s2);
        assertEquals(2, pool.idleCount("A"));
        assertSame(s2, pool.acquire("A").orElseThrow());
        assertSame(s1, pool.acquire("A").orElseThrow());
        assertTrue(pool.acquire("A").isEmpty());
        assertTrue(pool.acquire("B").isEmpty());
        assertFalse(s1.isClosed());
        assertFalse(s2.isClosed());
    }

    @Test
    void releaseBeyondLimitClosesSocket() throws IOException {
        List<Socket> kept = new ArrayList<>();
        for (int i = 0; i < BackendConnectionPool.MAX_IDLE_PER_BACKEND; i++) {
            Socket s = connect();
            kept.add(s);
            pool.release("A", s);
        }
        assertEquals(32, pool.idleCount("A"));
        Socket extra = connect();
        pool.release("A", extra);
        assertTrue(extra.isClosed());
        assertEquals(32, pool.idleCount("A"));
        assertTrue(kept.stream().noneMatch(Socket::isClosed));
    }

    @Test
    void expiredSocketIsNotReturnedByAcquire() throws IOException {
        Socket old = connect();
        pool.release("A", old);
        clock.advanceMillis(BackendConnectionPool.IDLE_TIMEOUT_MS + 1);
        assertTrue(pool.acquire("A").isEmpty());
        assertTrue(old.isClosed());
        assertEquals(0, pool.idleCount("A"));
    }

    @Test
    void expiredSocketSkippedButFreshOneReturned() throws IOException {
        Socket old = connect();
        pool.release("A", old);
        clock.advanceMillis(20000);
        Socket fresh = connect();
        pool.release("A", fresh);
        clock.advanceMillis(15000);
        assertSame(fresh, pool.acquire("A").orElseThrow());
        pool.release("A", fresh);
        // old is at the tail; take fresh, then old must be dropped and closed
        assertSame(fresh, pool.acquire("A").orElseThrow());
        assertTrue(pool.acquire("A").isEmpty());
        assertTrue(old.isClosed());
    }

    @Test
    void evictExpiredClosesOldSockets() throws IOException {
        Socket a1 = connect();
        Socket b1 = connect();
        pool.release("A", a1);
        pool.release("B", b1);
        clock.advanceMillis(10000);
        Socket a2 = connect();
        pool.release("A", a2);
        pool.evictExpired();
        assertEquals(2, pool.idleCount("A"));
        assertFalse(a1.isClosed());

        clock.advanceMillis(25000);
        pool.evictExpired();
        assertTrue(a1.isClosed());
        assertTrue(b1.isClosed());
        assertFalse(a2.isClosed());
        assertEquals(1, pool.idleCount("A"));
        assertEquals(0, pool.idleCount("B"));
        assertSame(a2, pool.acquire("A").orElseThrow());
    }

    @Test
    void closedSocketIsNeverReturned() throws IOException {
        Socket s1 = connect();
        Socket s2 = connect();
        pool.release("A", s1);
        pool.release("A", s2);
        s2.close();
        assertSame(s1, pool.acquire("A").orElseThrow());
        s1.close();
        pool.release("A", s1);
        assertTrue(pool.acquire("A").isEmpty());
        assertEquals(0, pool.idleCount("A"));
    }

    @Test
    void closeAllForOneBackendLeavesOthers() throws IOException {
        Socket a1 = connect();
        Socket a2 = connect();
        Socket b1 = connect();
        pool.release("A", a1);
        pool.release("A", a2);
        pool.release("B", b1);
        pool.closeAll("A");
        assertTrue(a1.isClosed());
        assertTrue(a2.isClosed());
        assertEquals(0, pool.idleCount("A"));
        assertTrue(pool.acquire("A").isEmpty());
        assertFalse(b1.isClosed());
        assertEquals(1, pool.idleCount("B"));

        pool.closeAll();
        assertTrue(b1.isClosed());
        assertEquals(0, pool.idleCount("B"));
    }

    @Test
    void concurrentAcquireReleaseNeverSharesSocket() throws Exception {
        int sockets = 12;
        for (int i = 0; i < sockets; i++) {
            pool.release("A", connect());
        }
        Set<Socket> inUse = ConcurrentHashMap.newKeySet();
        AtomicInteger conflicts = new AtomicInteger();
        AtomicInteger acquired = new AtomicInteger();
        int threads = 8;
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> fs = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                fs.add(ex.submit(() -> {
                    go.await();
                    for (int i = 0; i < 5000; i++) {
                        Optional<Socket> s = pool.acquire("A");
                        if (s.isEmpty()) {
                            Thread.yield();
                            continue;
                        }
                        acquired.incrementAndGet();
                        if (!inUse.add(s.get())) {
                            conflicts.incrementAndGet();
                        }
                        Thread.yield();
                        inUse.remove(s.get());
                        pool.release("A", s.get());
                    }
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> f : fs) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            ex.shutdownNow();
        }
        assertEquals(0, conflicts.get());
        assertTrue(acquired.get() > 0);
        assertEquals(sockets, pool.idleCount("A"));
        assertTrue(opened.stream().noneMatch(Socket::isClosed));
    }
}
