package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import org.junit.jupiter.api.Test;

import ltm.lb.balancer.core.BackendStatus;
import ltm.lb.balancer.health.HealthStateMachine;
import ltm.lb.balancer.limit.ConnectionLimiter;
import ltm.lb.balancer.limit.RateLimiter;
import ltm.lb.balancer.limit.TokenBucket;
import ltm.lb.balancer.metrics.AccessLog;
import ltm.lb.balancer.metrics.LatencyEwma;
import ltm.lb.balancer.metrics.RpsMeter;
import ltm.lb.balancer.proxy.ClientConnection;
import ltm.lb.common.http.HttpHeadReader;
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

    @Test
    void rpsMeterConcurrentMarksAreNotLost() throws Exception {
        FakeClock c = new FakeClock();
        RpsMeter r = new RpsMeter(c);
        int threads = 8;
        int each = 20_000;
        List<Thread> ts = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            ts.add(Thread.ofVirtual().start(() -> {
                for (int i = 0; i < each; i++) {
                    r.mark();
                }
            }));
        }
        for (Thread t : ts) {
            t.join();
        }
        c.advanceMillis(1000);
        assertEquals(threads * each / 3.0, r.rate(), 0.001);
    }

    @Test
    void latencyEwma() throws Exception {
        LatencyEwma e = new LatencyEwma(0.2);
        assertTrue(Double.isNaN(e.value()));
        e.record(10);
        assertEquals(10.0, e.value(), 1e-9);
        e.record(20);
        assertEquals(12.0, e.value(), 1e-9);
        LatencyEwma same = new LatencyEwma(0.5);
        List<Thread> ts = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            ts.add(Thread.ofVirtual().start(() -> {
                for (int i = 0; i < 10_000; i++) {
                    same.record(7);
                }
            }));
        }
        for (Thread t : ts) {
            t.join();
        }
        assertEquals(7.0, same.value(), 1e-9);
    }

    @Test
    void latencyEwmaRestartsAfterALongGap() {
        LatencyEwma e = new LatencyEwma(0.2, 10_000);
        e.record(300, 1_000);                // slow period
        e.record(300, 2_000);
        e.record(1, 12_000);                 // 10 s gap: blended (not more than restartAfterMs)
        assertEquals(240.2, e.value(), 1e-9);
        e.record(1, 22_001);                 // gap > 10 s: the old average is dropped
        assertEquals(1.0, e.value(), 1e-9);
        assertEquals(22_001, e.lastSampleMillis());
    }

    @Test
    void asyncWriterKeepsOrderAndLosesNoLine() throws Exception {
        List<String> out = Collections.synchronizedList(new ArrayList<>());
        // tiny queue: producers must block (not drop) while the writer catches up
        AccessLog.AsyncWriter<String> w = new AccessLog.AsyncWriter<>("test-writer", 16, out::add);
        int producers = 8;
        int each = 5_000;
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> ts = new ArrayList<>();
        for (int p = 0; p < producers; p++) {
            int id = p;
            ts.add(Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    return;
                }
                for (int i = 0; i < each; i++) {
                    w.submit(id + ":" + i);
                }
            }));
        }
        start.countDown();
        for (Thread t : ts) {
            t.join();
        }
        assertTrue(w.flush(10_000));
        assertEquals(0, w.pending());
        assertEquals(producers * each, out.size());
        int[] next = new int[producers];
        synchronized (out) {
            for (String line : out) {
                int p = Integer.parseInt(line.substring(0, line.indexOf(':')));
                int i = Integer.parseInt(line.substring(line.indexOf(':') + 1));
                assertEquals(next[p], i, "per-producer order kept");
                next[p]++;
            }
        }
        // single producer: global FIFO order, flushed on close
        List<String> seq = Collections.synchronizedList(new ArrayList<>());
        AccessLog.AsyncWriter<String> w2 = new AccessLog.AsyncWriter<>("test-writer-2", 1000, seq::add);
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 3000; i++) {
            expected.add("line-" + i);
            w2.submit("line-" + i);
        }
        w2.close(10_000);
        assertEquals(expected, new ArrayList<>(seq));
        w2.submit("after-close");
        assertEquals("after-close", seq.get(seq.size() - 1), "a line submitted after close is still published");
    }

    @Test
    void asyncWriterSurvivesSinkFailure() throws Exception {
        List<String> out = Collections.synchronizedList(new ArrayList<>());
        AccessLog.AsyncWriter<String> w = new AccessLog.AsyncWriter<>("test-writer-3", 100, s -> {
            if (s.equals("bad")) {
                throw new IllegalStateException("boom");
            }
            out.add(s);
        });
        w.submit("a");
        w.submit("bad");
        w.submit("b");
        assertTrue(w.flush(5000));
        assertEquals(List.of("a", "b"), new ArrayList<>(out));
        w.close(1000);
    }

    @Test
    void asyncWriterLosesNoLineAcrossFlushAndCloseWithConcurrentWriters() throws Exception {
        List<String> out = Collections.synchronizedList(new ArrayList<>());
        AccessLog.AsyncWriter<String> w = new AccessLog.AsyncWriter<>("test-writer-close", 64, out::add);
        int producers = 8;
        int each = 4_000;
        AtomicInteger done = new AtomicInteger();
        CountDownLatch halfway = new CountDownLatch(producers);
        List<Thread> ts = new ArrayList<>();
        for (int p = 0; p < producers; p++) {
            int id = p;
            ts.add(Thread.ofVirtual().start(() -> {
                for (int i = 0; i < each; i++) {
                    w.submit(id + ":" + i);
                    if (i == each / 2) {
                        halfway.countDown();
                    }
                }
                done.incrementAndGet();
            }));
        }
        halfway.await();
        assertTrue(w.flush(10_000), "flush while producers keep writing");
        // shutdown while producers are still submitting: lines queued before are drained, later ones written inline
        assertTrue(w.close(10_000));
        for (Thread t : ts) {
            t.join();
        }
        assertEquals(producers, done.get());
        assertFalse(w.writerAlive(), "writer stopped by close");
        w.submit("late");
        assertEquals(producers * each + 1, out.size(), "no line lost across flush/close");
        assertEquals("late", out.get(out.size() - 1));
        int[] next = new int[producers];
        synchronized (out) {
            for (String line : out.subList(0, out.size() - 1)) {
                int p = Integer.parseInt(line.substring(0, line.indexOf(':')));
                assertEquals(next[p], Integer.parseInt(line.substring(line.indexOf(':') + 1)), "per-producer order kept");
                next[p]++;
            }
        }
    }

    @Test
    void asyncWriterSurvivesErrorFromHandler() throws Exception {
        List<String> out = Collections.synchronizedList(new ArrayList<>());
        AccessLog.AsyncWriter<String> w = new AccessLog.AsyncWriter<>("test-writer-error", 100, s -> {
            if (s.equals("oom")) {
                throw new OutOfMemoryError("simulated");
            }
            if (s.equals("assert")) {
                throw new AssertionError("simulated");
            }
            out.add(s);
        });
        w.submit("a");
        w.submit("oom");
        w.submit("b");
        assertTrue(w.flush(5000));
        w.submit("assert");
        w.submit("c");
        assertTrue(w.flush(5000));
        assertTrue(w.writerAlive(), "writer thread survives an Error thrown by the handler");
        assertEquals(List.of("a", "b", "c"), new ArrayList<>(out));
        assertEquals(2, w.failures());
        assertEquals(0, w.inlineWrites(), "lines still go through the writer thread");
        w.close(1000);
    }

    @Test
    void asyncWriterProducerDoesNotHangWhenWriterIsDead() {
        List<String> out = Collections.synchronizedList(new ArrayList<>());
        // the "writer" thread ignores its task and exits at once: nobody drains the queue
        AccessLog.AsyncWriter<String> w = new AccessLog.AsyncWriter<>(2, out::add, r -> new Thread(() -> {
        }, "dead-writer"));
        List<String> expected = new ArrayList<>();
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            for (int i = 0; i < 50; i++) {
                expected.add("l" + i);
                w.submit("l" + i);
            }
            assertTrue(w.flush(1000));
        });
        assertFalse(w.writerAlive());
        assertEquals(expected, new ArrayList<>(out), "every line written inline, in order");
        assertTrue(w.inlineWrites() > 0);
        assertEquals(0, w.pending());
    }

    @Test
    void accessLogPublishesOneRecordPerRequestThroughWriter() throws Exception {
        List<LogRecord> recs = Collections.synchronizedList(new ArrayList<>());
        AccessLog.AsyncWriter<LogRecord> w = new AccessLog.AsyncWriter<>("test-access", 100, recs::add);
        AccessLog log = new AccessLog(true, w);
        log.request("abc12345", "10.0.0.1", "GET /api/info HTTP/1.1", "B", 200, 312, 4, 1);
        log.request("abc12346", "10.0.0.1", "GET /x HTTP/1.1", null, 503, 0, 0, 0);
        log.tunnel("abc12347", "A", 1500, 10, 20, "client closed");
        assertTrue(w.flush(5000));
        assertEquals(3, recs.size());
        LogRecord r = recs.get(0);
        assertEquals(Level.INFO, r.getLevel());
        assertEquals("ltm.lb.access", r.getLoggerName());
        assertTrue(r.getMessage().matches("\\S+ rid=abc12345 ip=10\\.0\\.0\\.1 \"GET /api/info HTTP/1\\.1\" backend=B status=200 bytes=312 ms=4 attempts=1"),
                r.getMessage());
        assertTrue(recs.get(1).getMessage().contains(" backend=- status=503 "));
        assertTrue(recs.get(2).getMessage().contains(" tunnel closed rid=abc12347 backend=A duration=1500ms up=10B down=20B reason=client closed"));
        new AccessLog(false, w).request("x", "ip", "GET / HTTP/1.1", "A", 200, 0, 0, 1);
        assertTrue(w.flush(5000));
        assertEquals(3, recs.size(), "disabled access log writes nothing");
        w.close(1000);
    }

    @Test
    void logFormatterMatchesStringFormatLayout() {
        LogRecord r = new LogRecord(Level.INFO, "hello");
        r.setLoggerName("ltm.lb.access");
        r.setMillis(1_700_000_000_007L);
        String expected = String.format("%1$tH:%1$tM:%1$tS.%1$tL", r.getMillis()) + " " + String.format("%-7s", "INFO") + " "
                + String.format("%-14s", "access") + " hello" + System.lineSeparator();
        assertEquals(expected, App.formatLine(r, "hello"));
        LogRecord w = new LogRecord(Level.WARNING, "x");
        w.setLoggerName(null);
        w.setMillis(1_700_000_000_123L);
        w.setThrown(new IOException("io"));
        String exp2 = String.format("%1$tH:%1$tM:%1$tS.%1$tL", w.getMillis()) + " " + String.format("%-7s", "WARNING") + " "
                + String.format("%-14s", "") + " x" + System.lineSeparator() + "    java.io.IOException: io" + System.lineSeparator();
        assertEquals(exp2, App.formatLine(w, "x"));
    }

    /** Counts calls to the underlying stream's available() (each one is a socket ioctl on a real socket). */
    private static final class CountingStream extends InputStream {
        final InputStream in;
        final AtomicInteger availableCalls = new AtomicInteger();
        final int chunk;

        CountingStream(byte[] data, int chunk) {
            this.in = new ByteArrayInputStream(data);
            this.chunk = chunk;
        }

        @Override
        public int read() throws IOException {
            return in.read();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            return in.read(b, off, Math.min(len, chunk)); // deliver in small segments like a socket
        }

        @Override
        public int available() {
            availableCalls.incrementAndGet();
            return 0; // a socket with nothing more in its receive buffer
        }
    }

    @Test
    void socketBufferedInputStreamAnswersAvailableFromBuffer() throws Exception {
        String head = "GET /api/info HTTP/1.1\r\nHost: 127.0.0.1:8080\r\nUser-Agent: test\r\nAccept: */*\r\n\r\n";
        String body = "x".repeat(40_000);
        byte[] data = (head + body).getBytes(StandardCharsets.ISO_8859_1);
        CountingStream raw = new CountingStream(data, 64);
        ClientConnection.SocketBufferedInputStream in = new ClientConnection.SocketBufferedInputStream(raw, 1024);
        byte[] got = HttpHeadReader.readHeadBytes(in, 16384, HttpHeadReader.NO_HOOK);
        assertEquals(head, new String(got, StandardCharsets.ISO_8859_1));
        // one socket available() per buffer refill (64-byte segments), not one per head byte
        assertTrue(raw.availableCalls.get() <= head.length() / 64 + 2, "available() calls: " + raw.availableCalls.get());
        // rest of the stream: small reads, a large read (bypasses the buffer), single bytes, then EOF
        byte[] buf = new byte[20_000];
        int total = 0;
        int n;
        while ((n = in.read(buf, 0, total % 2 == 0 ? 10 : buf.length)) > 0) {
            for (int i = 0; i < n; i++) {
                assertEquals('x', buf[i]);
            }
            total += n;
        }
        assertEquals(body.length(), total);
        assertEquals(-1, in.read());
        assertEquals(-1, in.read(buf, 0, 5));
        assertEquals(0, in.read(buf, 0, 0));
        ClientConnection.SocketBufferedInputStream one = new ClientConnection.SocketBufferedInputStream(
                new ByteArrayInputStream(new byte[] {1, 2, 3}), 2);
        assertEquals(1, one.read());
        assertEquals(1, one.available(), "buffered byte reported without asking the source");
        assertEquals(1, one.skip(5));
        assertEquals(3, one.read());
        assertEquals(-1, one.read());
    }
}
