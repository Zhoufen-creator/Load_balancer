package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import ltm.lb.backend.BackendApp;
import ltm.lb.balancer.config.ConfigValidator;
import ltm.lb.balancer.config.LbConfig;
import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendStatus;
import ltm.lb.common.util.Json;

/** Extension 2 integration tests: FR-30 drain / undrain (ARCHITECTURE section 18). */
class Ext2IT {
    final Map<String, BackendApp> backends = new HashMap<>();
    LoadBalancer lb;
    final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build();
    final List<WebSocket> sockets = new ArrayList<>();

    // ------------------------------------------------------------------ harness

    @BeforeEach
    void setUp() throws IOException {
        LbConfig c = new LbConfig();
        c.listen.host = "127.0.0.1";
        c.listen.port = 0;
        c.admin.port = 0;
        c.healthCheck.intervalMs = 200;
        c.healthCheck.timeoutMs = 100;
        c.logging.accessLog = false;
        for (String id : List.of("A", "B", "C")) {
            BackendApp b = new BackendApp(new BackendApp.Options(id, "127.0.0.1", 0, "#000000", 0, 0, null)).start();
            backends.put(id, b);
            c.backends.add(new LbConfig.BackendDef(id, "127.0.0.1", b.port(), 1));
        }
        assertEquals(List.of(), ConfigValidator.validate(c));
        lb = new LoadBalancer(c).start();
        waitUntil(() -> lb.pool().eligible().size() == 3, 3000, "all backends UP");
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
}
