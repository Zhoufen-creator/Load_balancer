package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import ltm.lb.backend.BackendApp;
import ltm.lb.balancer.config.ConfigValidator;
import ltm.lb.balancer.config.LbConfig;
import ltm.lb.common.http.BodyCopier;
import ltm.lb.common.http.BodyFraming;
import ltm.lb.common.http.HttpHeadReader;
import ltm.lb.common.http.HttpRequestHead;
import ltm.lb.common.http.HttpResponseHead;
import ltm.lb.common.util.IoUtil;

/**
 * NFR-04 / ARCHITECTURE §5 step 9, §8: a backend that resets the connection before the first response byte (like a hard
 * kill) must not surface as a 502 for bodiless GET/HEAD/OPTIONS: the LB retries once on another backend.
 */
class FailoverIT {
    /** When the fake backend resets a data-path connection. */
    enum Mode {
        /** Right after accept, before reading anything (armed once the backend is UP; health probes are reset too). */
        AFTER_ACCEPT,
        /** After reading the request head, before any response byte; {@code /health} still answers 200. */
        AFTER_HEAD
    }

    BackendApp real;
    ResetBackend fake;
    LoadBalancer lb;
    final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build();

    // ------------------------------------------------------------------ harness

    /** Fake backend on an ephemeral port that resets data-path connections (SO_LINGER 0, then close). */
    static final class ResetBackend implements Closeable {
        final ServerSocket server;
        final Mode mode;
        volatile boolean armed;
        /** Data-path requests whose head was read and then reset (AFTER_HEAD). */
        final AtomicInteger headResets = new AtomicInteger();
        /** Connections reset right after accept (AFTER_ACCEPT, armed). */
        final AtomicInteger acceptResets = new AtomicInteger();
        final List<Socket> open = new ArrayList<>();

        ResetBackend(Mode mode) throws IOException {
            this.mode = mode;
            this.armed = mode == Mode.AFTER_HEAD;
            this.server = new ServerSocket(0, 200, InetAddress.getLoopbackAddress());
            Thread.ofPlatform().daemon().name("fake-backend-accept").start(this::acceptLoop);
        }

        int port() {
            return server.getLocalPort();
        }

        private void acceptLoop() {
            while (!server.isClosed()) {
                Socket s;
                try {
                    s = server.accept();
                } catch (IOException e) {
                    return;
                }
                if (mode == Mode.AFTER_ACCEPT && armed) {
                    acceptResets.incrementAndGet();
                    reset(s);
                    continue;
                }
                Thread.ofVirtual().start(() -> serve(s));
            }
        }

        private void serve(Socket s) {
            try {
                s.setSoTimeout(5000);
                InputStream in = new BufferedInputStream(s.getInputStream());
                HttpRequestHead head = HttpHeadReader.readRequest(in, 65536, HttpHeadReader.NO_HOOK);
                if (head == null) {
                    IoUtil.closeQuietly(s);
                    return;
                }
                if (head.path().equals("/health")) {
                    OutputStream out = s.getOutputStream();
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK")
                            .getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    IoUtil.closeQuietly(s);
                    return;
                }
                headResets.incrementAndGet();
                reset(s);
            } catch (IOException e) {
                IoUtil.closeQuietly(s);
            }
        }

        static void reset(Socket s) {
            try {
                s.setSoLinger(true, 0);
            } catch (IOException ignored) {
                // closing below is all we can do
            }
            IoUtil.closeQuietly(s);
        }

        @Override
        public void close() {
            IoUtil.closeQuietly(server);
        }
    }

    /** LB over [fake, real] with ROUND_ROBIN. */
    void start(Mode mode, Consumer<LbConfig> customize) throws IOException {
        fake = new ResetBackend(mode);
        real = new BackendApp(new BackendApp.Options("A", "127.0.0.1", 0, "#000000", 0, 0, null)).start();
        LbConfig c = new LbConfig();
        c.listen.host = "127.0.0.1";
        c.listen.port = 0;
        c.admin.port = 0;
        c.algorithm = "ROUND_ROBIN";
        c.healthCheck.intervalMs = 200;
        c.healthCheck.timeoutMs = 100;
        c.metrics.enabled = false; // these tests count backend connections; /metrics polling would add some
        if (mode == Mode.AFTER_ACCEPT) {
            // the fake cannot tell health probes from data requests without reading: keep it UP while it resets probes
            c.healthCheck.unhealthyThreshold = 1_000_000;
        }
        c.logging.accessLog = false;
        c.backends.add(new LbConfig.BackendDef("F", "127.0.0.1", fake.port(), 1));
        c.backends.add(new LbConfig.BackendDef("A", "127.0.0.1", real.port(), 1));
        customize.accept(c);
        assertEquals(List.of(), ConfigValidator.validate(c));
        lb = new LoadBalancer(c).start();
        waitUntil(() -> lb.pool().eligible().size() == 2, 3000, "both backends UP");
        fake.armed = true;
    }

    void start(Mode mode) throws IOException {
        start(mode, c -> { });
    }

    @AfterEach
    void tearDown() {
        if (lb != null) {
            lb.stop(200);
        }
        if (real != null) {
            real.kill();
        }
        if (fake != null) {
            fake.close();
        }
    }

    int resets() {
        return fake.headResets.get() + fake.acceptResets.get();
    }

    HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + lb.port() + path)).timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    static void waitUntil(BooleanSupplier cond, long ms, String what) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
        fail("timed out waiting for: " + what);
    }

    record Raw(HttpResponseHead head, byte[] body) {
    }

    static Raw readResponse(InputStream in, String method) throws IOException {
        HttpResponseHead h = HttpHeadReader.readResponse(in, 65536, HttpHeadReader.NO_HOOK);
        assertNotNull(h, "expected a response");
        byte[] body = BodyCopier.readFully(in, BodyFraming.forResponse(method, h), 50_000_000);
        return new Raw(h, body);
    }

    static Socket raw(int port) throws IOException {
        Socket s = new Socket("127.0.0.1", port);
        s.setSoTimeout(10_000);
        return s;
    }

    static void write(Socket s, String text) throws IOException {
        s.getOutputStream().write(text.getBytes(StandardCharsets.ISO_8859_1));
        s.getOutputStream().flush();
    }

    void thirtySequentialGetsAll200(Mode mode) throws Exception {
        start(mode);
        for (int i = 0; i < 30; i++) {
            HttpResponse<String> r = get("/api/info");
            assertEquals(200, r.statusCode(), "request " + i + ": " + r.body());
            assertEquals("A", r.headers().firstValue("X-Served-By").orElse("?"));
        }
        assertTrue(resets() >= 10, "fake backend should have reset many requests, got " + resets());
        assertEquals(0, lb.metrics().status5xx.sum());
    }

    // ------------------------------------------------------------------ tests

    @Test
    void resetRightAfterAccept_30SequentialGetsAll200() throws Exception {
        thirtySequentialGetsAll200(Mode.AFTER_ACCEPT);
    }

    @Test
    void resetAfterRequestHead_30SequentialGetsAll200() throws Exception {
        thirtySequentialGetsAll200(Mode.AFTER_HEAD);
    }

    @Test
    void keepAliveConnectionSurvivesResets() throws Exception {
        for (Mode mode : Mode.values()) {
            start(mode);
            try (Socket s = raw(lb.port())) {
                InputStream in = new BufferedInputStream(s.getInputStream());
                for (int i = 0; i < 20; i++) {
                    write(s, "GET /api/info HTTP/1.1\r\nHost: test\r\n\r\n");
                    Raw r = readResponse(in, "GET");
                    assertEquals(200, r.head().status(), mode + " request " + i);
                    assertEquals("keep-alive", r.head().headers().get("Connection"), mode + " request " + i);
                    assertEquals("A", r.head().headers().get("X-Served-By"));
                }
                assertTrue(resets() >= 5, mode + ": fake backend should have reset requests, got " + resets());
                assertEquals(1, lb.metrics().activeConnections.get(), mode + ": LB must keep the client connection open");
            }
            tearDown();
            lb = null;
            real = null;
            fake = null;
        }
    }

    @Test
    void retriesMetricCountsEachResetRetry() throws Exception {
        start(Mode.AFTER_HEAD);
        long before = lb.metrics().retries.sum();
        for (int i = 0; i < 20; i++) {
            assertEquals(200, get("/api/info").statusCode());
        }
        int resets = fake.headResets.get();
        assertTrue(resets >= 5, "fake backend should have reset requests, got " + resets);
        assertEquals(resets, lb.metrics().retries.sum() - before, "one retry per reset GET");
        assertTrue(lb.pool().find("F").orElseThrow().failures().sum() >= resets, "passive failures recorded on F");
    }

    @Test
    void postWithBodyGets502WithoutRetry() throws Exception {
        start(Mode.AFTER_HEAD);
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < 2; i++) { // ROUND_ROBIN: one of the two goes to the fake backend
            try (Socket s = raw(lb.port())) {
                write(s, "POST /echo HTTP/1.1\r\nHost: t\r\nContent-Type: text/plain\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello");
                statuses.add(readResponse(new BufferedInputStream(s.getInputStream()), "POST").head().status());
            }
        }
        statuses.sort(null);
        assertEquals(List.of(200, 502), statuses);
        assertEquals(1, fake.headResets.get());
        assertEquals(0, lb.metrics().retries.sum(), "POST with a body must not be retried");
    }

    @Test
    void retryDisabledGivesGet502() throws Exception {
        start(Mode.AFTER_HEAD, c -> c.retry.retryIdempotentOnEmptyResponse = false);
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            statuses.add(get("/api/info").statusCode());
        }
        statuses.sort(null);
        assertEquals(List.of(200, 200, 502, 502), statuses);
        assertEquals(2, fake.headResets.get());
        assertEquals(0, lb.metrics().retries.sum());
    }
}
