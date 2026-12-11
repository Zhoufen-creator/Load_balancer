package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import ltm.lb.balancer.config.LbConfig;
import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendPool;
import ltm.lb.balancer.core.BackendStatus;
import ltm.lb.balancer.monitor.BackendMetrics;
import ltm.lb.balancer.monitor.MetricsCollector;
import ltm.lb.balancer.strategy.RoundRobin;
import ltm.lb.common.util.FakeClock;

class MetricsCollectorTest {
    /** Fake backend on port 0: answers each connection with {@link #response}, or hangs when it is null. */
    static final class FakeBackend implements AutoCloseable {
        final ServerSocket server;
        final AtomicInteger connections = new AtomicInteger();
        final List<String> requestLines = new CopyOnWriteArrayList<>();
        final List<Socket> sockets = new CopyOnWriteArrayList<>();
        volatile String response;

        FakeBackend() throws IOException {
            server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread t = new Thread(this::acceptLoop, "fake-metrics-backend");
            t.setDaemon(true);
            t.start();
        }

        int port() {
            return server.getLocalPort();
        }

        private void acceptLoop() {
            while (!server.isClosed()) {
                try {
                    Socket s = server.accept();
                    connections.incrementAndGet();
                    sockets.add(s);
                    Thread.ofVirtual().start(() -> serve(s));
                } catch (IOException e) {
                    return;
                }
            }
        }

        private void serve(Socket s) {
            try {
                BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
                requestLines.add(r.readLine());
                String line;
                while ((line = r.readLine()) != null && !line.isEmpty()) {
                    // skip headers
                }
                String resp = response;
                if (resp == null) {
                    return; // hang: keep the socket open until close()
                }
                OutputStream out = s.getOutputStream();
                out.write(resp.getBytes(StandardCharsets.UTF_8));
                out.flush();
                s.close();
            } catch (IOException ignored) {
                // test teardown
            }
        }

        /** Close hung client sockets so stuck polls finish. */
        void releaseHung() throws IOException {
            for (Socket s : sockets) {
                s.close();
            }
        }

        @Override
        public void close() throws IOException {
            server.close();
            releaseHung();
        }
    }

    static String ok(String json) {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        return "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + b.length
                + "\r\nConnection: close\r\n\r\n" + json;
    }

    static String status(int code, String reason) {
        return "HTTP/1.1 " + code + " " + reason + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
    }

    static String json(double cpu, double mem, int capacity, int inFlight) {
        return "{\"id\":\"A\",\"ts\":\"2026-12-12T20:10:05.123+07:00\",\"cpu\":" + cpu + ",\"cpuCores\":8,\"mem\":" + mem
                + ",\"inFlight\":" + inFlight + ",\"capacity\":" + capacity + ",\"requestCount\":5,\"uptimeSec\":3}";
    }

    final FakeClock clock = new FakeClock();
    final LbConfig.MetricsConfig cfg = new LbConfig.MetricsConfig();
    FakeBackend fake;
    Backend backend;
    BackendPool pool;
    MetricsCollector collector;

    @BeforeEach
    void setUp() throws IOException {
        fake = new FakeBackend();
        cfg.timeoutMs = 300;
        backend = new Backend("A", "127.0.0.1", fake.port(), 1, clock);
        pool = new BackendPool("test", List.of(backend), new RoundRobin());
        collector = new MetricsCollector(pool, cfg, clock);
    }

    @AfterEach
    void tearDown() throws IOException {
        collector.stop();
        fake.close();
        collector.awaitIdle(3000);
    }

    void round() {
        collector.pollRound();
        assertTrue(collector.awaitIdle(3000), "poll did not finish");
    }

    @Test
    void validJsonStoresValuesWithClockTimestamps() {
        fake.response = ok(json(0.25, 0.5, 8, 3));
        round();
        BackendMetrics m = backend.metrics();
        long now = clock.currentTimeMillis();
        assertEquals(0.25, m.cpuEwma().value(), 1e-9);
        assertEquals(0.5, m.memEwma().value(), 1e-9);
        assertEquals(8, m.capacity().value(), 1e-9);
        assertEquals(3, m.inFlight().value(), 1e-9);
        assertEquals(now, m.cpuEwma().atMillis());
        assertEquals(now, m.memEwma().atMillis());
        assertEquals(now, m.capacity().atMillis());
        assertEquals(now, m.inFlight().atMillis());
        assertEquals(now, m.lastSuccessMillis());
        assertTrue(m.supported());
        assertEquals("GET /metrics HTTP/1.1", fake.requestLines.get(0));
        assertEquals(BackendStatus.UNKNOWN, backend.status(), "metrics must never change health status");
    }

    @Test
    void firstSampleInitializesEwmaSecondAppliesAlpha() {
        fake.response = ok(json(0.1, 0.2, 8, 1));
        round();
        assertEquals(0.1, backend.metrics().cpuEwma().value(), 1e-9);
        clock.advanceMillis(1000);
        fake.response = ok(json(0.5, 0.2, 4, 7));
        round();
        BackendMetrics m = backend.metrics();
        assertEquals(0.22, m.cpuEwma().value(), 1e-9);
        assertEquals(0.2, m.memEwma().value(), 1e-9);
        assertEquals(4, m.capacity().value(), 1e-9, "capacity taken as-is");
        assertEquals(7, m.inFlight().value(), 1e-9, "inFlight taken as-is");
        assertEquals(clock.currentTimeMillis(), m.cpuEwma().atMillis());
    }

    @Test
    void nullMissingAndUnknownFieldsAreNotProvided() {
        fake.response = ok("{\"cpu\":null,\"mem\":0.4,\"capacity\":null,\"extra\":{\"x\":[1,2]}}");
        round();
        BackendMetrics m = backend.metrics();
        assertNull(m.cpuEwma());
        assertNull(m.capacity());
        assertNull(m.inFlight());
        assertEquals(0.4, m.memEwma().value(), 1e-9);
    }

    @Test
    void bodyWithoutContentLengthIsReadToEof() {
        fake.response = "HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n" + json(0.3, 0.1, 2, 0);
        round();
        assertEquals(0.3, backend.metrics().cpuEwma().value(), 1e-9);
    }

    @Test
    void timeoutInvalidJsonAndHttp500LeaveValuesUnchanged() throws IOException {
        fake.response = ok(json(0.1, 0.2, 8, 1));
        round();
        BackendMetrics m = backend.metrics();
        BackendMetrics.Reading cpu = m.cpuEwma();
        BackendMetrics.Reading mem = m.memEwma();
        BackendMetrics.Reading cap = m.capacity();
        BackendMetrics.Reading inf = m.inFlight();
        long success = m.lastSuccessMillis();

        String[] bad = {null, ok("{not json"), ok("[1,2]"), status(500, "Internal Server Error")};
        for (String resp : bad) {
            clock.advanceMillis(1000);
            fake.response = resp;
            round();
            fake.releaseHung();
            assertSame(cpu, m.cpuEwma());
            assertSame(mem, m.memEwma());
            assertSame(cap, m.capacity());
            assertSame(inf, m.inFlight());
            assertEquals(success, m.lastSuccessMillis());
            assertTrue(m.supported());
        }
        assertEquals(1 + bad.length, fake.connections.get());

        // connection refused: no update either
        fake.close();
        clock.advanceMillis(1000);
        round();
        assertSame(cpu, m.cpuEwma());
        assertEquals(success, m.lastSuccessMillis());
        assertEquals(BackendStatus.UNKNOWN, backend.status());
    }

    @Test
    void http404MarksUnsupportedAndRetriesOnlyAfter30s() throws InterruptedException {
        fake.response = status(404, "Not Found");
        round();
        BackendMetrics m = backend.metrics();
        assertFalse(m.supported());
        assertEquals(1, fake.connections.get());

        clock.advanceMillis(29_999);
        round();
        Thread.sleep(100);
        assertEquals(1, fake.connections.get(), "no request within 30 s of a 404");

        clock.advanceMillis(1);
        fake.response = ok(json(0.1, 0.2, 8, 1));
        round();
        assertEquals(2, fake.connections.get(), "retried after 30 s");
        assertTrue(m.supported(), "200 after 404 marks supported again");
        assertEquals(0.1, m.cpuEwma().value(), 1e-9);
        assertEquals(BackendStatus.UNKNOWN, backend.status());
    }

    @Test
    void atMostOnePollInFlightPerBackend() throws Exception {
        cfg.timeoutMs = 3000;
        fake.response = null; // hang
        collector.pollRound();
        collector.pollRound();
        collector.pollRound();
        Thread.sleep(300);
        assertTrue(backend.metrics().pollInFlight());
        assertEquals(1, fake.connections.get());
        fake.releaseHung();
        assertTrue(collector.awaitIdle(3000));
        assertTrue(backend.metrics().isEmpty());
    }

    @Test
    void reAddedBackendWithSameIdStartsEmpty() {
        fake.response = ok(json(0.1, 0.2, 8, 1));
        round();
        assertFalse(backend.metrics().isEmpty());

        assertTrue(pool.remove(backend));
        Backend again = new Backend("A", "127.0.0.1", fake.port(), 1, clock);
        assertTrue(pool.addIfAbsent(again).isEmpty());
        assertNotSame(backend.metrics(), again.metrics());
        BackendMetrics m = again.metrics();
        assertTrue(m.isEmpty());
        assertNull(m.cpuEwma());
        assertNull(m.memEwma());
        assertNull(m.capacity());
        assertNull(m.inFlight());
        assertEquals(-1, m.lastSuccessMillis());
        assertTrue(m.supported());
    }
}
