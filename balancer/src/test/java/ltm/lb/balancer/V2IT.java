package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import ltm.lb.backend.BackendApp;
import ltm.lb.balancer.config.ConfigValidator;
import ltm.lb.balancer.config.LbConfig;
import ltm.lb.common.util.Json;

/** Version 2 integration tests (TESTING section 6.2). In-process harness modelled on {@link Ext2IT}. */
class V2IT {
    final Map<String, BackendApp> backends = new HashMap<>();
    LoadBalancer lb;
    final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build();
    final List<WebSocket> sockets = new ArrayList<>();
    private int cmdSeq;

    // ------------------------------------------------------------------ harness

    @BeforeEach
    void setUp() throws IOException {
        for (String id : List.of("A", "B", "C")) {
            backends.put(id, new BackendApp(new BackendApp.Options(id, "127.0.0.1", 0, "#000000", 0, 64, null)).start());
        }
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

    /** Default LB config (ROUND_ROBIN) over the in-process backends A, B, C. */
    LbConfig baseConfig() {
        LbConfig c = new LbConfig();
        c.listen.host = "127.0.0.1";
        c.listen.port = 0;
        c.admin.port = 0;
        c.healthCheck.intervalMs = 200;
        c.healthCheck.timeoutMs = 100;
        c.logging.accessLog = false;
        for (String id : List.of("A", "B", "C")) {
            c.backends.add(new LbConfig.BackendDef(id, "127.0.0.1", backends.get(id).port(), 1));
        }
        return c;
    }

    void startLb(LbConfig c) throws IOException {
        assertEquals(List.of(), ConfigValidator.validate(c));
        lb = new LoadBalancer(c).start();
        waitUntil(() -> lb.pool().eligible().size() == 3, 3000, "3 backends UP");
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

        /** Next message of the given type; messages of other types are kept for later calls. */
        JsonObject next(String type, long ms) throws InterruptedException {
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

        JsonObject nextEvent(String kind, long ms) throws InterruptedException {
            long deadline = System.currentTimeMillis() + ms;
            while (true) {
                JsonObject e = next("event", Math.max(1, deadline - System.currentTimeMillis()));
                if (kind.equals(e.get("kind").getAsString())) {
                    return e;
                }
            }
        }
    }

    /** Opens the admin socket; returns it after consuming the first snapshot (hello is left in the collector for the caller). */
    WebSocket adminWs(Collector c) {
        WebSocket w = http.newWebSocketBuilder()
                .buildAsync(URI.create("ws://127.0.0.1:" + lb.adminPort() + "/ws/admin"), c).join();
        sockets.add(w);
        return w;
    }

    /** Sends a command and returns its ack (asserting the id matches). */
    JsonObject command(WebSocket w, Collector c, String action, String paramsJson) throws InterruptedException {
        String id = "v-" + (++cmdSeq);
        w.sendText("{\"type\":\"command\",\"id\":\"" + id + "\",\"action\":\"" + action + "\",\"params\":" + paramsJson + "}", true);
        JsonObject ack = c.next("ack", 2000);
        assertEquals(id, ack.get("id").getAsString());
        return ack;
    }

    // ------------------------------------------------------------------ scenarios

    /** Minimal HTTP backend that answers 200 to everything (or 404 to /metrics) and counts requests per path. */
    static final class CountingBackend implements AutoCloseable {
        final java.net.ServerSocket server;
        final Map<String, java.util.concurrent.atomic.AtomicInteger> hits = new java.util.concurrent.ConcurrentHashMap<>();
        /** When true, {@code /metrics} answers 404 (a backend without the v2 metrics endpoint). */
        final boolean noMetrics;

        CountingBackend() throws IOException {
            this(false);
        }

        CountingBackend(boolean noMetrics) throws IOException {
            this.noMetrics = noMetrics;
            server = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
            Thread t = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        java.net.Socket s = server.accept();
                        Thread.ofVirtual().start(() -> serve(s));
                    } catch (IOException e) {
                        return;
                    }
                }
            }, "counting-backend");
            t.setDaemon(true);
            t.start();
        }

        private void serve(java.net.Socket s) {
            try (s) {
                s.setSoTimeout(2000);
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(),
                        java.nio.charset.StandardCharsets.ISO_8859_1));
                String line = r.readLine();
                if (line == null) {
                    return;
                }
                String path = line.split(" ")[1];
                hits.computeIfAbsent(path, k -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
                boolean notFound = noMetrics && path.equals("/metrics");
                String body = notFound ? "{\"error\":\"not found\"}"
                        : path.equals("/metrics") ? "{\"cpu\":0.1,\"mem\":0.2,\"capacity\":8,\"inFlight\":0}" : "{\"status\":\"ok\"}";
                byte[] b = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                s.getOutputStream().write(("HTTP/1.1 " + (notFound ? "404 Not Found" : "200 OK") + "\r\nContent-Type: application/json\r\nContent-Length: " + b.length
                        + "\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                s.getOutputStream().write(b);
                s.getOutputStream().flush();
            } catch (IOException e) {
                // ignore
            }
        }

        int hits(String path) {
            java.util.concurrent.atomic.AtomicInteger n = hits.get(path);
            return n == null ? 0 : n.get();
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }

    LbConfig singleFakeConfig(CountingBackend fake) {
        LbConfig c = baseConfig();
        c.backends.clear();
        c.backends.add(new LbConfig.BackendDef("F", "127.0.0.1", fake.server.getLocalPort(), 1));
        return c;
    }

    JsonObject adminSnapshot() throws Exception {
        java.net.http.HttpResponse<String> r = http.send(java.net.http.HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + lb.adminPort() + "/api/snapshot")).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode());
        return Json.parseObject(r.body());
    }

    /** IT-26: real BackendApps expose /metrics; the LB polls them and puts the values in the snapshot, also under load. */
    @Test
    void it26_metricsInSnapshotAndFreshUnderLoad() throws Exception {
        LbConfig cfg = baseConfig();
        startLb(cfg);
        Collector c = new Collector();
        adminWs(c);
        assertTrue(c.next("hello", 2000).getAsJsonObject("features").get("metrics").getAsBoolean());

        // AC: within 3 s of startup every backend has cpu, mem, capacity and ageMs
        waitUntil(() -> {
            try {
                JsonObject snap = adminSnapshot();
                for (JsonElement e : snap.getAsJsonArray("backends")) {
                    JsonObject m = e.getAsJsonObject().getAsJsonObject("metrics");
                    for (String k : List.of("cpu", "mem", "capacity", "ageMs")) {
                        if (m == null || m.get(k) == null || m.get(k).isJsonNull()) {
                            return false;
                        }
                    }
                }
                return snap.getAsJsonArray("backends").size() == 3;
            } catch (Exception ex) {
                return false;
            }
        }, 3000, "metrics.cpu/mem/capacity/ageMs non-null for all backends");
        JsonObject first = adminSnapshot().getAsJsonArray("backends").get(0).getAsJsonObject().getAsJsonObject("metrics");
        assertTrue(first.get("supported").getAsBoolean());
        assertEquals(64, first.get("capacity").getAsInt());
        assertTrue(first.has("inFlight"));

        // 16 concurrent clients for 5 s; every sample of every backend must be at most 2 s old
        java.util.concurrent.atomic.AtomicBoolean run = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicInteger ok = new java.util.concurrent.atomic.AtomicInteger();
        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            Thread w = Thread.ofVirtual().start(() -> {
                while (run.get()) {
                    try {
                        java.net.http.HttpResponse<String> r = http.send(java.net.http.HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + lb.port() + "/")).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                        if (r.statusCode() == 200) {
                            ok.incrementAndGet();
                        }
                    } catch (Exception e) {
                        // counted by the assertion on ok below
                    }
                }
            });
            workers.add(w);
        }
        long end = System.currentTimeMillis() + 5000;
        long maxAge = 0;
        while (System.currentTimeMillis() < end) {
            Thread.sleep(250);
            for (JsonElement e : adminSnapshot().getAsJsonArray("backends")) {
                JsonObject m = e.getAsJsonObject().getAsJsonObject("metrics");
                assertFalse(m.get("ageMs").isJsonNull(), "ageMs null under load: " + m);
                maxAge = Math.max(maxAge, m.get("ageMs").getAsLong());
            }
        }
        run.set(false);
        for (Thread w : workers) {
            w.join(3000);
        }
        assertTrue(ok.get() > 100, "requests served under load: " + ok.get());
        assertTrue(maxAge <= 2000, "max metrics.ageMs under load: " + maxAge);
    }

    /** metrics.enabled false: no /metrics request ever reaches the backend and hello.features.metrics is false. */
    @Test
    void metricsDisabledSendsNoMetricsRequests() throws Exception {
        try (CountingBackend fake = new CountingBackend()) {
            LbConfig cfg = singleFakeConfig(fake);
            cfg.metrics.enabled = false;
            cfg.metrics.intervalMs = 200;
            cfg.metrics.timeoutMs = 100;
            assertEquals(List.of(), ConfigValidator.validate(cfg));
            lb = new LoadBalancer(cfg).start();
            waitUntil(() -> lb.pool().eligible().size() == 1, 3000, "backend UP");

            Collector c = new Collector();
            adminWs(c);
            assertFalse(c.next("hello", 2000).getAsJsonObject("features").get("metrics").getAsBoolean());

            Thread.sleep(1500);
            assertTrue(fake.hits("/health") > 0, "health checks still run");
            assertEquals(0, fake.hits("/metrics"), "no /metrics request while metrics.enabled=false");
            JsonObject m = adminSnapshot().getAsJsonArray("backends").get(0).getAsJsonObject().getAsJsonObject("metrics");
            assertTrue(m.get("ageMs").isJsonNull(), m.toString());
            assertTrue(m.get("cpu").isJsonNull(), m.toString());
        }
    }

    /** After LoadBalancer.stop() no further /metrics requests reach the backend. */
    @Test
    void noMetricsRequestsAfterStop() throws Exception {
        try (CountingBackend fake = new CountingBackend()) {
            LbConfig cfg = singleFakeConfig(fake);
            cfg.metrics.intervalMs = 200;
            cfg.metrics.timeoutMs = 100;
            lb = new LoadBalancer(cfg).start();
            waitUntil(() -> fake.hits("/metrics") >= 3, 3000, "metrics polled repeatedly");
            lb.stop(200);
            int after = fake.hits("/metrics");
            Thread.sleep(1000);
            assertEquals(after, fake.hits("/metrics"), "/metrics requests after stop");
        }
    }

    /** IT-25: config and command with LEAST_CONNECTIONS are accepted; everything reported uses LEAST_ACTIVE_REQUESTS. */
    @Test
    void it25_leastConnectionsAliasAcceptedAndReportedAsLeastActiveRequests() throws Exception {
        LbConfig cfg = baseConfig();
        cfg.algorithm = "LEAST_CONNECTIONS";
        assertEquals(List.of(), ConfigValidator.validate(cfg), "alias passes validation");
        startLb(cfg);
        assertEquals("LEAST_ACTIVE_REQUESTS", lb.pool().strategy().name());

        Collector c = new Collector();
        WebSocket admin = adminWs(c);

        JsonObject hello = c.next("hello", 2000);
        List<String> algorithms = new ArrayList<>();
        for (JsonElement e : hello.getAsJsonArray("algorithms")) {
            algorithms.add(e.getAsString());
        }
        assertTrue(algorithms.contains("LEAST_ACTIVE_REQUESTS"), "hello.algorithms: " + algorithms);
        assertFalse(algorithms.contains("LEAST_CONNECTIONS"), "hello.algorithms: " + algorithms);
        assertEquals("LEAST_ACTIVE_REQUESTS", hello.get("defaultAlgorithm").getAsString(), "alias in config -> canonical default");

        // snapshot of a config that used the alias
        assertEquals("LEAST_ACTIVE_REQUESTS", c.next("snapshot", 3000).get("algorithm").getAsString());

        // switch away, then back using the alias through the command
        JsonObject ack = command(admin, c, "set_algorithm", "{\"algorithm\":\"ROUND_ROBIN\"}");
        assertTrue(ack.get("ok").getAsBoolean(), ack.toString());
        assertEquals("ROUND_ROBIN", ack.getAsJsonObject("result").get("algorithm").getAsString());
        c.nextEvent("ALGORITHM_CHANGED", 2000);

        ack = command(admin, c, "set_algorithm", "{\"algorithm\":\"LEAST_CONNECTIONS\"}");
        assertTrue(ack.get("ok").getAsBoolean(), ack.toString());
        assertEquals("LEAST_ACTIVE_REQUESTS", ack.getAsJsonObject("result").get("algorithm").getAsString());

        JsonObject ev = c.nextEvent("ALGORITHM_CHANGED", 2000);
        assertEquals("LEAST_ACTIVE_REQUESTS", ev.getAsJsonObject("data").get("to").getAsString());
        assertEquals("ROUND_ROBIN", ev.getAsJsonObject("data").get("from").getAsString());

        waitUntil(() -> {
            try {
                return "LEAST_ACTIVE_REQUESTS".equals(c.next("snapshot", 3000).get("algorithm").getAsString());
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }, 6000, "snapshot.algorithm = LEAST_ACTIVE_REQUESTS");
        assertEquals("LEAST_ACTIVE_REQUESTS", lb.pool().strategy().name());

        // the canonical name is accepted as well, and an unknown name is still rejected
        ack = command(admin, c, "set_algorithm", "{\"algorithm\":\"LEAST_ACTIVE_REQUESTS\"}");
        assertTrue(ack.get("ok").getAsBoolean(), ack.toString());
        ack = command(admin, c, "set_algorithm", "{\"algorithm\":\"NOPE\"}");
        assertFalse(ack.get("ok").getAsBoolean(), ack.toString());
    }

    static List<String> algorithmsOf(JsonObject hello) {
        List<String> l = new ArrayList<>();
        for (JsonElement e : hello.getAsJsonArray("algorithms")) {
            l.add(e.getAsString());
        }
        return l;
    }

    int get(String path) throws Exception {
        return http.send(java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + lb.port() + path)).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    /** Every backend has score {C, M, A, R, S, stale} with S in [0, 1]. */
    static void assertScores(JsonObject snap) {
        assertTrue(snap.getAsJsonArray("backends").size() > 0);
        for (JsonElement e : snap.getAsJsonArray("backends")) {
            JsonObject b = e.getAsJsonObject();
            JsonObject sc = b.getAsJsonObject("score");
            assertTrue(sc != null, "score missing: " + b);
            for (String k : List.of("C", "M", "A", "R", "S", "stale")) {
                assertTrue(sc.has(k), "score." + k + " missing: " + sc);
            }
            assertTrue(sc.get("stale").isJsonArray(), sc.toString());
            double s = sc.get("S").getAsDouble();
            assertTrue(s >= 0 && s <= 1, "S out of [0,1]: " + sc);
        }
    }

    /** IT-23: set_scoring_weights / set_scoring_selection ack, emit SCORING_CHANGED, and the next snapshot reflects them. */
    @Test
    void it23_scoringCommandsAckEventAndSnapshot() throws Exception {
        startLb(baseConfig());
        Collector c = new Collector();
        WebSocket admin = adminWs(c);
        JsonObject hello = c.next("hello", 2000);
        assertTrue(hello.getAsJsonObject("features").get("scoring").getAsBoolean());
        assertTrue(algorithmsOf(hello).contains("DYNAMIC_WEIGHTED_SCORING"), hello.toString());

        JsonObject ack = command(admin, c, "set_scoring_weights", "{\"cpu\":2,\"mem\":1,\"load\":2,\"latency\":1}");
        assertTrue(ack.get("ok").getAsBoolean(), ack.toString());
        JsonObject r = ack.getAsJsonObject("result");
        assertEquals(0.333, r.get("cpu").getAsDouble(), 1e-9);
        assertEquals(0.167, r.get("mem").getAsDouble(), 1e-9);
        assertEquals(0.333, r.get("load").getAsDouble(), 1e-9);
        assertEquals(0.167, r.get("latency").getAsDouble(), 1e-9);
        JsonObject ev = c.nextEvent("SCORING_CHANGED", 2000);
        assertEquals("INFO", ev.get("level").getAsString());
        assertEquals(r, ev.getAsJsonObject("data").getAsJsonObject("weights"));
        assertEquals("P2C", ev.getAsJsonObject("data").get("selection").getAsString());

        ack = command(admin, c, "set_scoring_selection", "{\"selection\":\"BEST\"}");
        assertTrue(ack.get("ok").getAsBoolean(), ack.toString());
        ev = c.nextEvent("SCORING_CHANGED", 2000);
        assertEquals("BEST", ev.getAsJsonObject("data").get("selection").getAsString());
        assertEquals(r, ev.getAsJsonObject("data").getAsJsonObject("weights"));

        ack = command(admin, c, "set_scoring_weights", "{\"cpu\":1,\"mem\":1}");
        assertEquals("BAD_REQUEST", ack.getAsJsonObject("error").get("code").getAsString());
        ack = command(admin, c, "set_scoring_selection", "{\"selection\":\"NOPE\"}");
        assertEquals("INVALID_VALUE", ack.getAsJsonObject("error").get("code").getAsString());

        // next snapshot pushed after the commands
        c.messages.clear();
        c.skipped.clear();
        JsonObject snap = c.next("snapshot", 3000);
        JsonObject sc = snap.getAsJsonObject("scoring");
        assertEquals(r, sc.getAsJsonObject("weights"));
        assertEquals(1.0 / 3, sc.getAsJsonObject("exactWeights").get("cpu").getAsDouble(), 1e-12);
        assertEquals("BEST", sc.get("selection").getAsString());
        assertEquals(200.0, sc.get("latencyRefMs").getAsDouble(), 1e-9);
        assertEquals(8.0, sc.get("defaultCapacity").getAsDouble(), 1e-9);
        assertEquals(0.9, sc.get("memGuard").getAsDouble(), 1e-9);
        assertEquals("ROUND_ROBIN", snap.get("algorithm").getAsString());
        assertScores(snap);
    }

    /** DWS from the config file: LB starts, requests succeed, scores are present. */
    @Test
    void dwsFromConfigServesRequests() throws Exception {
        LbConfig cfg = baseConfig();
        cfg.algorithm = "DYNAMIC_WEIGHTED_SCORING";
        startLb(cfg);
        assertEquals("DYNAMIC_WEIGHTED_SCORING", lb.pool().strategy().name());
        assertTrue(((ltm.lb.balancer.strategy.DynamicWeightedScoring) lb.pool().strategy()).settings() == lb.scoring());
        for (int i = 0; i < 10; i++) {
            assertEquals(200, get("/"));
        }
        JsonObject snap = adminSnapshot();
        assertEquals("DYNAMIC_WEIGHTED_SCORING", snap.get("algorithm").getAsString());
        assertScores(snap);
    }

    /** set_algorithm DYNAMIC_WEIGHTED_SCORING at runtime, then requests through the LB answer 200. */
    @Test
    void setAlgorithmDwsThenRequestsSucceed() throws Exception {
        startLb(baseConfig());
        Collector c = new Collector();
        WebSocket admin = adminWs(c);
        c.next("hello", 2000);
        JsonObject ack = command(admin, c, "set_algorithm", "{\"algorithm\":\"DYNAMIC_WEIGHTED_SCORING\"}");
        assertTrue(ack.get("ok").getAsBoolean(), ack.toString());
        assertEquals("DYNAMIC_WEIGHTED_SCORING", lb.pool().strategy().name());
        for (int i = 0; i < 10; i++) {
            assertEquals(200, get("/"));
        }
        command(admin, c, "set_scoring_selection", "{\"selection\":\"BEST\"}");
        assertEquals("BEST", lb.scoring().get().selection().name());
        for (int i = 0; i < 5; i++) {
            assertEquals(200, get("/"));
        }
    }

    /** Result of one load phase: requests per X-Served-By and the number of failed requests. */
    record LoadResult(Map<String, Integer> servedBy, int errors, int total) {
        double share(String id) {
            return total == 0 ? 0 : servedBy.getOrDefault(id, 0) / (double) total;
        }
    }

    /** Sends {@code requests} GETs of {@code path} through the LB with {@code concurrency} workers. */
    LoadResult load(String path, int requests, int concurrency) throws InterruptedException {
        java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger errors = new java.util.concurrent.atomic.AtomicInteger();
        Map<String, java.util.concurrent.atomic.AtomicInteger> served = new java.util.concurrent.ConcurrentHashMap<>();
        URI uri = URI.create("http://127.0.0.1:" + lb.port() + path);
        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < concurrency; i++) {
            workers.add(Thread.ofVirtual().start(() -> {
                while (next.getAndIncrement() < requests) {
                    try {
                        java.net.http.HttpResponse<String> r = http.send(java.net.http.HttpRequest.newBuilder(uri)
                                .timeout(Duration.ofSeconds(10)).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                        if (r.statusCode() != 200) {
                            errors.incrementAndGet();
                        }
                        String by = r.headers().firstValue("X-Served-By").orElse("?");
                        served.computeIfAbsent(by, k -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
                    } catch (Exception e) {
                        errors.incrementAndGet();
                    }
                }
            }));
        }
        for (Thread w : workers) {
            w.join(120_000);
        }
        Map<String, Integer> counts = new java.util.TreeMap<>();
        served.forEach((k, v) -> counts.put(k, v.get()));
        return new LoadResult(counts, errors.get(), requests);
    }

    /**
     * IT-21: heterogeneous backends (C slow, half the permits). DWS must send C clearly less traffic than RR
     * (share C under DWS &lt; share C under RR - 0.08) without any failed request.
     */
    @Test
    void it21_dwsShiftsTrafficAwayFromWeakBackend() throws Exception {
        backends.values().forEach(BackendApp::kill);
        backends.clear();
        backends.put("A", new BackendApp(new BackendApp.Options("A", "127.0.0.1", 0, "#000000", 20, 8, 2, null)).start());
        backends.put("B", new BackendApp(new BackendApp.Options("B", "127.0.0.1", 0, "#000000", 20, 8, 2, null)).start());
        backends.put("C", new BackendApp(new BackendApp.Options("C", "127.0.0.1", 0, "#000000", 20, 4, 15, null)).start());

        LbConfig cfg = baseConfig();
        cfg.healthCheck.intervalMs = 1000; // CPU-heavy phase must not make a backend flap DOWN
        cfg.healthCheck.timeoutMs = 800;
        startLb(cfg);
        Collector c = new Collector();
        WebSocket admin = adminWs(c);
        c.next("hello", 2000);
        assertEquals("ROUND_ROBIN", lb.pool().strategy().name());

        LoadResult rr = load("/api/info", 1500, 12);

        // metrics (cpu, mem, capacity) must be known for every backend before the DWS phase
        waitUntil(() -> {
            try {
                for (JsonElement e : adminSnapshot().getAsJsonArray("backends")) {
                    JsonObject m = e.getAsJsonObject().getAsJsonObject("metrics");
                    for (String k : List.of("cpu", "mem", "capacity")) {
                        if (m.get(k) == null || m.get(k).isJsonNull()) {
                            return false;
                        }
                    }
                }
                return true;
            } catch (Exception ex) {
                return false;
            }
        }, 5000, "metrics.cpu/mem/capacity for all backends");

        JsonObject ack = command(admin, c, "set_algorithm", "{\"algorithm\":\"DYNAMIC_WEIGHTED_SCORING\"}");
        assertTrue(ack.get("ok").getAsBoolean(), ack.toString());
        assertEquals("DYNAMIC_WEIGHTED_SCORING", lb.pool().strategy().name());

        LoadResult dws = load("/api/info", 1500, 12);

        String msg = String.format("IT-21 share C: RR=%.3f %s, DWS=%.3f %s", rr.share("C"), rr.servedBy(), dws.share("C"),
                dws.servedBy());
        System.out.println(msg);
        assertEquals(0, rr.errors(), "RR errors; " + msg);
        assertEquals(0, dws.errors(), "DWS errors; " + msg);
        assertTrue(dws.share("C") < rr.share("C") - 0.08, msg);
    }

    /**
     * IT-22: backends without /metrics (404) under DWS. Requests still succeed; the snapshot reports
     * metrics.supported = false and score.stale contains C and M for every backend.
     */
    @Test
    void it22_dwsWithBackendsWithoutMetrics() throws Exception {
        try (CountingBackend fa = new CountingBackend(true); CountingBackend fb = new CountingBackend(true);
                CountingBackend fc = new CountingBackend(true)) {
            LbConfig cfg = baseConfig();
            cfg.backends.clear();
            cfg.backends.add(new LbConfig.BackendDef("A", "127.0.0.1", fa.server.getLocalPort(), 1));
            cfg.backends.add(new LbConfig.BackendDef("B", "127.0.0.1", fb.server.getLocalPort(), 1));
            cfg.backends.add(new LbConfig.BackendDef("C", "127.0.0.1", fc.server.getLocalPort(), 1));
            cfg.algorithm = "DYNAMIC_WEIGHTED_SCORING";
            cfg.metrics.intervalMs = 200;
            cfg.metrics.timeoutMs = 100;
            startLb(cfg);
            assertEquals("DYNAMIC_WEIGHTED_SCORING", lb.pool().strategy().name());

            waitUntil(() -> {
                try {
                    for (JsonElement e : adminSnapshot().getAsJsonArray("backends")) {
                        if (e.getAsJsonObject().getAsJsonObject("metrics").get("supported").getAsBoolean()) {
                            return false;
                        }
                    }
                    return true;
                } catch (Exception ex) {
                    return false;
                }
            }, 3000, "metrics.supported = false for all backends");

            LoadResult r = load("/api/info", 120, 4);
            assertEquals(0, r.errors(), "errors under DWS without /metrics: " + r);

            JsonObject snap = adminSnapshot();
            assertEquals("DYNAMIC_WEIGHTED_SCORING", snap.get("algorithm").getAsString());
            assertScores(snap);
            assertEquals(3, snap.getAsJsonArray("backends").size());
            for (JsonElement e : snap.getAsJsonArray("backends")) {
                JsonObject b = e.getAsJsonObject();
                JsonObject m = b.getAsJsonObject("metrics");
                assertFalse(m.get("supported").getAsBoolean(), b.toString());
                assertTrue(m.get("cpu").isJsonNull() && m.get("mem").isJsonNull(), b.toString());
                List<String> stale = new ArrayList<>();
                b.getAsJsonObject("score").getAsJsonArray("stale").forEach(x -> stale.add(x.getAsString()));
                assertTrue(stale.contains("C") && stale.contains("M"), "score.stale: " + b);
            }
            // every backend took business traffic; the 404 back-off keeps /metrics polls to one per backend
            int total = 0;
            for (CountingBackend f : List.of(fa, fb, fc)) {
                assertTrue(f.hits("/api/info") > 0, "business hits " + f.hits);
                assertEquals(1, f.hits("/metrics"), "/metrics polls within the 30 s back-off: " + f.hits);
                total += f.hits("/api/info");
            }
            assertEquals(120, total);
        }
    }

    // ------------------------------------------------------------------ experiments (FR-47) and hello v2 (FR-50)

    static final String RESULT_JSON = "{\"scenario\":\"S2\",\"label\":\"main\",\"algorithm\":\"DYNAMIC_WEIGHTED_SCORING\",\"repeat\":%d,"
            + "\"selection\":\"P2C\",\"weights\":{\"cpu\":0.35,\"mem\":0.15,\"load\":0.30,\"latency\":0.20},"
            + "\"requests\":3000,\"concurrency\":16,\"durationS\":9.8,\"throughput\":306.1,\"p50\":41.2,\"p95\":%s,\"p99\":131.5,"
            + "\"errors\":0,\"share\":{\"A\":0.41,\"B\":0.40,\"C\":0.19}}";

    static String result(int repeat, String p95) {
        return String.format(java.util.Locale.ROOT, RESULT_JSON, repeat, p95);
    }

    /** IT-24: experiment_result x2 then clear_experiments -> experiments with 1, 2, then 0 results; events emitted. */
    @Test
    void it24_experimentResultsStoredBroadcastAndCleared() throws Exception {
        startLb(baseConfig());
        Collector c = new Collector();
        WebSocket admin = adminWs(c);
        c.next("hello", 2000);
        assertEquals(0, c.next("experiments", 2000).getAsJsonArray("results").size(), "initial list is empty");

        JsonObject ack = command(admin, c, "experiment_result", result(1, "88.0"));
        assertTrue(ack.get("ok").getAsBoolean(), ack.toString());
        com.google.gson.JsonArray l1 = c.next("experiments", 2000).getAsJsonArray("results");
        assertEquals(1, l1.size());
        JsonObject r1 = l1.get(0).getAsJsonObject();
        assertTrue(r1.has("ts") && !r1.get("ts").getAsString().isEmpty(), "LB adds ts: " + r1);
        java.time.OffsetDateTime.parse(r1.get("ts").getAsString()); // ISO-8601 with offset
        assertEquals(ack.getAsJsonObject("result").get("ts").getAsString(), r1.get("ts").getAsString());
        assertEquals("S2", r1.get("scenario").getAsString());
        assertEquals("main", r1.get("label").getAsString());
        assertEquals("DYNAMIC_WEIGHTED_SCORING", r1.get("algorithm").getAsString());
        assertEquals(1, r1.get("repeat").getAsInt());
        assertEquals("P2C", r1.get("selection").getAsString());
        assertEquals(0.35, r1.getAsJsonObject("weights").get("cpu").getAsDouble(), 1e-9);
        assertEquals(3000, r1.get("requests").getAsInt());
        assertEquals(16, r1.get("concurrency").getAsInt());
        assertEquals(9.8, r1.get("durationS").getAsDouble(), 1e-9);
        assertEquals(306.1, r1.get("throughput").getAsDouble(), 1e-9);
        assertEquals(88.0, r1.get("p95").getAsDouble(), 1e-9);
        assertEquals(0, r1.get("errors").getAsInt());
        assertEquals(0.19, r1.getAsJsonObject("share").get("C").getAsDouble(), 1e-9);
        JsonObject ev = c.nextEvent("EXPERIMENT_RECORDED", 2000);
        assertEquals("INFO", ev.get("level").getAsString());
        JsonObject d = ev.getAsJsonObject("data");
        assertEquals(List.of("scenario", "label", "algorithm", "repeat", "p95"), new ArrayList<>(d.keySet()));
        assertEquals("S2", d.get("scenario").getAsString());
        assertEquals(1, d.get("repeat").getAsInt());
        assertEquals(88.0, d.get("p95").getAsDouble(), 1e-9);

        // a non-DWS result: selection and weights null
        String rr = result(2, "70.5").replace("\"DYNAMIC_WEIGHTED_SCORING\"", "\"ROUND_ROBIN\"")
                .replace("\"selection\":\"P2C\"", "\"selection\":null")
                .replace("\"weights\":{\"cpu\":0.35,\"mem\":0.15,\"load\":0.30,\"latency\":0.20}", "\"weights\":null");
        ack = command(admin, c, "experiment_result", rr);
        assertTrue(ack.get("ok").getAsBoolean(), ack.toString());
        com.google.gson.JsonArray l2 = c.next("experiments", 2000).getAsJsonArray("results");
        assertEquals(2, l2.size());
        assertEquals(1, l2.get(0).getAsJsonObject().get("repeat").getAsInt(), "oldest first");
        JsonObject r2 = l2.get(1).getAsJsonObject();
        assertEquals("ROUND_ROBIN", r2.get("algorithm").getAsString());
        assertTrue(r2.get("selection").isJsonNull() && r2.get("weights").isJsonNull(), r2.toString());
        assertEquals(2, c.nextEvent("EXPERIMENT_RECORDED", 2000).getAsJsonObject("data").get("repeat").getAsInt());
        assertEquals(2, lb.experiments().size());

        ack = command(admin, c, "clear_experiments", "{}");
        assertTrue(ack.get("ok").getAsBoolean(), ack.toString());
        assertEquals(0, c.next("experiments", 2000).getAsJsonArray("results").size());
        ev = c.nextEvent("EXPERIMENTS_CLEARED", 2000);
        assertEquals("INFO", ev.get("level").getAsString());
        assertEquals(0, ev.getAsJsonObject("data").size());
        assertEquals(0, lb.experiments().size());
    }

    /** experiment_result validation: missing field -> BAD_REQUEST, wrong type or negative -> INVALID_VALUE; nothing stored. */
    @Test
    void experimentResultValidation() throws Exception {
        startLb(baseConfig());
        Collector c = new Collector();
        WebSocket admin = adminWs(c);
        c.next("hello", 2000);

        String noP95 = result(1, "88.0").replace("\"p95\":88.0,", "");
        assertEquals("BAD_REQUEST", command(admin, c, "experiment_result", noP95).getAsJsonObject("error").get("code").getAsString());
        assertEquals("BAD_REQUEST", command(admin, c, "experiment_result", result(1, "null"))
                .getAsJsonObject("error").get("code").getAsString());
        assertEquals("BAD_REQUEST", command(admin, c, "experiment_result", "{}").getAsJsonObject("error").get("code").getAsString());
        assertEquals("BAD_REQUEST", command(admin, c, "experiment_result", result(1, "1").replace(",\"share\":{\"A\":0.41,\"B\":0.40,\"C\":0.19}", ""))
                .getAsJsonObject("error").get("code").getAsString());
        assertEquals("INVALID_VALUE", command(admin, c, "experiment_result", result(1, "-1.5"))
                .getAsJsonObject("error").get("code").getAsString());
        assertEquals("INVALID_VALUE", command(admin, c, "experiment_result", result(1, "\"fast\""))
                .getAsJsonObject("error").get("code").getAsString());
        assertEquals("INVALID_VALUE", command(admin, c, "experiment_result", result(-1, "1"))
                .getAsJsonObject("error").get("code").getAsString());
        assertEquals("INVALID_VALUE", command(admin, c, "experiment_result", result(1, "1").replace("\"requests\":3000", "\"requests\":2.5"))
                .getAsJsonObject("error").get("code").getAsString());
        assertEquals("INVALID_VALUE", command(admin, c, "experiment_result", result(1, "1").replace("\"label\":\"main\"", "\"label\":5"))
                .getAsJsonObject("error").get("code").getAsString());
        assertEquals("INVALID_VALUE", command(admin, c, "experiment_result", result(1, "1").replace("\"C\":0.19", "\"C\":-0.1"))
                .getAsJsonObject("error").get("code").getAsString());
        assertEquals("INVALID_VALUE", command(admin, c, "experiment_result", result(1, "1").replace("\"share\":{\"A\":0.41,\"B\":0.40,\"C\":0.19}", "\"share\":[1]"))
                .getAsJsonObject("error").get("code").getAsString());
        assertEquals(0, lb.experiments().size(), "rejected results are not stored");
        assertTrue(command(admin, c, "experiment_result", result(1, "0")).get("ok").getAsBoolean(), "p95 = 0 is valid");
        assertEquals(1, lb.experiments().size());
    }

    /** A new dashboard gets hello, snapshot and experiments (with the current list) in that order; hello is version 2. */
    @Test
    void newClientGetsHelloSnapshotExperimentsInOrder() throws Exception {
        startLb(baseConfig());
        Collector first = new Collector();
        WebSocket admin = adminWs(first);
        first.next("hello", 2000);
        assertTrue(command(admin, first, "experiment_result", result(1, "50")).get("ok").getAsBoolean());
        assertTrue(command(admin, first, "experiment_result", result(2, "60")).get("ok").getAsBoolean());

        Collector c = new Collector();
        adminWs(c);
        JsonObject hello = c.messages.poll(2, TimeUnit.SECONDS);
        JsonObject snap = c.messages.poll(2, TimeUnit.SECONDS);
        JsonObject exps = c.messages.poll(2, TimeUnit.SECONDS);
        assertTrue(hello != null && snap != null && exps != null, "three messages on connect");
        assertEquals("hello", hello.get("type").getAsString());
        assertEquals("snapshot", snap.get("type").getAsString());
        assertEquals("experiments", exps.get("type").getAsString());
        assertEquals(2, hello.get("version").getAsInt());
        assertTrue(hello.getAsJsonObject("features").get("experiments").getAsBoolean(), hello.toString());
        assertEquals("ROUND_ROBIN", hello.get("defaultAlgorithm").getAsString());
        com.google.gson.JsonArray results = exps.getAsJsonArray("results");
        assertEquals(2, results.size());
        assertEquals(1, results.get(0).getAsJsonObject().get("repeat").getAsInt());
        assertEquals(60.0, results.get(1).getAsJsonObject().get("p95").getAsDouble(), 1e-9);
    }

    /** IT-27: loadgen experiment (2 algorithms, 1 repeat, 200 requests) against the in-process LB. */
    @Test
    void it27_loadgenExperimentAgainstInProcessLb(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        startLb(baseConfig());
        assertEquals("ROUND_ROBIN", lb.pool().strategy().name());
        java.io.ByteArrayOutputStream outBuf = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream errBuf = new java.io.ByteArrayOutputStream();
        java.io.PrintStream out = new java.io.PrintStream(outBuf, true, java.nio.charset.StandardCharsets.UTF_8);
        java.io.PrintStream err = new java.io.PrintStream(errBuf, true, java.nio.charset.StandardCharsets.UTF_8);
        String[] args = {"experiment", "--url", "http://127.0.0.1:" + lb.port(), "--admin", "ws://127.0.0.1:" + lb.adminPort() + "/ws/admin",
                "--algorithms", "ROUND_ROBIN,LEAST_ACTIVE_REQUESTS", "--repeats", "1", "--requests", "200", "--concurrency", "4",
                "--warmup-requests", "10", "--pause-s", "0", "--out", tmp.toString()};
        int code = ltm.lb.loadgen.ExperimentRunner.run(args, out, err);
        String logs = "stdout=" + outBuf.toString(java.nio.charset.StandardCharsets.UTF_8) + " stderr=" + errBuf.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, code, logs);

        List<java.nio.file.Path> csvs;
        try (var s = java.nio.file.Files.list(tmp)) {
            csvs = s.filter(p -> p.getFileName().toString().endsWith(".csv")).toList();
        }
        assertEquals(1, csvs.size(), "csv files: " + csvs);
        List<String> lines = java.nio.file.Files.readAllLines(csvs.get(0)).stream().filter(l -> !l.isBlank()).toList();
        assertEquals(3, lines.size(), "header + 2 data rows: " + lines);

        waitUntil(() -> lb.experiments().size() == 2, 3000, "2 experiment results stored in LB");
        assertEquals(2, lb.experiments().size());
        assertEquals("ROUND_ROBIN", lb.pool().strategy().name(), "original algorithm restored");
    }

    /** IT-28: defaultAlgorithm is the config file's algorithm at startup and does not follow set_algorithm. */
    @Test
    void it28_defaultAlgorithmFromConfigUnchangedBySetAlgorithm() throws Exception {
        LbConfig cfg = baseConfig();
        cfg.algorithm = "LEAST_ACTIVE_REQUESTS";
        startLb(cfg);
        Collector c = new Collector();
        WebSocket admin = adminWs(c);
        assertEquals("LEAST_ACTIVE_REQUESTS", c.next("hello", 2000).get("defaultAlgorithm").getAsString());

        JsonObject ack = command(admin, c, "set_algorithm", "{\"algorithm\":\"ROUND_ROBIN\"}");
        assertTrue(ack.get("ok").getAsBoolean(), ack.toString());
        assertEquals("ROUND_ROBIN", lb.pool().strategy().name());

        // reconnect: the running algorithm changed, the default did not
        admin.abort();
        Collector c2 = new Collector();
        adminWs(c2);
        JsonObject hello = c2.next("hello", 2000);
        assertEquals("LEAST_ACTIVE_REQUESTS", hello.get("defaultAlgorithm").getAsString());
        assertEquals("ROUND_ROBIN", c2.next("snapshot", 2000).get("algorithm").getAsString());
    }
}
