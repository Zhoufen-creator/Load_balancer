package ltm.lb.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import ltm.lb.common.util.Json;

/** GET /metrics, --cpu-work-ms and POST /admin/cpu-work. */
class BackendMetricsTest {
    private static final List<String> FIELDS = List.of("id", "ts", "cpu", "cpuCores", "memUsedBytes", "memMaxBytes",
            "mem", "inFlight", "capacity", "requestCount", "uptimeSec", "gcCount", "gcTimeMs", "imageMaxConcurrent", "jvmStartMs");

    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();
    private final List<BackendApp> apps = new ArrayList<>();

    @AfterEach
    void tearDown() {
        apps.forEach(BackendApp::kill);
    }

    private BackendApp start(int delayMs, int maxConcurrent, int cpuWorkMs) throws Exception {
        BackendApp app = new BackendApp(new BackendApp.Options("M", "127.0.0.1", 0, "#000000", delayMs, maxConcurrent,
                cpuWorkMs, null)).start();
        apps.add(app);
        return app;
    }

    private HttpResponse<String> send(BackendApp app, String method, String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
                .timeout(Duration.ofSeconds(10))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (headers.length > 0) {
            b.headers(headers);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonObject metrics(BackendApp app) throws Exception {
        HttpResponse<String> r = send(app, "GET", "/metrics");
        assertEquals(200, r.statusCode());
        assertTrue(r.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
        return Json.parseObject(r.body());
    }

    private static double medianMs(long[] nanos) {
        long[] s = nanos.clone();
        Arrays.sort(s);
        return s[s.length / 2] / 1e6;
    }

    private long[] time5(BackendApp app, String path) throws Exception {
        long[] t = new long[5];
        for (int i = 0; i < 5; i++) {
            long t0 = System.nanoTime();
            HttpResponse<String> r = send(app, "GET", path);
            t[i] = System.nanoTime() - t0;
            assertEquals(200, r.statusCode(), path);
        }
        return t;
    }

    @Test
    void metricsHasAllFieldsInOrderAndValidRanges() throws Exception {
        BackendApp app = start(0, 0, 0);
        send(app, "GET", "/api/info");
        JsonObject m = metrics(app);
        assertEquals(FIELDS, new ArrayList<>(m.keySet()));
        assertEquals("M", m.get("id").getAsString());
        assertTrue(m.get("ts").getAsString().matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}([+-]\\d\\d:\\d\\d|Z)"),
                m.get("ts").getAsString());
        JsonElement cpu = m.get("cpu");
        if (!cpu.isJsonNull()) {
            double c = cpu.getAsDouble();
            assertTrue(c >= 0 && c <= 1, "cpu " + c);
        }
        assertTrue(m.get("cpuCores").getAsInt() >= 1);
        assertTrue(m.get("memUsedBytes").getAsLong() > 0);
        assertTrue(m.get("memMaxBytes").getAsLong() > 0);
        double mem = m.get("mem").getAsDouble();
        assertTrue(mem >= 0 && mem <= 1, "mem " + mem);
        assertEquals(0, m.get("inFlight").getAsInt());
        assertTrue(m.get("capacity").isJsonNull());
        assertEquals(1, m.get("requestCount").getAsLong());
        assertTrue(m.get("uptimeSec").getAsLong() >= 0);
        // /metrics itself is not a business request
        assertEquals(1, metrics(app).get("requestCount").getAsLong());
        // the background sampler fills cpu shortly after start (null only if the platform cannot report it)
        long until = System.nanoTime() + 3_000_000_000L;
        JsonElement c = metrics(app).get("cpu");
        while (c.isJsonNull() && System.nanoTime() < until) {
            Thread.sleep(50);
            c = metrics(app).get("cpu");
        }
        if (!c.isJsonNull()) {
            assertTrue(c.getAsDouble() >= 0 && c.getAsDouble() <= 1, "cpu " + c);
        }
    }

    @Test
    void capacityIsMaxConcurrent() throws Exception {
        assertTrue(metrics(start(0, 0, 0)).get("capacity").isJsonNull());
        assertEquals(4, metrics(start(0, 4, 0)).get("capacity").getAsInt());
    }

    @Test
    void metricsAnswersWhilePermitIsHeld() throws Exception {
        BackendApp app = start(1000, 1, 0);
        metrics(app); // warm-up (connection, class loading)
        CompletableFuture<HttpResponse<String>> busy = client.sendAsync(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/api/info")).build(),
                HttpResponse.BodyHandlers.ofString());
        long waitUntil = System.nanoTime() + 2_000_000_000L;
        while (app.inFlight() < 1 && System.nanoTime() < waitUntil) {
            Thread.onSpinWait();
        }
        long t0 = System.nanoTime();
        JsonObject m = metrics(app);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(ms < 200, "/metrics took " + ms + " ms");
        assertTrue(m.get("inFlight").getAsInt() >= 1, m.toString());
        assertEquals(1, m.get("capacity").getAsInt());
        // /health is not blocked by the permit either
        assertEquals(200, send(app, "GET", "/health").statusCode());
        assertEquals(200, busy.get().statusCode());
        assertEquals(0, metrics(app).get("inFlight").getAsInt());
    }

    @Test
    void cpuWorkAppliesToBusinessRequestsOnly() throws Exception {
        BackendApp app = start(0, 0, 20);
        send(app, "GET", "/health"); // warm-up
        long t0 = System.nanoTime();
        assertEquals(200, send(app, "GET", "/api/info").statusCode());
        long infoMs = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(infoMs >= 20, "/api/info took " + infoMs + " ms");
        double health = medianMs(time5(app, "/health"));
        double metrics = medianMs(time5(app, "/metrics"));
        assertTrue(health < 20, "/health median " + health + " ms");
        assertTrue(metrics < 20, "/metrics median " + metrics + " ms");
    }

    @Test
    void adminCpuWorkChangesRuntimeValue() throws Exception {
        BackendApp app = start(0, 0, 0);
        HttpResponse<String> r = send(app, "POST", "/admin/cpu-work?ms=15");
        assertEquals(200, r.statusCode());
        JsonObject o = Json.parseObject(r.body());
        assertEquals("M", o.get("id").getAsString());
        assertEquals(15, o.get("cpuWorkMs").getAsInt());
        assertEquals(15, app.cpuWork().ms());
        long t0 = System.nanoTime();
        assertEquals(200, send(app, "GET", "/api/info").statusCode());
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(ms >= 15, "/api/info took " + ms + " ms");

        assertEquals(400, send(app, "POST", "/admin/cpu-work?ms=-1").statusCode());
        assertEquals(400, send(app, "POST", "/admin/cpu-work?ms=1001").statusCode());
        assertEquals(400, send(app, "POST", "/admin/cpu-work?ms=abc").statusCode());
        assertEquals(400, send(app, "POST", "/admin/cpu-work").statusCode());
        assertEquals(403, send(app, "POST", "/admin/cpu-work?ms=5", "X-Forwarded-For", "10.0.0.1").statusCode());
        assertEquals(15, app.cpuWork().ms());
        assertEquals(200, send(app, "POST", "/admin/cpu-work?ms=0").statusCode());
        assertEquals(0, app.cpuWork().ms());
    }

    @Test
    void metricsNotRestrictedByForwardedFor() throws Exception {
        BackendApp app = start(0, 0, 0);
        assertEquals(200, send(app, "GET", "/metrics", "X-Forwarded-For", "10.0.0.1").statusCode());
    }

    @Test
    void cpuWorkFlagParsing() {
        String[] base = {"--id", "B", "--port", "0"};
        assertEquals(0, BackendApp.parseArgs(base).cpuWorkMs());
        assertEquals(1000, BackendApp.parseArgs(concat(base, "--cpu-work-ms", "1000")).cpuWorkMs());
        assertEquals(20, BackendApp.parseArgs(concat(base, "--cpu-work-ms", "20")).cpuWorkMs());
        assertThrows(IllegalArgumentException.class, () -> BackendApp.parseArgs(concat(base, "--cpu-work-ms", "-1")));
        assertThrows(IllegalArgumentException.class, () -> BackendApp.parseArgs(concat(base, "--cpu-work-ms", "1001")));
        assertThrows(IllegalArgumentException.class, () -> BackendApp.parseArgs(concat(base, "--cpu-work-ms", "x")));
        assertThrows(IllegalArgumentException.class, () -> BackendApp.parseArgs(concat(base, "--cpu-work-ms")));
    }

    @Test
    void cpuWorkBusyLoopsForWallClockTime() {
        CpuWork w = new CpuWork(0);
        long before = w.sink();
        long t0 = System.nanoTime();
        w.run(10);
        assertTrue(System.nanoTime() - t0 >= 10_000_000L);
        assertNotEquals(before, w.sink());
        assertThrows(IllegalArgumentException.class, () -> w.ms(1001));
        assertThrows(IllegalArgumentException.class, () -> new CpuWork(-1));
    }

    private static String[] concat(String[] a, String... b) {
        String[] r = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }
}
