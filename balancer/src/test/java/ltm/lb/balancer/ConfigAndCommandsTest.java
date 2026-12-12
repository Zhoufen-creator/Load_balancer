package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;

import ltm.lb.balancer.admin.CommandHandler;
import ltm.lb.balancer.config.ConfigLoader;
import ltm.lb.balancer.config.ConfigValidator;
import ltm.lb.balancer.config.LbConfig;
import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendPool;
import ltm.lb.balancer.core.BackendStatus;
import ltm.lb.balancer.core.EventSink;
import ltm.lb.balancer.health.HealthChecker;
import ltm.lb.balancer.health.HealthProbe;
import ltm.lb.balancer.limit.RateLimiter;
import ltm.lb.balancer.strategy.DynamicWeightedScoring;
import ltm.lb.balancer.strategy.RoundRobin;
import ltm.lb.balancer.strategy.ScoringSettings;
import ltm.lb.common.util.FakeClock;
import ltm.lb.common.util.Json;

class ConfigAndCommandsTest {
    @Test
    void validatorReportsAllErrors() {
        LbConfig c = new LbConfig();
        c.algorithm = "RANDOM";
        c.backends.add(new LbConfig.BackendDef("A", "127.0.0.1", 9001, 1));
        c.backends.add(new LbConfig.BackendDef("A", "127.0.0.1", 70000, 1));
        c.healthCheck.timeoutMs = 3000;
        List<String> e = ConfigValidator.validate(c);
        assertTrue(e.stream().anyMatch(s -> s.contains("duplicate backend id")), e.toString());
        assertTrue(e.stream().anyMatch(s -> s.contains("port must be 1..65535")), e.toString());
        assertTrue(e.stream().anyMatch(s -> s.contains("algorithm")), e.toString());
        assertTrue(e.stream().anyMatch(s -> s.contains("timeoutMs")), e.toString());
        assertEquals(4, e.size(), e.toString());
    }

    @Test
    void shippedConfigsAreValid() throws Exception {
        for (String f : new String[] {"lb.json", "lb-demo.json"}) {
            LbConfig c = ConfigLoader.load(Path.of("..", "config", f));
            assertEquals(3, c.backends.size());
        }
        LbConfig demo = ConfigLoader.load(Path.of("..", "config", "lb-demo.json"));
        assertEquals(10.0, demo.rateLimit.capacity);
        assertEquals(5000, demo.timeouts.backendReadMs);
    }

    @Test
    void backendPoolDefaultsToDisabled() throws Exception {
        assertFalse(new LbConfig().backendPool.enabled);
        for (String f : new String[] {"lb.json", "lb-demo.json"}) {
            LbConfig c = ConfigLoader.load(Path.of("..", "config", f));
            assertFalse(c.backendPool.enabled, f);
        }
        String backends = "\"backends\":[{\"id\":\"A\",\"host\":\"127.0.0.1\",\"port\":9001}]";
        assertFalse(ConfigLoader.parse("{" + backends + "}").backendPool.enabled);
        assertFalse(ConfigLoader.parse("{" + backends + ",\"backendPool\":{}}").backendPool.enabled);
        assertTrue(ConfigLoader.parse("{" + backends + ",\"backendPool\":{\"enabled\":true}}").backendPool.enabled);
    }

    @Test
    void backendPoolNullIsRejected() {
        LbConfig c = new LbConfig();
        c.backends.add(new LbConfig.BackendDef("A", "127.0.0.1", 9001, 1));
        assertTrue(ConfigValidator.validate(c).isEmpty(), ConfigValidator.validate(c).toString());
        c.backendPool = null;
        assertEquals(List.of("config sections must not be null"), ConfigValidator.validate(c));
        String backends = "\"backends\":[{\"id\":\"A\",\"host\":\"127.0.0.1\",\"port\":9001}]";
        assertThrows(ConfigLoader.ConfigException.class, () -> ConfigLoader.parse("{" + backends + ",\"backendPool\":null}"));
    }

    private static final String ONE_BACKEND = "\"backends\":[{\"id\":\"A\",\"host\":\"127.0.0.1\",\"port\":9001}]";

    @Test
    void metricsAndScoringDefaultsWhenMissing() throws Exception {
        LbConfig c = ConfigLoader.parse("{" + ONE_BACKEND + "}");
        assertTrue(c.metrics.enabled);
        assertEquals("/metrics", c.metrics.path);
        assertEquals(1000, c.metrics.intervalMs);
        assertEquals(500, c.metrics.timeoutMs);
        assertEquals(0.3, c.metrics.ewmaAlpha, 1e-9);
        assertEquals(0.35, c.scoring.weights.cpu, 1e-9);
        assertEquals(0.15, c.scoring.weights.mem, 1e-9);
        assertEquals(0.30, c.scoring.weights.load, 1e-9);
        assertEquals(0.20, c.scoring.weights.latency, 1e-9);
        assertEquals("P2C", c.scoring.selection);
        assertEquals(200, c.scoring.latencyRefMs, 1e-9);
        assertEquals(8, c.scoring.defaultCapacity, 1e-9);
        assertEquals(0.90, c.scoring.memGuard, 1e-9);
        assertEquals(3000, c.scoring.metricStaleMs);
        assertEquals(10000, c.scoring.latencyStaleMs);
        LbConfig partial = ConfigLoader.parse("{" + ONE_BACKEND + ",\"scoring\":{\"selection\":\"BEST\"}}");
        assertEquals("BEST", partial.scoring.selection);
        assertEquals(0.35, partial.scoring.weights.cpu, 1e-9);
    }

    @Test
    void weightsAreNormalizedOnLoad() throws Exception {
        LbConfig c = ConfigLoader.parse("{" + ONE_BACKEND
                + ",\"scoring\":{\"weights\":{\"cpu\":2,\"mem\":1,\"load\":2,\"latency\":1}}}");
        assertEquals(1.0 / 3, c.scoring.weights.cpu, 0.001);
        assertEquals(1.0 / 6, c.scoring.weights.mem, 0.001);
        assertEquals(1.0 / 3, c.scoring.weights.load, 0.001);
        assertEquals(1.0 / 6, c.scoring.weights.latency, 0.001);
        double[] n = LbConfig.Weights.normalize(2, 1, 2, 1);
        assertEquals(1.0, n[0] + n[1] + n[2] + n[3], 1e-9);
        assertThrows(IllegalArgumentException.class, () -> LbConfig.Weights.normalize(0, 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> LbConfig.Weights.normalize(1, -1, 1, 1));
    }

    @Test
    void invalidWeightsAreRejected() {
        for (String w : new String[] {"{\"cpu\":0,\"mem\":0,\"load\":0,\"latency\":0}",
                "{\"cpu\":1,\"mem\":-0.5,\"load\":1,\"latency\":1}"}) {
            ConfigLoader.ConfigException ex = assertThrows(ConfigLoader.ConfigException.class,
                    () -> ConfigLoader.parse("{" + ONE_BACKEND + ",\"scoring\":{\"weights\":" + w + "}}"));
            assertTrue(ex.problems().stream().anyMatch(s -> s.contains("scoring.weights")), ex.problems().toString());
        }
    }

    @Test
    void validatorReportsAllMetricsAndScoringErrorsAtOnce() {
        LbConfig c = new LbConfig();
        c.backends.add(new LbConfig.BackendDef("A", "127.0.0.1", 9001, 1));
        c.metrics.intervalMs = 100;
        c.metrics.timeoutMs = 100;
        c.metrics.ewmaAlpha = 0;
        c.scoring.weights = new LbConfig.Weights(0, 0, 0, 0);
        c.scoring.selection = "RANDOM";
        c.scoring.latencyRefMs = 0;
        c.scoring.defaultCapacity = 0.5;
        c.scoring.memGuard = 1.5;
        c.scoring.metricStaleMs = 100;
        c.scoring.latencyStaleMs = 0;
        List<String> e = ConfigValidator.validate(c);
        for (String k : new String[] {"metrics.intervalMs", "metrics.timeoutMs", "metrics.ewmaAlpha", "scoring.weights",
                "scoring.selection", "scoring.latencyRefMs", "scoring.defaultCapacity", "scoring.memGuard",
                "scoring.metricStaleMs", "scoring.latencyStaleMs"}) {
            assertTrue(e.stream().anyMatch(s -> s.contains(k)), k + " missing in " + e);
        }
        assertEquals(10, e.size(), e.toString());
        c.metrics.intervalMs = 20000;
        c.metrics.timeoutMs = 500;
        c.metrics.ewmaAlpha = 1.5;
        c.scoring.metricStaleMs = 30000;
        e = ConfigValidator.validate(c);
        assertTrue(e.stream().anyMatch(s -> s.contains("metrics.intervalMs")), e.toString());
        assertTrue(e.stream().anyMatch(s -> s.contains("metrics.ewmaAlpha")), e.toString());
        c.metrics = null;
        assertEquals(List.of("config sections must not be null"), ConfigValidator.validate(c));
    }

    @Test
    void shippedConfigsHaveMetricsAndScoring() throws Exception {
        for (String f : new String[] {"lb.json", "lb-demo.json"}) {
            LbConfig c = ConfigLoader.load(Path.of("..", "config", f));
            assertEquals("DYNAMIC_WEIGHTED_SCORING", c.algorithm, f);
            assertEquals("/metrics", c.metrics.path, f);
            assertEquals(1000, c.metrics.intervalMs, f);
            assertEquals("P2C", c.scoring.selection, f);
            assertEquals(1.0, c.scoring.weights.cpu + c.scoring.weights.mem + c.scoring.weights.load
                    + c.scoring.weights.latency, 1e-9, f);
        }
    }

    @Test
    void invalidJson() {
        assertThrows(ConfigLoader.ConfigException.class, () -> ConfigLoader.parse("{not json"));
    }

    record Ev(String kind, Map<String, Object> data) {
    }

    final List<Ev> events = new ArrayList<>();
    final BackendPool pool = new BackendPool("default",
            List.of(new Backend("A", "h", 1, 1), new Backend("B", "h", 2, 1)), new RoundRobin());
    final RateLimiter rl = new RateLimiter(new RateLimiter.Settings(true, 20, 10, true), new FakeClock());
    final CommandHandler h = new CommandHandler(pool, rl, (l, k, b, m, d) -> events.add(new Ev(k, d)));

    Map<String, Object> cmd(String json) {
        JsonObject o = Json.parseObject(json);
        return h.handle(o);
    }

    @SuppressWarnings("unchecked")
    static String errCode(Map<String, Object> ack) {
        return (String) ((Map<String, Object>) ack.get("error")).get("code");
    }

    @Test
    void validCommands() {
        Map<String, Object> a = cmd("{\"type\":\"command\",\"id\":\"c-1\",\"action\":\"set_algorithm\",\"params\":{\"algorithm\":\"LEAST_CONNECTIONS\"}}");
        assertEquals(true, a.get("ok"));
        assertEquals("c-1", a.get("id"));
        assertEquals("LEAST_ACTIVE_REQUESTS", pool.strategy().name());
        assertEquals("ALGORITHM_CHANGED", events.get(0).kind());
        assertEquals("ROUND_ROBIN", events.get(0).data().get("from"));

        a = cmd("{\"type\":\"command\",\"id\":\"c-2\",\"action\":\"set_weight\",\"params\":{\"backendId\":\"A\",\"weight\":3}}");
        assertEquals(true, a.get("ok"));
        assertEquals(3, pool.find("A").orElseThrow().weight());
        assertEquals("WEIGHT_CHANGED", events.get(1).kind());

        a = cmd("{\"type\":\"command\",\"id\":\"c-3\",\"action\":\"set_rate_limit\",\"params\":{\"capacity\":5,\"exemptLoopback\":false}}");
        assertEquals(true, a.get("ok"));
        assertEquals(5.0, rl.settings().capacity());
        assertEquals(false, rl.settings().exemptLoopback());
        assertEquals(10.0, rl.settings().refillPerSecond());
        assertEquals("RATE_LIMIT_CHANGED", events.get(2).kind());
    }

    @Test
    void invalidCommands() {
        assertEquals("UNKNOWN_ACTION", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"explode\"}")));
        assertEquals("UNKNOWN_BACKEND", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"set_weight\",\"params\":{\"backendId\":\"Z\",\"weight\":2}}")));
        assertEquals("INVALID_VALUE", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"set_weight\",\"params\":{\"backendId\":\"A\",\"weight\":101}}")));
        assertEquals("INVALID_VALUE", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"set_algorithm\",\"params\":{\"algorithm\":\"RANDOM\"}}")));
        assertEquals("INVALID_VALUE", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"set_rate_limit\",\"params\":{\"capacity\":-1}}")));
        assertEquals("BAD_REQUEST", errCode(cmd("{\"type\":\"command\",\"action\":\"set_algorithm\"}")));
        assertEquals("UNKNOWN_ACTION", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"add_pool\",\"params\":{\"backendId\":\"A\"}}")));
        assertEquals("UNKNOWN_BACKEND", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"remove_backend\",\"params\":{\"backendId\":\"Z\"}}")));
        assertEquals("BAD_REQUEST", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"remove_backend\",\"params\":{}}")));
        assertEquals("UNKNOWN_BACKEND", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"drain\",\"params\":{\"backendId\":\"Z\"}}")));
        assertEquals("BAD_REQUEST", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"drain\",\"params\":{}}")));
        assertEquals("UNKNOWN_BACKEND", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"undrain\",\"params\":{\"backendId\":\"Z\"}}")));
        assertEquals("BAD_REQUEST", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"undrain\"}")));
        assertTrue(events.isEmpty());
        assertEquals("ROUND_ROBIN", pool.strategy().name());
    }

    static String scoringCmd(String action, String params) {
        return "{\"type\":\"command\",\"id\":\"s\",\"action\":\"" + action + "\",\"params\":" + params + "}";
    }

    @SuppressWarnings("unchecked")
    @Test
    void setScoringWeightsNormalizesAndEmits() {
        Map<String, Object> a = cmd(scoringCmd("set_scoring_weights", "{\"cpu\":2,\"mem\":1,\"load\":2,\"latency\":1}"));
        assertEquals(true, a.get("ok"), a.toString());
        Map<String, Object> r = (Map<String, Object>) a.get("result");
        assertEquals(0.333, (double) r.get("cpu"), 1e-9);
        assertEquals(0.167, (double) r.get("mem"), 1e-9);
        assertEquals(0.333, (double) r.get("load"), 1e-9);
        assertEquals(0.167, (double) r.get("latency"), 1e-9);
        ScoringSettings s = h.scoring().get();
        assertEquals(1.0 / 3, s.wCpu(), 1e-9);
        assertEquals(1.0 / 6, s.wLatency(), 1e-9);
        assertEquals(1, events.size());
        assertEquals("SCORING_CHANGED", events.get(0).kind());
        assertEquals(r, events.get(0).data().get("weights"));
        assertEquals("P2C", events.get(0).data().get("selection"));
    }

    @Test
    void setScoringWeightsRejectsBadInput() {
        ScoringSettings before = h.scoring().get();
        assertEquals("BAD_REQUEST", errCode(cmd(scoringCmd("set_scoring_weights", "{\"cpu\":1,\"mem\":1,\"load\":1}"))));
        assertEquals("BAD_REQUEST", errCode(cmd(scoringCmd("set_scoring_weights", "{}"))));
        assertEquals("INVALID_VALUE", errCode(cmd(scoringCmd("set_scoring_weights", "{\"cpu\":-1,\"mem\":1,\"load\":1,\"latency\":1}"))));
        assertEquals("INVALID_VALUE", errCode(cmd(scoringCmd("set_scoring_weights", "{\"cpu\":0,\"mem\":0,\"load\":0,\"latency\":0}"))));
        assertEquals("INVALID_VALUE", errCode(cmd(scoringCmd("set_scoring_weights", "{\"cpu\":\"x\",\"mem\":1,\"load\":1,\"latency\":1}"))));
        assertTrue(events.isEmpty());
        assertEquals(before, h.scoring().get());
    }

    @SuppressWarnings("unchecked")
    @Test
    void setScoringSelection() {
        Map<String, Object> a = cmd(scoringCmd("set_scoring_selection", "{\"selection\":\"BEST\"}"));
        assertEquals(true, a.get("ok"), a.toString());
        assertEquals("BEST", ((Map<String, Object>) a.get("result")).get("selection"));
        assertEquals(ScoringSettings.Selection.BEST, h.scoring().get().selection());
        assertEquals("SCORING_CHANGED", events.get(0).kind());
        assertEquals("BEST", events.get(0).data().get("selection"));
        Map<String, Object> w = (Map<String, Object>) events.get(0).data().get("weights");
        assertEquals(0.35, (double) w.get("cpu"), 1e-9);

        assertEquals("INVALID_VALUE", errCode(cmd(scoringCmd("set_scoring_selection", "{\"selection\":\"RANDOM\"}"))));
        assertEquals("INVALID_VALUE", errCode(cmd(scoringCmd("set_scoring_selection", "{\"selection\":3}"))));
        assertEquals("BAD_REQUEST", errCode(cmd(scoringCmd("set_scoring_selection", "{}"))));
        assertEquals(1, events.size());
        assertEquals(ScoringSettings.Selection.BEST, h.scoring().get().selection());
    }

    @Test
    void scoringCommandsApplyToRunningDws() {
        Map<String, Object> a = cmd(scoringCmd("set_algorithm", "{\"algorithm\":\"DYNAMIC_WEIGHTED_SCORING\"}"));
        assertEquals(true, a.get("ok"), a.toString());
        DynamicWeightedScoring dws = (DynamicWeightedScoring) pool.strategy();
        assertTrue(dws.settings() == h.scoring(), "DWS shares the handler's settings reference");
        cmd(scoringCmd("set_scoring_selection", "{\"selection\":\"BEST\"}"));
        assertEquals(ScoringSettings.Selection.BEST, dws.settings().get().selection());
        cmd(scoringCmd("set_scoring_weights", "{\"cpu\":0,\"mem\":0,\"load\":1,\"latency\":0}"));
        assertEquals(1.0, dws.settings().get().wLoad(), 1e-9);
    }

    @Test
    void configAcceptsDynamicWeightedScoring() {
        LbConfig c = new LbConfig();
        c.algorithm = "DYNAMIC_WEIGHTED_SCORING";
        c.backends.add(new LbConfig.BackendDef("A", "127.0.0.1", 9001, 1));
        assertEquals(List.of(), ConfigValidator.validate(c));
    }

    @SuppressWarnings("unchecked")
    @Test
    void drainAndUndrain() {
        Backend a = pool.find("A").orElseThrow();
        Backend b = pool.find("B").orElseThrow();
        a.status(ltm.lb.balancer.core.BackendStatus.UP);
        b.status(ltm.lb.balancer.core.BackendStatus.UP);
        assertEquals(2, pool.eligible().size());

        Map<String, Object> ack = cmd("{\"type\":\"command\",\"id\":\"d-1\",\"action\":\"drain\",\"params\":{\"backendId\":\"A\"}}");
        assertEquals(true, ack.get("ok"));
        Map<String, Object> res = (Map<String, Object>) ack.get("result");
        assertEquals("A", res.get("backendId"));
        assertEquals(true, res.get("draining"));
        assertTrue(a.draining());
        assertEquals(1, events.size());
        assertEquals("BACKEND_DRAINING", events.get(0).kind());
        assertTrue(events.get(0).data().isEmpty());
        // health status untouched, but never eligible / selected while draining
        assertEquals(ltm.lb.balancer.core.BackendStatus.UP, a.status());
        assertEquals(List.of(b), pool.eligible());
        for (int i = 0; i < 20; i++) {
            assertEquals(b, pool.select(null, null).orElseThrow());
        }

        // repeated drain: ack ok, no second event
        ack = cmd("{\"type\":\"command\",\"id\":\"d-2\",\"action\":\"drain\",\"params\":{\"backendId\":\"A\"}}");
        assertEquals(true, ack.get("ok"));
        assertEquals(true, ((Map<String, Object>) ack.get("result")).get("draining"));
        assertEquals(1, events.size());

        ack = cmd("{\"type\":\"command\",\"id\":\"u-1\",\"action\":\"undrain\",\"params\":{\"backendId\":\"A\"}}");
        assertEquals(true, ack.get("ok"));
        assertEquals(false, ((Map<String, Object>) ack.get("result")).get("draining"));
        assertEquals(false, a.draining());
        assertEquals(2, events.size());
        assertEquals("BACKEND_UNDRAINED", events.get(1).kind());
        assertEquals(2, pool.eligible().size());

        // undrain when not draining: ack ok, no event
        ack = cmd("{\"type\":\"command\",\"id\":\"u-2\",\"action\":\"undrain\",\"params\":{\"backendId\":\"A\"}}");
        assertEquals(true, ack.get("ok"));
        assertEquals(2, events.size());
    }

    @Test
    void drainKeepsTunnelsOpen() {
        Backend a = pool.find("A").orElseThrow();
        boolean[] closed = {false};
        a.registerTunnel(() -> closed[0] = true);
        cmd("{\"type\":\"command\",\"id\":\"d-1\",\"action\":\"drain\",\"params\":{\"backendId\":\"A\"}}");
        assertEquals(false, closed[0]);
        assertEquals(ltm.lb.balancer.core.BackendStatus.UNKNOWN, a.status());
    }

    static String addCmd(String params) {
        return "{\"type\":\"command\",\"id\":\"a\",\"action\":\"add_backend\",\"params\":" + params + "}";
    }

    @SuppressWarnings("unchecked")
    @Test
    void addBackend() {
        Map<String, Object> ack = cmd(addCmd("{\"id\":\"D\",\"host\":\"127.0.0.1\",\"port\":9004,\"weight\":3}"));
        assertEquals(true, ack.get("ok"), ack.toString());
        Map<String, Object> res = (Map<String, Object>) ack.get("result");
        assertEquals("D", res.get("backendId"));
        assertEquals("UNKNOWN", res.get("status"));
        Backend d = pool.find("D").orElseThrow();
        assertEquals(BackendStatus.UNKNOWN, d.status());
        assertEquals("127.0.0.1", d.host());
        assertEquals(9004, d.port());
        assertEquals(3, d.weight());
        assertEquals(3, pool.all().size());
        assertFalse(pool.eligible().contains(d));
        assertEquals(1, events.size());
        assertEquals("BACKEND_REGISTERED", events.get(0).kind());
        assertEquals(Map.of("host", "127.0.0.1", "port", 9004, "weight", 3), events.get(0).data());

        // weight defaults to 1
        assertEquals(true, cmd(addCmd("{\"id\":\"E_2-x\",\"host\":\"h\",\"port\":1}")).get("ok"));
        assertEquals(1, pool.find("E_2-x").orElseThrow().weight());
        assertEquals(2, events.size());

        // same id, host and port: ok, unchanged, no event
        ack = cmd(addCmd("{\"id\":\"D\",\"host\":\"127.0.0.1\",\"port\":9004,\"weight\":7}"));
        assertEquals(true, ack.get("ok"), ack.toString());
        assertEquals(3, pool.find("D").orElseThrow().weight());
        assertEquals(4, pool.all().size());
        assertEquals(2, events.size());

        // same id, different host or port: CONFLICT
        assertEquals("CONFLICT", errCode(cmd(addCmd("{\"id\":\"D\",\"host\":\"127.0.0.2\",\"port\":9004}"))));
        assertEquals("CONFLICT", errCode(cmd(addCmd("{\"id\":\"D\",\"host\":\"127.0.0.1\",\"port\":9005}"))));
        assertEquals("CONFLICT", errCode(cmd(addCmd("{\"id\":\"A\",\"host\":\"h\",\"port\":9}"))));
        assertEquals(4, pool.all().size());
        assertEquals(2, events.size());
    }

    @Test
    void addBackendInvalid() {
        String[] invalid = {
            "{\"id\":\"bad id\",\"host\":\"h\",\"port\":9004}",
            "{\"id\":\"\",\"host\":\"h\",\"port\":9004}",
            "{\"id\":\"ABCDEFGHIJKLMNOPQ\",\"host\":\"h\",\"port\":9004}",
            "{\"id\":\"D.1\",\"host\":\"h\",\"port\":9004}",
            "{\"id\":\"D\",\"host\":\"\",\"port\":9004}",
            "{\"id\":\"D\",\"host\":\"h\",\"port\":0}",
            "{\"id\":\"D\",\"host\":\"h\",\"port\":65536}",
            "{\"id\":\"D\",\"host\":\"h\",\"port\":\"x\"}",
            "{\"id\":\"D\",\"host\":\"h\",\"port\":9004.5}",
            "{\"id\":\"D\",\"host\":\"h\",\"port\":9004,\"weight\":0}",
            "{\"id\":\"D\",\"host\":\"h\",\"port\":9004,\"weight\":101}",
        };
        for (String p : invalid) {
            assertEquals("INVALID_VALUE", errCode(cmd(addCmd(p))), p);
        }
        String[] missing = {
            "{\"host\":\"h\",\"port\":9004}",
            "{\"id\":\"D\",\"port\":9004}",
            "{\"id\":\"D\",\"host\":\"h\"}",
            "{}",
        };
        for (String p : missing) {
            assertEquals("BAD_REQUEST", errCode(cmd(addCmd(p))), p);
        }
        // boundaries are accepted
        assertEquals(true, cmd(addCmd("{\"id\":\"ABCDEFGHIJKLMNOP\",\"host\":\"h\",\"port\":65535,\"weight\":100}")).get("ok"));
        assertEquals(true, cmd(addCmd("{\"id\":\"q\",\"host\":\"h\",\"port\":1,\"weight\":1}")).get("ok"));
        assertEquals(4, pool.all().size());
    }

    @SuppressWarnings("unchecked")
    @Test
    void removeBackendWaitsForIdle() {
        Backend a = pool.find("A").orElseThrow();
        a.status(BackendStatus.UP);
        a.activeRequests().incrementAndGet();
        a.activeTunnels().incrementAndGet();

        Map<String, Object> ack = cmd("{\"type\":\"command\",\"id\":\"r-1\",\"action\":\"remove_backend\",\"params\":{\"backendId\":\"A\"}}");
        assertEquals(true, ack.get("ok"), ack.toString());
        assertEquals(true, ((Map<String, Object>) ack.get("result")).get("draining"));
        assertTrue(a.draining());
        assertTrue(pool.isPendingRemoval(a));
        assertFalse(pool.eligible().contains(a));
        assertEquals(1, events.size());
        assertEquals("BACKEND_DRAINING", events.get(0).kind());

        // repeated remove: ok, no second BACKEND_DRAINING
        assertEquals(true, cmd("{\"type\":\"command\",\"id\":\"r-2\",\"action\":\"remove_backend\",\"params\":{\"backendId\":\"A\"}}").get("ok"));
        assertEquals(1, events.size());

        EventSink sink = (l, k, b, m, d) -> events.add(new Ev(k, d));
        assertTrue(LoadBalancer.removeIdleBackends(pool, sink).isEmpty());
        assertTrue(pool.all().contains(a));
        a.activeRequests().decrementAndGet();
        assertTrue(LoadBalancer.removeIdleBackends(pool, sink).isEmpty());
        assertTrue(pool.all().contains(a));
        a.activeTunnels().decrementAndGet();
        assertEquals(List.of(a), LoadBalancer.removeIdleBackends(pool, sink));
        assertFalse(pool.all().contains(a));
        assertTrue(pool.find("A").isEmpty());
        assertFalse(pool.isPendingRemoval(a));
        assertEquals(2, events.size());
        assertEquals("BACKEND_REMOVED", events.get(1).kind());
        assertEquals(Map.of("host", "h", "port", 1, "weight", 1), events.get(1).data());
        assertTrue(LoadBalancer.removeIdleBackends(pool, sink).isEmpty());
        assertEquals(2, events.size());

        assertEquals("UNKNOWN_BACKEND", errCode(cmd("{\"type\":\"command\",\"id\":\"r-3\",\"action\":\"remove_backend\",\"params\":{\"backendId\":\"A\"}}")));
        // id is free again
        assertEquals(true, cmd(addCmd("{\"id\":\"A\",\"host\":\"other\",\"port\":5}")).get("ok"));
        assertEquals(BackendStatus.UNKNOWN, pool.find("A").orElseThrow().status());
        assertFalse(pool.find("A").orElseThrow().draining());
    }

    @Test
    void addedBackendIsProbedAndRemovedIsNot() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/health", ex -> {
            hits.incrementAndGet();
            byte[] body = "ok".getBytes();
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream o = ex.getResponseBody()) {
                o.write(body);
            } catch (IOException ignored) {
                // client gone
            }
        });
        srv.start();
        BackendPool p = new BackendPool("default", List.of(), new RoundRobin());
        List<Ev> evs = new java.util.concurrent.CopyOnWriteArrayList<>();
        EventSink sink = (l, k, b, m, d) -> evs.add(new Ev(k, d));
        HealthChecker hc = new HealthChecker(p, new HealthProbe("/health", 1000), 2, 2, sink);
        CommandHandler ch = new CommandHandler(p, rl, sink);
        try {
            int port = srv.getAddress().getPort();
            Map<String, Object> ack = ch.handle(Json.parseObject(addCmd("{\"id\":\"N\",\"host\":\"127.0.0.1\",\"port\":" + port + "}")));
            assertEquals(true, ack.get("ok"), ack.toString());
            Backend n = p.find("N").orElseThrow();
            waitFor(() -> n.status() == BackendStatus.UP);
            assertTrue(hits.get() >= 1);
            waitFor(() -> evs.stream().anyMatch(e -> e.kind().equals("BACKEND_UP")));
            assertEquals(List.of(n), p.eligible());

            ch.handle(Json.parseObject("{\"type\":\"command\",\"id\":\"r\",\"action\":\"remove_backend\",\"params\":{\"backendId\":\"N\"}}"));
            assertEquals(List.of(n), LoadBalancer.removeIdleBackends(p, sink));
            assertTrue(p.all().isEmpty());
            Thread.sleep(200);
            int before = hits.get();
            hc.runRound();
            hc.probeNow(n);
            n.recordPassiveFailure();
            Thread.sleep(300);
            assertEquals(before, hits.get());
        } finally {
            hc.stop();
            srv.stop(0);
        }
    }

    static void waitFor(java.util.function.BooleanSupplier c) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (!c.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("condition not met in 5 s");
            }
            Thread.sleep(10);
        }
    }
}
