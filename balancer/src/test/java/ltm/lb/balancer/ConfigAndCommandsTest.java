package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;

import ltm.lb.balancer.admin.CommandHandler;
import ltm.lb.balancer.config.ConfigLoader;
import ltm.lb.balancer.config.ConfigValidator;
import ltm.lb.balancer.config.LbConfig;
import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendPool;
import ltm.lb.balancer.limit.RateLimiter;
import ltm.lb.balancer.strategy.RoundRobin;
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
        assertEquals("LEAST_CONNECTIONS", pool.strategy().name());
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
        assertEquals("NOT_SUPPORTED", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"add_backend\",\"params\":{\"backendId\":\"A\"}}")));
        assertEquals("NOT_SUPPORTED", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"remove_backend\",\"params\":{\"backendId\":\"A\"}}")));
        assertEquals("UNKNOWN_BACKEND", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"drain\",\"params\":{\"backendId\":\"Z\"}}")));
        assertEquals("BAD_REQUEST", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"drain\",\"params\":{}}")));
        assertEquals("UNKNOWN_BACKEND", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"undrain\",\"params\":{\"backendId\":\"Z\"}}")));
        assertEquals("BAD_REQUEST", errCode(cmd("{\"type\":\"command\",\"id\":\"x\",\"action\":\"undrain\"}")));
        assertTrue(events.isEmpty());
        assertEquals("ROUND_ROBIN", pool.strategy().name());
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
}
