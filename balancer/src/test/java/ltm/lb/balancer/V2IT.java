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
            backends.put(id, new BackendApp(new BackendApp.Options(id, "127.0.0.1", 0, "#000000", 0, 0, null)).start());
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
}
