package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;

import ltm.lb.backend.BackendApp;
import ltm.lb.balancer.config.ConfigValidator;
import ltm.lb.balancer.config.LbConfig;
import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendStatus;
import ltm.lb.common.http.BodyCopier;
import ltm.lb.common.http.BodyFraming;
import ltm.lb.common.http.HttpHeadReader;
import ltm.lb.common.http.HttpResponseHead;
import ltm.lb.common.util.Json;

/** Integration tests IT-01 … IT-20 (TESTING.md §3): in-process backends + LB on ephemeral ports. */
class LoadBalancerIT {
    final Map<String, BackendApp> backends = new HashMap<>();
    final Map<String, Integer> ports = new HashMap<>();
    LoadBalancer lb;
    final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build();
    final List<WebSocket> sockets = new ArrayList<>();

    // ------------------------------------------------------------------ harness

    BackendApp startBackend(String id, int port) throws IOException {
        BackendApp b = new BackendApp(new BackendApp.Options(id, "127.0.0.1", port, "#000000", 0, 0, null)).start();
        backends.put(id, b);
        ports.put(id, b.port());
        return b;
    }

    void start(Consumer<LbConfig> customize, String... ids) throws IOException {
        if (ids.length == 0) {
            ids = new String[] {"A", "B", "C"};
        }
        LbConfig c = new LbConfig();
        c.listen.host = "127.0.0.1";
        c.listen.port = 0;
        c.admin.port = 0;
        c.healthCheck.intervalMs = 200;
        c.healthCheck.timeoutMs = 100;
        c.logging.accessLog = false;
        for (String id : ids) {
            startBackend(id, 0);
            c.backends.add(new LbConfig.BackendDef(id, "127.0.0.1", ports.get(id), 1));
        }
        customize.accept(c);
        assertEquals(List.of(), ConfigValidator.validate(c));
        lb = new LoadBalancer(c).start();
        waitUntil(() -> lb.pool().eligible().size() == c.backends.size(), 3000, "all backends UP");
    }

    void start() throws IOException {
        start(c -> { });
    }

    @AfterEach
    void tearDown() {
        for (WebSocket ws : sockets) {
            ws.abort();
        }
        if (lb != null) {
            lb.stop(200);
        }
        backends.values().forEach(BackendApp::kill);
    }

    String url(String path) {
        return "http://127.0.0.1:" + lb.port() + path;
    }

    HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url(path))).timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    static String servedBy(HttpResponse<?> r) {
        return r.headers().firstValue("X-Served-By").orElse("?");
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

    Backend backend(String id) {
        return lb.pool().find(id).orElseThrow();
    }

    /** Raw socket exchange: write bytes, read one response head (+ body). */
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

    // ------------------------------------------------------------------ HTTP

    @Test
    void it01_roundRobin300() throws Exception {
        start();
        Map<String, Integer> count = new HashMap<>();
        for (int i = 0; i < 300; i++) {
            HttpResponse<String> r = get("/api/info");
            assertEquals(200, r.statusCode());
            count.merge(servedBy(r), 1, Integer::sum);
        }
        assertEquals(Map.of("A", 100, "B", 100, "C", 100), count);
    }

    @Test
    void it02_keepAliveSocketBalancedPerRequest() throws Exception {
        start();
        try (Socket s = raw(lb.port())) {
            InputStream in = new BufferedInputStream(s.getInputStream());
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < 3; i++) {
                write(s, "GET /api/info HTTP/1.1\r\nHost: test\r\n\r\n");
                Raw r = readResponse(in, "GET");
                assertEquals(200, r.head().status());
                assertEquals("keep-alive", r.head().headers().get("Connection"));
                seen.add(r.head().headers().get("X-Served-By"));
            }
            assertEquals(Set.of("A", "B", "C"), seen);
        }
    }

    @Test
    void it03_bodiesFramingAndHead() throws Exception {
        start();
        byte[] big = new byte[1024 * 1024];
        new Random(1).nextBytes(big);
        HttpResponse<byte[]> echo = http.send(HttpRequest.newBuilder(URI.create(url("/echo")))
                .header("Content-Type", "application/octet-stream").POST(HttpRequest.BodyPublishers.ofByteArray(big)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, echo.statusCode());
        assertArrayEquals(big, echo.body());
        try (Socket s = raw(lb.port())) {
            InputStream in = new BufferedInputStream(s.getInputStream());
            write(s, "POST /echo HTTP/1.1\r\nHost: t\r\nContent-Type: text/plain\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n");
            Raw r = readResponse(in, "POST");
            assertEquals("hello world", new String(r.body(), StandardCharsets.UTF_8));
            write(s, "GET /api/info?chunked=1 HTTP/1.1\r\nHost: t\r\n\r\n");
            Raw c = readResponse(in, "GET");
            assertEquals("chunked", c.head().headers().get("Transfer-Encoding"));
            assertTrue(new String(c.body(), StandardCharsets.UTF_8).startsWith("{\"id\""));
            write(s, "HEAD /api/info HTTP/1.1\r\nHost: t\r\n\r\n");
            Raw h = readResponse(in, "HEAD");
            assertEquals(200, h.head().status());
            assertEquals(0, h.body().length);
            assertNotNull(h.head().headers().get("Content-Length"));
            write(s, "GET /api/info HTTP/1.1\r\nHost: t\r\n\r\n");
            assertEquals(200, readResponse(in, "GET").head().status(), "connection still reusable");
        }
    }

    @Test
    void it04_forwardingHeaders() throws Exception {
        start();
        try (Socket s = raw(lb.port())) {
            write(s, "GET /api/headers HTTP/1.1\r\nHost: lb.test\r\nX-Forwarded-For: 9.9.9.9\r\nConnection: keep-alive, X-Custom-Hop\r\n"
                    + "X-Custom-Hop: x\r\nKeep-Alive: timeout=5\r\nUpgrade: foo\r\nTE: trailers\r\nX-Normal: y\r\n\r\n");
            Raw r = readResponse(new BufferedInputStream(s.getInputStream()), "GET");
            JsonObject h = Json.parseObject(new String(r.body(), StandardCharsets.UTF_8));
            assertEquals("9.9.9.9, 127.0.0.1", h.get("x-forwarded-for").getAsString());
            assertEquals("http", h.get("x-forwarded-proto").getAsString());
            assertEquals("lb.test", h.get("x-forwarded-host").getAsString());
            assertEquals("lb.test", h.get("host").getAsString());
            assertTrue(h.get("x-request-id").getAsString().matches("[0-9a-f]{8}"));
            assertEquals("close", h.get("connection").getAsString());
            for (String gone : List.of("x-custom-hop", "keep-alive", "upgrade", "te")) {
                assertFalse(h.has(gone), gone + " must be removed");
            }
            assertEquals("y", h.get("x-normal").getAsString());
            assertEquals(h.get("x-request-id").getAsString(), r.head().headers().get("X-Request-Id"));
        }
    }

    @Test
    void it05_it06_failoverWithZeroErrorsThenRecovery() throws Exception {
        start();
        int failures = 0;
        java.util.concurrent.atomic.AtomicLong downAfterMs = new java.util.concurrent.atomic.AtomicLong(-1);
        Thread watcher = null;
        for (int i = 0; i < 2000; i++) {
            if (i == 500) {
                backends.get("B").kill();
                final long stoppedAt = System.nanoTime();
                // Watcher measures from the moment B was stopped, independent of request pacing.
                watcher = Thread.ofPlatform().daemon().start(() -> {
                    long limit = stoppedAt + TimeUnit.SECONDS.toNanos(5);
                    while (System.nanoTime() < limit) {
                        if (backend("B").status() == BackendStatus.DOWN) {
                            downAfterMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stoppedAt));
                            return;
                        }
                        try {
                            Thread.sleep(5);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                });
            }
            HttpResponse<String> r = get("/api/info");
            if (r.statusCode() != 200) {
                failures++;
            }
        }
        assertEquals(0, failures, "no failed GET while B dies");
        assertNotNull(watcher);
        watcher.join(6000);
        // Bound: interval x 2 + timeout (TESTING 3, IT-05) plus 250 ms margin for scheduler/probe-start jitter.
        long bound = 200 * 2 + 100 + 250;
        assertTrue(downAfterMs.get() >= 0 && downAfterMs.get() <= bound,
                "B DOWN after " + downAfterMs.get() + " ms (bound " + bound + ")");
        // IT-06: restart B on the same port
        startBackend("B", ports.get("B"));
        waitUntil(() -> backend("B").status() == BackendStatus.UP, 3000, "B UP again");
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 6; i++) {
            seen.add(servedBy(get("/api/info")));
        }
        assertTrue(seen.contains("B"), "B receives traffic again");
    }

    @Test
    void it07_aliveButUnhealthy() throws Exception {
        start();
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + ports.get("C") + "/admin/health?state=down"))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode());
        waitUntil(() -> backend("C").status() == BackendStatus.DOWN, 2000, "C DOWN");
        for (int i = 0; i < 30; i++) {
            assertNotEquals("C", servedBy(get("/api/info")));
        }
        HttpResponse<String> viaLb = http.send(HttpRequest.newBuilder(URI.create(url("/admin/health?state=up")))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, viaLb.statusCode(), "admin endpoints are refused through the LB");
    }

    @Test
    void it08_allDownGives503() throws Exception {
        start();
        backends.values().forEach(BackendApp::kill);
        waitUntil(() -> lb.pool().eligible().isEmpty(), 3000, "all DOWN");
        HttpResponse<String> r = get("/");
        assertEquals(503, r.statusCode());
        assertEquals("5", r.headers().firstValue("Retry-After").orElse(null));
        assertTrue(r.body().startsWith("503 Service Unavailable: "));
    }

    @Test
    void it09_slowBackendGives504() throws Exception {
        start(c -> c.timeouts.backendReadMs = 500);
        HttpResponse<String> r = get("/slow?ms=1500");
        assertEquals(504, r.statusCode());
    }

    @Test
    void it10_malformedRequests() throws Exception {
        start(c -> c.timeouts.clientHeaderMs = 500);
        try (Socket s = raw(lb.port())) {
            write(s, "this is not http\r\n\r\n");
            assertEquals(400, readResponse(new BufferedInputStream(s.getInputStream()), "GET").head().status());
        }
        try (Socket s = raw(lb.port())) {
            write(s, "GET / HTTP/1.1\r\nHost: t\r\nX-Big: " + "a".repeat(17000) + "\r\n\r\n");
            assertEquals(431, readResponse(new BufferedInputStream(s.getInputStream()), "GET").head().status());
        }
        try (Socket s = raw(lb.port())) {
            write(s, "POST /echo HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\nContent-Length: 5\r\n\r\nhello");
            Raw r = readResponse(new BufferedInputStream(s.getInputStream()), "POST");
            assertEquals(400, r.head().status());
            assertEquals("close", r.head().headers().get("Connection"));
        }
        try (Socket s = raw(lb.port())) {
            write(s, "GET / HTTP/1.1\r\nHost: t\r\n");
            long t0 = System.currentTimeMillis();
            assertEquals(408, readResponse(new BufferedInputStream(s.getInputStream()), "GET").head().status());
            assertTrue(System.currentTimeMillis() - t0 >= 300);
        }
        try (Socket s = raw(lb.port())) {
            write(s, "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n");
            assertEquals(505, readResponse(new BufferedInputStream(s.getInputStream()), "GET").head().status());
        }
        assertEquals(200, get("/api/info").statusCode(), "LB still healthy after hostile input");
    }

    @Test
    void it11_rateLimit() throws Exception {
        start(c -> {
            c.rateLimit.exemptLoopback = false;
            c.rateLimit.capacity = 10;
            c.rateLimit.refillPerSecond = 0.1;
        });
        int ok = 0;
        int limited = 0;
        for (int i = 0; i < 30; i++) {
            HttpResponse<String> r = get("/api/info");
            if (r.statusCode() == 200) {
                ok++;
                assertEquals(0, limited, "the first 10 succeed");
            } else {
                assertEquals(429, r.statusCode());
                assertTrue(r.headers().firstValue("Retry-After").isPresent());
                limited++;
            }
        }
        assertEquals(10, ok);
        assertEquals(20, limited);
        assertEquals(20, lb.metrics().rateLimited.sum());
    }

    // ------------------------------------------------------------------ WebSocket

    static final class Collector implements WebSocket.Listener {
        final BlockingQueue<JsonObject> messages = new LinkedBlockingQueue<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        final StringBuilder buf = new StringBuilder();
        final List<JsonObject> skipped = new ArrayList<>();

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                messages.add(Json.parseObject(buf.toString()));
                buf.setLength(0);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            closed.complete(code);
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            closed.complete(1006);
        }

        /** Next 'event' message with the given kind (other events, e.g. BACKEND_UP, are ignored). */
        JsonObject nextEvent(String kind, long ms) throws InterruptedException {
            long deadline = System.currentTimeMillis() + ms;
            while (true) {
                JsonObject e = next("event", Math.max(1, deadline - System.currentTimeMillis()));
                if (kind.equals(e.get("kind").getAsString())) {
                    return e;
                }
            }
        }

        JsonObject next(String type, long ms) throws InterruptedException {
            // Messages of other types are kept (not dropped) so ack/event arrival order does not matter.
            long deadline = System.currentTimeMillis() + ms;
            while (true) {
                for (java.util.Iterator<JsonObject> it = skipped.iterator(); it.hasNext();) {
                    JsonObject s = it.next();
                    if (s.get("type").getAsString().equals(type)) {
                        it.remove();
                        return s;
                    }
                }
                long left = deadline - System.currentTimeMillis();
                JsonObject o = messages.poll(Math.max(1, left), TimeUnit.MILLISECONDS);
                if (o == null) {
                    fail("no '" + type + "' message within " + ms + " ms");
                }
                skipped.add(o);
            }
        }
    }

    WebSocket ws(String path, Collector c) {
        WebSocket w = http.newWebSocketBuilder().buildAsync(URI.create("ws://127.0.0.1:" + lb.port() + path), c).join();
        sockets.add(w);
        return w;
    }

    WebSocket adminWs(Collector c) {
        WebSocket w = http.newWebSocketBuilder().buildAsync(URI.create("ws://127.0.0.1:" + lb.adminPort() + "/ws/admin"), c).join();
        sockets.add(w);
        return w;
    }

    @Test
    void it12_websocketThroughLb() throws Exception {
        start();
        Collector c = new Collector();
        WebSocket w = ws("/ws/live", c);
        JsonObject welcome = c.next("welcome", 2000);
        assertNotNull(welcome.get("server"));
        c.next("tick", 2500);
        c.next("tick", 2500);
        w.sendText("{\"type\":\"echo\",\"text\":\"hello\"}", true);
        assertEquals("hello", c.next("echo", 2000).get("text").getAsString());
        assertEquals(1, lb.metrics().activeTunnels.get());
    }

    @Test
    void it13_reconnectLandsElsewhere() throws Exception {
        start();
        Collector c = new Collector();
        ws("/ws/live", c);
        String first = c.next("welcome", 2000).get("server").getAsString();
        backends.get(first).kill();
        c.closed.get(3, TimeUnit.SECONDS);
        waitUntil(() -> backend(first).status() == BackendStatus.DOWN, 2000, first + " DOWN");
        Collector c2 = new Collector();
        ws("/ws/live", c2);
        assertNotEquals(first, c2.next("welcome", 2000).get("server").getAsString());
    }

    @Test
    void it14_tunnelsClosedWhenBackendGoesDown() throws Exception {
        start(c -> c.algorithm = "LEAST_CONNECTIONS");
        List<Collector> cs = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Collector c = new Collector();
            ws("/ws/live", c);
            c.next("welcome", 2000);
            cs.add(c);
        }
        waitUntil(() -> backend("C").activeTunnels().get() == 1, 2000, "one tunnel on C");
        backends.get("C").fault().healthy(false);
        waitUntil(() -> backend("C").status() == BackendStatus.DOWN, 2000, "C DOWN");
        waitUntil(() -> cs.stream().filter(c -> c.closed.isDone()).count() == 1, 2000, "C's client closed");
        assertEquals(0, backend("C").activeTunnels().get());
    }

    @Test
    void it15_leastConnectionsSpreadsWebSockets() throws Exception {
        start(c -> c.algorithm = "LEAST_CONNECTIONS");
        Map<String, Integer> per = new HashMap<>();
        for (int i = 0; i < 30; i++) {
            Collector c = new Collector();
            ws("/ws/live", c);
            per.merge(c.next("welcome", 2000).get("server").getAsString(), 1, Integer::sum);
        }
        for (String id : List.of("A", "B", "C")) {
            int n = per.getOrDefault(id, 0);
            assertTrue(n >= 9 && n <= 11, per.toString());
        }
    }

    @Test
    void it16_adminHelloThenSnapshot() throws Exception {
        start();
        Collector c = new Collector();
        long t0 = System.currentTimeMillis();
        adminWs(c);
        JsonObject first = c.messages.poll(1, TimeUnit.SECONDS);
        assertNotNull(first);
        assertEquals("hello", first.get("type").getAsString());
        JsonObject snap = c.next("snapshot", 1000);
        assertTrue(System.currentTimeMillis() - t0 < 1500);
        assertEquals(3, snap.getAsJsonArray("backends").size());
        assertEquals("ROUND_ROBIN", snap.get("algorithm").getAsString());
    }

    @Test
    void it17_adminCommands() throws Exception {
        start();
        Collector c = new Collector();
        WebSocket w = adminWs(c);
        c.next("snapshot", 1000);
        w.sendText("{\"type\":\"command\",\"id\":\"c-1\",\"action\":\"set_algorithm\",\"params\":{\"algorithm\":\"LEAST_CONNECTIONS\"}}", true);
        JsonObject ack = c.next("ack", 1000);
        assertTrue(ack.get("ok").getAsBoolean());
        assertEquals("ALGORITHM_CHANGED", c.nextEvent("ALGORITHM_CHANGED", 1000).get("kind").getAsString());
        waitUntil(() -> {
            try {
                return "LEAST_ACTIVE_REQUESTS".equals(c.next("snapshot", 1500).get("algorithm").getAsString());
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }, 4000, "snapshot reflects algorithm");

        w.sendText("{\"type\":\"command\",\"id\":\"c-2\",\"action\":\"set_weight\",\"params\":{\"backendId\":\"A\",\"weight\":3}}", true);
        assertTrue(c.next("ack", 1000).get("ok").getAsBoolean());
        assertEquals("WEIGHT_CHANGED", c.nextEvent("WEIGHT_CHANGED", 1000).get("kind").getAsString());
        waitUntil(() -> {
            try {
                return 3 == c.next("snapshot", 1500).getAsJsonArray("backends").get(0).getAsJsonObject().get("weight").getAsInt();
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }, 4000, "snapshot reflects weight");

        w.sendText("{\"type\":\"command\",\"id\":\"c-3\",\"action\":\"set_weight\",\"params\":{\"backendId\":\"Z\",\"weight\":3}}", true);
        JsonObject bad = c.next("ack", 1000);
        assertFalse(bad.get("ok").getAsBoolean());
        assertEquals("UNKNOWN_BACKEND", bad.getAsJsonObject("error").get("code").getAsString());
    }

    // ------------------------------------------------------------------ lifecycle & limits

    @Test
    void it18_gracefulShutdown() throws Exception {
        start();
        int port = lb.port();
        CompletableFuture<HttpResponse<String>> slow = http.sendAsync(HttpRequest.newBuilder(URI.create(url("/slow?ms=1000"))).build(),
                HttpResponse.BodyHandlers.ofString());
        waitUntil(() -> lb.metrics().activeRequests.get() == 1, 2000, "slow request in flight");
        Thread stopper = Thread.ofVirtual().start(() -> lb.stop());
        Thread.sleep(100);
        try (Socket s = new Socket("127.0.0.1", port)) {
            fail("new connections must be refused");
        } catch (ConnectException expected) {
            // ok
        }
        HttpResponse<String> r = slow.get(5, TimeUnit.SECONDS);
        assertEquals(200, r.statusCode());
        stopper.join(6000);
    }

    @Test
    void it19_perIpConnectionCap() throws Exception {
        start(c -> {
            c.limits.maxConnectionsPerIp = 5;
            c.rateLimit.exemptLoopback = false;
        });
        List<Socket> open = new ArrayList<>();
        try {
            for (int i = 0; i < 5; i++) {
                open.add(raw(lb.port()));
            }
            waitUntil(() -> lb.metrics().activeConnections.get() == 5, 2000, "5 connections open");
            try (Socket sixth = raw(lb.port())) {
                InputStream in = new BufferedInputStream(sixth.getInputStream());
                Raw r = readResponse(in, "GET");
                assertEquals(429, r.head().status());
                assertEquals("close", r.head().headers().get("Connection"));
                assertEquals(-1, in.read(), "connection closed after 429");
            }
        } finally {
            for (Socket s : open) {
                s.close();
            }
        }
    }

    @Test
    void it20_connectFailureRetried() throws Exception {
        start(c -> {
            c.healthCheck.intervalMs = 10_000;
            c.healthCheck.timeoutMs = 500;
        });
        backends.get("B").kill();
        assertEquals(BackendStatus.UP, backend("B").status());
        for (int i = 0; i < 10; i++) {
            HttpResponse<String> r = get("/api/info");
            assertEquals(200, r.statusCode());
            assertNotEquals("B", servedBy(r));
        }
        assertTrue(lb.metrics().retries.sum() > 0);
        waitUntil(() -> backend("B").status() == BackendStatus.DOWN, 3000, "passive failures trigger probes that mark B DOWN");
    }

    // ------------------------------------------------------------------ extra robustness

    @Test
    void expectContinueAndBigUpload() throws Exception {
        start();
        try (Socket s = raw(lb.port())) {
            InputStream in = new BufferedInputStream(s.getInputStream());
            write(s, "POST /echo HTTP/1.1\r\nHost: t\r\nContent-Length: 5\r\nExpect: 100-continue\r\n\r\n");
            HttpResponseHead cont = HttpHeadReader.readResponse(in, 65536, HttpHeadReader.NO_HOOK);
            assertEquals(100, cont.status());
            write(s, "hello");
            assertEquals("hello", new String(readResponse(in, "POST").body(), StandardCharsets.UTF_8));
        }
        try (Socket s = raw(lb.port())) {
            write(s, "POST /echo HTTP/1.1\r\nHost: t\r\nContent-Length: 999999999999\r\n\r\n");
            assertEquals(413, readResponse(new BufferedInputStream(s.getInputStream()), "POST").head().status());
        }
    }

    @Test
    void clientAbortDoesNotLeakCounters() throws Exception {
        start();
        for (int i = 0; i < 5; i++) {
            Socket s = raw(lb.port());
            write(s, "GET /slow?ms=300 HTTP/1.1\r\nHost: t\r\n\r\n");
            s.close();
        }
        waitUntil(() -> lb.metrics().activeRequests.get() == 0 && lb.metrics().activeConnections.get() == 0, 3000, "counters back to 0");
        for (String id : List.of("A", "B", "C")) {
            assertEquals(0, backend(id).activeRequests().get());
        }
    }
}
