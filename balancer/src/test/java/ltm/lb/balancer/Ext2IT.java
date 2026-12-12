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
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import ltm.lb.backend.BackendApp;
import ltm.lb.balancer.config.ConfigValidator;
import ltm.lb.balancer.config.LbConfig;
import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendStatus;
import ltm.lb.common.util.Json;

/** Extension 2 integration tests: FR-30 drain / undrain, FR-31 self-registration, FR-32 sticky cookie (ARCHITECTURE sections 7, 18). */
class Ext2IT {
    final Map<String, BackendApp> backends = new HashMap<>();
    LoadBalancer lb;
    final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build();
    final List<WebSocket> sockets = new ArrayList<>();
    FakeBackend fake;

    // ------------------------------------------------------------------ harness

    @BeforeEach
    void setUp() throws IOException {
        for (String id : List.of("A", "B", "C")) {
            BackendApp b = new BackendApp(new BackendApp.Options(id, "127.0.0.1", 0, "#000000", 0, 0, null)).start();
            backends.put(id, b);
        }
        startLb(baseConfig());
    }

    /** Default LB config (ROUND_ROBIN, sticky cookie off) over the in-process backends A, B, C. */
    LbConfig baseConfig() {
        LbConfig c = new LbConfig();
        c.listen.host = "127.0.0.1";
        c.listen.port = 0;
        c.admin.port = 0;
        c.healthCheck.intervalMs = 200;
        c.healthCheck.timeoutMs = 100;
        c.metrics.enabled = false; // these tests count backend connections; /metrics polling would add some
        c.logging.accessLog = false;
        for (String id : List.of("A", "B", "C")) {
            c.backends.add(new LbConfig.BackendDef(id, "127.0.0.1", backends.get(id).port(), 1));
        }
        return c;
    }

    /** Stops the current LB (if any) and starts one with {@code c}; waits until A, B, C are UP. */
    void startLb(LbConfig c) throws IOException {
        startLb(c, 3);
    }

    /** Like {@link #startLb(LbConfig)} but waits for {@code expectedUp} eligible backends. */
    void startLb(LbConfig c, int expectedUp) throws IOException {
        assertEquals(List.of(), ConfigValidator.validate(c));
        if (lb != null) {
            lb.stop(200);
        }
        lb = new LoadBalancer(c).start();
        waitUntil(() -> lb.pool().eligible().size() == expectedUp, 3000, expectedUp + " backends UP");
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
        if (fake != null) {
            fake.close();
        }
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

    Backend backend(String id) {
        return lb.pool().find(id).orElseThrow();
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

        JsonObject nextEvent(String kind, long ms) throws InterruptedException {
            long deadline = System.currentTimeMillis() + ms;
            while (true) {
                JsonObject e = next("event", Math.max(1, deadline - System.currentTimeMillis()));
                if (kind.equals(e.get("kind").getAsString())) {
                    return e;
                }
            }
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

        void clear() {
            messages.clear();
            skipped.clear();
        }
    }

    WebSocket wsOpen(int port, String path, Collector c) {
        WebSocket w = http.newWebSocketBuilder().buildAsync(URI.create("ws://127.0.0.1:" + port + path), c).join();
        sockets.add(w);
        return w;
    }

    /** Opens the admin socket, consumes hello + first snapshot. */
    WebSocket adminWs(Collector c) throws InterruptedException {
        WebSocket w = wsOpen(lb.adminPort(), "/ws/admin", c);
        c.next("hello", 2000);
        c.next("snapshot", 3000);
        return w;
    }

    private int cmdSeq;

    /** Sends a drain/undrain command and asserts the ack is ok. */
    void command(WebSocket w, Collector c, String action, String backendId) throws InterruptedException {
        String id = "x-" + (++cmdSeq);
        w.sendText("{\"type\":\"command\",\"id\":\"" + id + "\",\"action\":\"" + action + "\",\"params\":{\"backendId\":\"" + backendId + "\"}}",
                true);
        JsonObject ack = c.next("ack", 2000);
        assertEquals(id, ack.get("id").getAsString());
        assertTrue(ack.get("ok").getAsBoolean(), "ack ok for " + action + ": " + ack);
    }

    /** Waits until a snapshot arrives in which backend {@code id} has the expected draining flag; returns that backend entry. */
    JsonObject snapshotWithDraining(Collector c, String id, boolean draining) {
        JsonObject[] found = new JsonObject[1];
        waitUntil(() -> {
            try {
                JsonArray arr = c.next("snapshot", 3000).getAsJsonArray("backends");
                for (JsonElement e : arr) {
                    JsonObject b = e.getAsJsonObject();
                    if (id.equals(b.get("id").getAsString()) && b.get("draining").getAsBoolean() == draining) {
                        found[0] = b;
                        return true;
                    }
                }
                return false;
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }, 8000, "snapshot with " + id + " draining=" + draining);
        return found[0];
    }

    // ------------------------------------------------------------------ scenarios

    @Test
    void drain_removesBackendFromRotation_keepsStatusUp() throws Exception {
        Collector c = new Collector();
        WebSocket admin = adminWs(c);
        command(admin, c, "drain", "C");
        JsonObject ev = c.nextEvent("BACKEND_DRAINING", 2000);
        assertEquals("C", ev.get("backendId").getAsString());

        for (int i = 0; i < 30; i++) {
            HttpResponse<String> r = get("/api/info");
            assertEquals(200, r.statusCode());
            assertNotEquals("C", servedBy(r), "request " + i + " must not reach draining C");
        }

        JsonObject snapC = snapshotWithDraining(c, "C", true);
        assertTrue(snapC.get("draining").getAsBoolean());
        assertEquals("UP", snapC.get("status").getAsString());
        assertEquals(BackendStatus.UP, backend("C").status());
    }

    @Test
    void drain_inFlightRequestStillCompletes() throws Exception {
        Collector c = new Collector();
        WebSocket admin = adminWs(c);

        // Round robin spreads three slow requests over A, B, C; exactly one is in flight on C.
        List<CompletableFuture<HttpResponse<String>>> slow = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            slow.add(http.sendAsync(HttpRequest.newBuilder(URI.create(url("/slow?ms=1000"))).build(), HttpResponse.BodyHandlers.ofString()));
            Thread.sleep(30);
        }
        waitUntil(() -> backend("C").activeRequests().get() == 1, 2000, "slow request in flight on C");
        command(admin, c, "drain", "C");
        c.nextEvent("BACKEND_DRAINING", 2000);

        int onC = 0;
        for (CompletableFuture<HttpResponse<String>> f : slow) {
            HttpResponse<String> r = f.get(8, TimeUnit.SECONDS);
            assertEquals(200, r.statusCode(), "in-flight request completes despite drain");
            if ("C".equals(servedBy(r))) {
                onC++;
            }
        }
        assertEquals(1, onC, "one slow request was served by the draining backend C");
    }

    @Test
    void drain_existingWebSocketTunnelStaysOpen() throws Exception {
        Collector admC = new Collector();
        WebSocket admin = adminWs(admC);

        // Round robin: among three tunnels one lands on C.
        Collector onC = null;
        for (int i = 0; i < 3; i++) {
            Collector c = new Collector();
            wsOpen(lb.port(), "/ws/live", c);
            if ("C".equals(c.next("welcome", 2000).get("server").getAsString())) {
                onC = c;
            }
        }
        assertTrue(onC != null, "a tunnel was established on C");
        waitUntil(() -> backend("C").activeTunnels().get() == 1, 2000, "one tunnel on C");

        command(admin, admC, "drain", "C");
        admC.nextEvent("BACKEND_DRAINING", 2000);

        onC.clear();
        JsonObject tick = onC.next("tick", 3500);
        assertEquals("tick", tick.get("type").getAsString());
        onC.next("tick", 3500);
        assertFalse(onC.closed.isDone(), "tunnel on C stays open after drain");
        assertEquals(1, backend("C").activeTunnels().get());
    }

    @Test
    void undrain_backendReceivesTrafficAgain() throws Exception {
        Collector c = new Collector();
        WebSocket admin = adminWs(c);
        command(admin, c, "drain", "C");
        c.nextEvent("BACKEND_DRAINING", 2000);
        for (int i = 0; i < 6; i++) {
            assertNotEquals("C", servedBy(get("/api/info")));
        }

        command(admin, c, "undrain", "C");
        assertEquals("C", c.nextEvent("BACKEND_UNDRAINED", 2000).get("backendId").getAsString());
        assertFalse(backend("C").draining());

        int hitsC = 0;
        for (int i = 0; i < 6; i++) {
            if ("C".equals(servedBy(get("/api/info")))) {
                hitsC++;
            }
        }
        assertTrue(hitsC >= 1, "C serves at least 1 of the next 6 GETs after undrain");
        JsonObject snapC = snapshotWithDraining(c, "C", false);
        assertEquals("UP", snapC.get("status").getAsString());
    }

    // ------------------------------------------------------------------ FR-31 self-registration (API.md §3.5, D-007)

    String registerUrl() {
        return "ws://127.0.0.1:" + lb.adminPort() + "/ws/register";
    }

    /** Starts a backend with the equivalent of {@code --register ws://127.0.0.1:<admin>/ws/register}. */
    BackendApp startRegistered(String id) throws IOException {
        BackendApp b = new BackendApp(new BackendApp.Options(id, "127.0.0.1", 0, "#6a1b9a", 0, 0, registerUrl())).start();
        backends.put(id, b);
        return b;
    }

    /** Live GET /api/snapshot on the admin port; the entry of backend {@code id}, or null when absent. */
    JsonObject snapshotEntry(String id) {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + lb.adminPort() + "/api/snapshot"))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode());
            for (JsonElement e : Json.parseObject(r.body()).getAsJsonArray("backends")) {
                JsonObject b = e.getAsJsonObject();
                if (id.equals(b.get("id").getAsString())) {
                    return b;
                }
            }
            return null;
        } catch (IOException | InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    String snapshotStatus(String id) {
        JsonObject b = snapshotEntry(id);
        return b == null ? null : b.get("status").getAsString();
    }

    /** Starts D with --register and waits (≤ 2 s from start) until it is UP in the live snapshot. */
    BackendApp registerAndAwaitUp(String id) throws IOException {
        long t0 = System.currentTimeMillis();
        BackendApp d = startRegistered(id);
        waitUntil(() -> "UP".equals(snapshotStatus(id)), 2000, id + " UP in snapshot within 2 s of start");
        assertTrue(System.currentTimeMillis() - t0 <= 2500, "registered backend UP within ~2 s");
        return d;
    }

    @Test
    void register_backendBecomesUp_servesGets_andAdminSeesRegisteredEvent() throws Exception {
        Collector c = new Collector();
        adminWs(c);
        BackendApp d = registerAndAwaitUp("D");

        JsonObject ev = c.nextEvent("BACKEND_REGISTERED", 2000);
        assertEquals("D", ev.get("backendId").getAsString());

        JsonObject snapD = snapshotEntry("D");
        assertEquals("127.0.0.1", snapD.get("host").getAsString());
        assertEquals(d.port(), snapD.get("port").getAsInt());
        assertEquals("ROUND_ROBIN", lb.pool().strategy().name());

        int hitsD = 0;
        for (int i = 0; i < 8; i++) {
            HttpResponse<String> r = get("/api/info");
            assertEquals(200, r.statusCode());
            if ("D".equals(servedBy(r))) {
                hitsD++;
            }
        }
        assertTrue(hitsD >= 1, "round robin sends at least 1 of 8 GETs to registered D (got " + hitsD + ")");
    }

    @Test
    void register_sameIdDifferentPort_getsConflict() throws Exception {
        BackendApp d = registerAndAwaitUp("D");

        Collector reg = new Collector();
        WebSocket w = wsOpen(lb.adminPort(), "/ws/register", reg);
        int otherPort = d.port() == 65535 ? d.port() - 1 : d.port() + 1;
        w.sendText("{\"type\":\"register\",\"id\":\"D\",\"host\":\"127.0.0.1\",\"port\":" + otherPort + ",\"weight\":1}", true);
        JsonObject err = reg.next("error", 2000);
        assertEquals("CONFLICT", err.get("code").getAsString(), "error reply: " + err);

        // the original registration is untouched
        assertEquals(d.port(), backend("D").port());
        assertEquals(d.port(), snapshotEntry("D").get("port").getAsInt());
    }

    @Test
    void register_gracefulStop_deregisters_removedEventAndGoneFromSnapshot() throws Exception {
        BackendApp d = registerAndAwaitUp("D");
        Collector c = new Collector();
        adminWs(c);

        backends.remove("D");
        d.stop();

        JsonObject ev = c.nextEvent("BACKEND_REMOVED", 3000);
        assertEquals("D", ev.get("backendId").getAsString());
        waitUntil(() -> snapshotEntry("D") == null, 3000, "D gone from snapshot");
        assertTrue(lb.pool().find("D").isEmpty(), "D removed from the pool");
        assertEquals(3, lb.pool().all().size());
    }

    @Test
    void register_kill_backendStaysInPoolAndGoesDown() throws Exception {
        BackendApp d = registerAndAwaitUp("D");
        Collector c = new Collector();
        adminWs(c);

        backends.remove("D");
        d.kill();

        waitUntil(() -> "DOWN".equals(snapshotStatus("D")), 5000, "killed D becomes DOWN in snapshot");
        assertEquals(BackendStatus.DOWN, backend("D").status());
        // a few removal sweeps (250 ms) later it is still there: closing the socket changes nothing (D-007)
        Thread.sleep(700);
        JsonObject snapD = snapshotEntry("D");
        assertTrue(snapD != null, "killed D stays in the snapshot");
        assertEquals("DOWN", snapD.get("status").getAsString());
        assertTrue(lb.pool().find("D").isPresent());
        for (JsonObject m : drain(c)) {
            if ("event".equals(m.get("type").getAsString())) {
                assertNotEquals("BACKEND_REMOVED", m.get("kind").getAsString(), "no removal after kill: " + m);
            }
        }
    }

    static List<JsonObject> drain(Collector c) {
        List<JsonObject> all = new ArrayList<>(c.skipped);
        c.messages.drainTo(all);
        return all;
    }

    /** Raw RFC 6455 client handshake to /ws/register on {@code port}; returns the HTTP status of the reply. */
    static int registerHandshakeStatus(int port, String requestUri) throws IOException {
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress("127.0.0.1", port), 3000);
            s.setSoTimeout(5000);
            String key = ltm.lb.common.ws.WebSocketHandshake.generateKey();
            s.getOutputStream().write(ltm.lb.common.ws.WebSocketHandshake.clientRequest("127.0.0.1:" + port, requestUri, key).toBytes());
            s.getOutputStream().flush();
            ltm.lb.common.http.HttpResponseHead resp = ltm.lb.common.http.HttpHeadReader.readResponse(
                    new java.io.BufferedInputStream(s.getInputStream()), 16 * 1024, ltm.lb.common.http.HttpHeadReader.NO_HOOK);
            assertTrue(resp != null, "server replied to the handshake");
            if (resp.status() == 101) {
                assertEquals(null, ltm.lb.common.ws.WebSocketHandshake.validateServerResponse(resp, key));
            }
            return resp.status();
        }
    }

    int getStatus(String url) throws Exception {
        return http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).build(),
                java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @Test
    void register_withAdminToken_requiresToken() throws Exception {
        LbConfig c = new LbConfig();
        c.listen.host = "127.0.0.1";
        c.listen.port = 0;
        c.admin.port = 0;
        c.admin.token = "s3cret";
        c.healthCheck.intervalMs = 200;
        c.healthCheck.timeoutMs = 100;
        c.logging.accessLog = false;
        c.backends.add(new LbConfig.BackendDef("A", "127.0.0.1", backends.get("A").port(), 1));
        LoadBalancer secured = new LoadBalancer(c).start();
        try {
            assertEquals(401, registerHandshakeStatus(secured.adminPort(), "/ws/register"));
            assertEquals(401, registerHandshakeStatus(secured.adminPort(), "/ws/register?token=wrong"));
            assertEquals(101, registerHandshakeStatus(secured.adminPort(), "/ws/register?token=s3cret"));
            // the dashboard page and its files load without the token; data and commands still need it
            String base = "http://127.0.0.1:" + secured.adminPort();
            assertEquals(200, getStatus(base + "/"));
            assertEquals(200, getStatus(base + "/static/app.js"));
            assertEquals(401, getStatus(base + "/api/snapshot"));
            assertEquals(200, getStatus(base + "/api/snapshot?token=s3cret"));
            assertEquals(401, registerHandshakeStatus(secured.adminPort(), "/ws/admin"));
        } finally {
            secured.stop(200);
        }
    }

    // ------------------------------------------------------------------ FR-32 sticky cookie (ARCHITECTURE section 7)

    static final String STICKY = "LB_STICKY";

    /** Restarts the LB over A, B, C with {@code stickyCookie.enabled = true} (default name, ROUND_ROBIN). */
    void startStickyLb() throws IOException {
        LbConfig c = baseConfig();
        c.stickyCookie.enabled = true;
        assertEquals(STICKY, c.stickyCookie.name);
        assertEquals("ROUND_ROBIN", c.algorithm);
        startLb(c);
        assertEquals("ROUND_ROBIN", lb.pool().strategy().name());
    }

    /** GET through the LB; {@code cookie} (e.g. "LB_STICKY=B") is sent verbatim as the Cookie header when non-null. The client has no cookie manager. */
    HttpResponse<String> getWithCookie(String path, String cookie) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url(path))).timeout(Duration.ofSeconds(10)).GET();
        if (cookie != null) {
            b.header("Cookie", cookie);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    static List<String> setCookies(HttpResponse<?> r) {
        return r.headers().allValues("Set-Cookie");
    }

    static String expectedSetCookie(String backendId) {
        return STICKY + "=" + backendId + "; Path=/; HttpOnly; SameSite=Lax";
    }

    /** Asserts the response carries exactly one Set-Cookie pinning to the backend that served it; returns that backend id. */
    static String assertPinsToServer(HttpResponse<?> r) {
        String id = servedBy(r);
        assertNotEquals("?", id, "response has X-Served-By");
        assertEquals(List.of(expectedSetCookie(id)), setCookies(r), "Set-Cookie pins to the serving backend " + id);
        return id;
    }

    /** POST /admin/health?state=... directly on backend {@code id} (not through the LB). */
    void pinHealth(String id, String state) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + backends.get(id).port() + "/admin/health?state=" + state))
                .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), "pin " + id + " health " + state + ": " + r.body());
    }

    /** Sends a command with a raw JSON params object and asserts the ack is ok. */
    void commandWithParams(WebSocket w, Collector c, String action, String paramsJson) throws InterruptedException {
        String id = "s-" + (++cmdSeq);
        w.sendText("{\"type\":\"command\",\"id\":\"" + id + "\",\"action\":\"" + action + "\",\"params\":" + paramsJson + "}", true);
        JsonObject ack = c.next("ack", 2000);
        assertEquals(id, ack.get("id").getAsString());
        assertTrue(ack.get("ok").getAsBoolean(), "ack ok for " + action + ": " + ack);
    }

    @Test
    void sticky_firstGetSetsCookie_nextTenGetsWithCookieHitSameBackendUnderRoundRobin() throws Exception {
        startStickyLb();

        HttpResponse<String> first = getWithCookie("/api/info", null);
        assertEquals(200, first.statusCode());
        String pinned = assertPinsToServer(first);

        for (int i = 0; i < 10; i++) {
            HttpResponse<String> r = getWithCookie("/api/info", STICKY + "=" + pinned);
            assertEquals(200, r.statusCode());
            assertEquals(pinned, servedBy(r), "sticky GET " + i + " served by the cookie's backend");
            assertEquals(List.of(), setCookies(r), "no new Set-Cookie while the pinned backend is eligible");
        }

        // sanity: without the cookie round robin still rotates, and each fresh pick gets its own cookie
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < 3; i++) {
            HttpResponse<String> r = getWithCookie("/api/info", null);
            assertEquals(200, r.statusCode());
            seen.add(assertPinsToServer(r));
        }
        assertEquals(3, seen.size(), "cookie-less GETs rotate over A, B, C: " + seen);
    }

    @Test
    void sticky_survivesSetAlgorithmToLeastConnections() throws Exception {
        startStickyLb();
        String pinned = assertPinsToServer(getWithCookie("/api/info", null));

        Collector c = new Collector();
        WebSocket admin = adminWs(c);
        commandWithParams(admin, c, "set_algorithm", "{\"algorithm\":\"LEAST_CONNECTIONS\"}");
        waitUntil(() -> "LEAST_ACTIVE_REQUESTS".equals(lb.pool().strategy().name()), 2000, "strategy switched to LEAST_CONNECTIONS");

        // one in-flight request on the pinned backend: least connections alone would now avoid it
        CompletableFuture<HttpResponse<String>> slow = http.sendAsync(HttpRequest.newBuilder(URI.create(url("/slow?ms=1500")))
                .header("Cookie", STICKY + "=" + pinned).build(), HttpResponse.BodyHandlers.ofString());
        waitUntil(() -> backend(pinned).activeRequests().get() == 1, 3000, "slow request in flight on " + pinned);

        HttpResponse<String> plain = getWithCookie("/api/info", null);
        assertNotEquals(pinned, servedBy(plain), "without cookie LEAST_CONNECTIONS avoids the busy backend");

        for (int i = 0; i < 5; i++) {
            HttpResponse<String> r = getWithCookie("/api/info", STICKY + "=" + pinned);
            assertEquals(200, r.statusCode());
            assertEquals(pinned, servedBy(r), "sticky GET " + i + " after set_algorithm still served by " + pinned);
            assertEquals(List.of(), setCookies(r));
        }
        HttpResponse<String> s = slow.get(8, TimeUnit.SECONDS);
        assertEquals(200, s.statusCode());
        assertEquals(pinned, servedBy(s));
    }

    @Test
    void sticky_pinnedBackendDown_requestGoesElsewhere_withNewCookie_andLbErrorHasNoCookie() throws Exception {
        startStickyLb();
        String pinned = assertPinsToServer(getWithCookie("/api/info", null));

        pinHealth(pinned, "down");
        waitUntil(() -> backend(pinned).status() == BackendStatus.DOWN, 5000, pinned + " DOWN");

        HttpResponse<String> r = getWithCookie("/api/info", STICKY + "=" + pinned);
        assertEquals(200, r.statusCode());
        String moved = assertPinsToServer(r);
        assertNotEquals(pinned, moved, "request with a cookie for a DOWN backend is served by another backend");

        // the new cookie sticks to the new backend
        for (int i = 0; i < 4; i++) {
            HttpResponse<String> again = getWithCookie("/api/info", STICKY + "=" + moved);
            assertEquals(moved, servedBy(again));
            assertEquals(List.of(), setCookies(again));
        }

        // all backends DOWN: the LB-generated 503 carries no Set-Cookie
        for (String id : List.of("A", "B", "C")) {
            if (!id.equals(pinned)) {
                pinHealth(id, "down");
            }
        }
        waitUntil(() -> lb.pool().eligible().isEmpty(), 5000, "all backends DOWN");
        for (String cookie : java.util.Arrays.asList(null, STICKY + "=" + moved)) {
            HttpResponse<String> err = getWithCookie("/api/info", cookie);
            assertEquals(503, err.statusCode());
            assertEquals(List.of(), setCookies(err), "LB error response has no Set-Cookie (cookie sent: " + cookie + ")");
        }
    }

    @Test
    void sticky_disabledByDefault_noSetCookie_andCookieIgnored() throws Exception {
        assertFalse(new LbConfig().stickyCookie.enabled, "sticky cookie is off in the default config");
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < 6; i++) {
            HttpResponse<String> r = getWithCookie("/api/info", null);
            assertEquals(200, r.statusCode());
            assertEquals(List.of(), setCookies(r), "no Set-Cookie when sticky is disabled (request " + i + ")");
        }
        for (int i = 0; i < 6; i++) {
            HttpResponse<String> r = getWithCookie("/api/info", STICKY + "=A");
            assertEquals(200, r.statusCode());
            assertEquals(List.of(), setCookies(r), "no Set-Cookie when sticky is disabled (cookie request " + i + ")");
            seen.add(servedBy(r));
        }
        assertTrue(seen.size() >= 2, "a LB_STICKY cookie is ignored when disabled: round robin still rotates " + seen);
    }

    // ------------------------------------------------------------------ FR-35 backend connection pooling (ARCHITECTURE section 18)

    enum FakeMode {
        /** Content-Length response, socket kept open. */
        KEEP_ALIVE,
        /** Content-Length response (no Connection: close), then the socket is closed. */
        CLOSE_AFTER_RESPONSE,
        /** No Content-Length, body ends at connection close. */
        CLOSE_DELIMITED
    }

    /** Hand-written backend on a port-0 ServerSocket, one thread per connection. /health answers 200 and closes. */
    static final class FakeBackend implements AutoCloseable {
        static final String BODY = "fake-body";
        final ServerSocket server;
        final FakeMode mode;
        /** Connections that carried at least one request other than /health. */
        final AtomicInteger requestConnections = new AtomicInteger();
        /** Connection header (null if absent) of every non-health request, in arrival order. */
        final List<String> connectionHeaders = new CopyOnWriteArrayList<>();
        final AtomicInteger requests = new AtomicInteger();
        final Map<Socket, Boolean> open = new ConcurrentHashMap<>();

        FakeBackend(FakeMode mode) throws IOException {
            this.mode = mode;
            this.server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            Thread t = new Thread(this::acceptLoop, "fake-backend-accept");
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
                    open.put(s, true);
                    Thread t = new Thread(() -> serve(s), "fake-backend-conn");
                    t.setDaemon(true);
                    t.start();
                } catch (IOException e) {
                    return;
                }
            }
        }

        private void serve(Socket s) {
            try (s) {
                InputStream in = new BufferedInputStream(s.getInputStream());
                OutputStream out = s.getOutputStream();
                boolean counted = false;
                while (true) {
                    String head = readHead(in);
                    if (head == null) {
                        return;
                    }
                    String[] lines = head.split("\r\n");
                    String path = lines[0].split(" ")[1];
                    if (path.equals("/health")) {
                        write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok");
                        return;
                    }
                    if (!counted) {
                        counted = true;
                        requestConnections.incrementAndGet();
                    }
                    String conn = null;
                    for (int i = 1; i < lines.length; i++) {
                        if (lines[i].regionMatches(true, 0, "Connection:", 0, 11)) {
                            conn = lines[i].substring(11).trim();
                        }
                    }
                    connectionHeaders.add(conn);
                    requests.incrementAndGet();
                    switch (mode) {
                        case KEEP_ALIVE -> write(out, "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: " + BODY.length()
                                + "\r\n\r\n" + BODY);
                        case CLOSE_AFTER_RESPONSE -> {
                            write(out, "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: " + BODY.length() + "\r\n\r\n" + BODY);
                            return;
                        }
                        case CLOSE_DELIMITED -> {
                            write(out, "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\n" + BODY);
                            return;
                        }
                    }
                }
            } catch (IOException e) {
                // peer went away
            } finally {
                open.remove(s);
            }
        }

        private static void write(OutputStream out, String s) throws IOException {
            out.write(s.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        }

        /** Request head up to the blank line, or null on EOF. The fake only expects body-less requests. */
        private static String readHead(InputStream in) throws IOException {
            StringBuilder sb = new StringBuilder();
            int c;
            while ((c = in.read()) >= 0) {
                sb.append((char) c);
                int n = sb.length();
                if (n >= 4 && sb.charAt(n - 4) == '\r' && sb.charAt(n - 3) == '\n' && sb.charAt(n - 2) == '\r' && sb.charAt(n - 1) == '\n') {
                    return sb.substring(0, n - 4);
                }
            }
            return null;
        }

        @Override
        public void close() {
            try {
                server.close();
            } catch (IOException e) {
                // ignore
            }
            for (Socket s : open.keySet()) {
                try {
                    s.close();
                } catch (IOException e) {
                    // ignore
                }
            }
        }
    }

    /** Starts the fake backend in {@code mode} and an LB with only that backend (id "F"), pooling on/off, health interval 200 ms. */
    void startFakeLb(FakeMode mode, boolean pooling) throws IOException {
        fake = new FakeBackend(mode);
        LbConfig c = baseConfig();
        c.backends.clear();
        c.backends.add(new LbConfig.BackendDef("F", "127.0.0.1", fake.port(), 1));
        c.backendPool.enabled = pooling;
        startLb(c, 1);
        assertEquals(pooling, lb.backendConnections() != null, "backend connection pool present iff the flag is on");
    }

    void assertTenGetsOk() throws Exception {
        for (int i = 0; i < 10; i++) {
            HttpResponse<String> r = get("/api/x");
            assertEquals(200, r.statusCode(), "GET " + i);
            assertEquals(FakeBackend.BODY, r.body(), "GET " + i);
        }
    }

    @Test
    void pool_enabled_tenSequentialGetsReuseBackendConnection_andSendKeepAlive() throws Exception {
        startFakeLb(FakeMode.KEEP_ALIVE, true);
        assertTenGetsOk();

        assertEquals(10, fake.requests.get());
        int conns = fake.requestConnections.get();
        assertTrue(conns >= 1 && conns < 10, "backend saw fewer than 10 connections with the pool on (got " + conns + ")");
        assertEquals(10, fake.connectionHeaders.size());
        for (String h : fake.connectionHeaders) {
            assertEquals("keep-alive", h == null ? null : h.toLowerCase(java.util.Locale.ROOT), "Connection header the backend received: " + fake.connectionHeaders);
        }
        assertEquals(BackendStatus.UP, backend("F").status());
        assertEquals(0, backend("F").failures().sum());
    }

    @Test
    void pool_disabledByDefault_tenGetsUseTenConnections_andSendConnectionClose() throws Exception {
        assertFalse(new LbConfig().backendPool.enabled, "backendPool is off in the default config");
        startFakeLb(FakeMode.KEEP_ALIVE, false);
        assertTenGetsOk();

        assertEquals(10, fake.requestConnections.get(), "one backend connection per GET with the pool off");
        assertEquals(10, fake.connectionHeaders.size());
        for (String h : fake.connectionHeaders) {
            assertEquals("close", h == null ? null : h.toLowerCase(java.util.Locale.ROOT), "Connection header the backend received: " + fake.connectionHeaders);
        }
    }

    @Test
    void pool_enabled_backendClosesIdleSocket_nextGetsStillOk_noPassiveFailure_backendStaysUp() throws Exception {
        startFakeLb(FakeMode.CLOSE_AFTER_RESPONSE, true);
        assertTenGetsOk();

        // every response was followed by a close, so each GET needed its own live connection (stale pooled sockets are retried once)
        assertEquals(10, fake.requestConnections.get());
        assertEquals(10, fake.requests.get());
        assertEquals(0, backend("F").failures().sum(), "stale pooled sockets are not passive failures");

        // let at least one health probe complete after the GETs, then check the status everywhere
        Backend f = backend("F");
        long afterGets = System.currentTimeMillis();
        waitUntil(() -> f.lastProbe() != null && f.lastProbe().atMillis() > afterGets, 3000, "a health probe after the GETs");
        assertEquals(BackendStatus.UP, f.status());
        assertEquals("UP", snapshotStatus("F"));
        assertEquals(0, f.failures().sum());
        assertEquals(200, get("/api/x").statusCode());
    }

    @Test
    void pool_enabled_closeDelimitedResponse_everyGetUsesNewConnection() throws Exception {
        startFakeLb(FakeMode.CLOSE_DELIMITED, true);
        assertTenGetsOk();

        assertEquals(10, fake.requestConnections.get(), "a close-delimited response is never reused");
        assertEquals(0, lb.backendConnections().idleCount("F"), "nothing was released to the idle pool");
        assertEquals(BackendStatus.UP, backend("F").status());
        assertEquals(0, backend("F").failures().sum());
    }

    @Test
    void pool_enabled_realBackends_echoOneMegabyteIdentical_andWsLiveTunnelTicks() throws Exception {
        LbConfig c = baseConfig();
        c.backendPool.enabled = true;
        startLb(c);
        assertNotNull(lb.backendConnections());

        byte[] big = new byte[1024 * 1024];
        new Random(7).nextBytes(big);
        HttpResponse<byte[]> echo = http.send(HttpRequest.newBuilder(URI.create(url("/echo"))).timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/octet-stream").POST(HttpRequest.BodyPublishers.ofByteArray(big)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, echo.statusCode());
        assertArrayEquals(big, echo.body(), "1 MB echoed back byte for byte");

        // pooled GETs around the POST keep working on every backend
        for (int i = 0; i < 6; i++) {
            assertEquals(200, get("/api/info").statusCode());
        }

        Collector ws = new Collector();
        wsOpen(lb.port(), "/ws/live", ws);
        assertEquals("welcome", ws.next("welcome", 2000).get("type").getAsString());
        assertEquals("tick", ws.next("tick", 3500).get("type").getAsString());
        assertFalse(ws.closed.isDone(), "tunnel stays open");
        for (String id : List.of("A", "B", "C")) {
            assertEquals(BackendStatus.UP, backend(id).status());
        }
    }
}
