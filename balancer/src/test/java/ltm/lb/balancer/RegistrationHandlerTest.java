package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;

import ltm.lb.balancer.admin.CommandHandler;
import ltm.lb.balancer.admin.RegistrationHandler;
import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendPool;
import ltm.lb.balancer.core.BackendStatus;
import ltm.lb.balancer.limit.RateLimiter;
import ltm.lb.balancer.strategy.RoundRobin;
import ltm.lb.common.util.FakeClock;
import ltm.lb.common.util.Json;
import ltm.lb.common.ws.WebSocketSession;

class RegistrationHandlerTest {
    final List<String> events = new ArrayList<>();
    final BackendPool pool = new BackendPool("default", List.of(new Backend("A", "h", 1, 1)), new RoundRobin());
    final CommandHandler commands = new CommandHandler(pool,
            new RateLimiter(new RateLimiter.Settings(true, 20, 10, true), new FakeClock()), (l, k, b, m, d) -> events.add(k));
    final RegistrationHandler handler = new RegistrationHandler(commands);
    final Map<String, Object> socket = new HashMap<>();

    static final String REG_D = "{\"type\":\"register\",\"id\":\"D\",\"host\":\"127.0.0.1\",\"port\":9004,\"weight\":2}";

    JsonObject send(String text) {
        String reply = handler.handleText(socket, text);
        assertNotNull(reply, "expected a reply for " + text);
        return Json.parseObject(reply);
    }

    @Test
    void registerAddsUnknownBackend() {
        JsonObject r = send(REG_D);
        assertEquals("registered", r.get("type").getAsString());
        assertEquals("D", r.get("id").getAsString());
        Backend d = pool.find("D").orElseThrow();
        assertEquals(BackendStatus.UNKNOWN, d.status());
        assertEquals(2, d.weight());
        assertFalse(d.draining());
        assertEquals(List.of("BACKEND_REGISTERED"), events);
    }

    @Test
    void registerConflictAndInvalid() {
        send(REG_D);
        JsonObject r = send("{\"type\":\"register\",\"id\":\"D\",\"host\":\"127.0.0.1\",\"port\":9999}");
        assertEquals("error", r.get("type").getAsString());
        assertEquals("CONFLICT", r.get("code").getAsString());
        assertTrue(r.has("message"));
        assertEquals("CONFLICT", send("{\"type\":\"register\",\"id\":\"A\",\"host\":\"x\",\"port\":5}").get("code").getAsString());
        assertEquals("INVALID_VALUE", send("{\"type\":\"register\",\"id\":\"bad id\",\"host\":\"h\",\"port\":5}").get("code").getAsString());
        assertEquals("INVALID_VALUE", send("{\"type\":\"register\",\"id\":\"E\",\"host\":\"h\",\"port\":70000}").get("code").getAsString());
        assertEquals("BAD_REQUEST", send("{\"type\":\"register\",\"host\":\"h\",\"port\":5}").get("code").getAsString());
        assertEquals(2, pool.all().size());
    }

    @Test
    void deregisterDrainsAndRemovesWhenIdle() {
        send(REG_D);
        Backend d = pool.find("D").orElseThrow();
        d.activeRequests().incrementAndGet();
        assertNull(handler.handleText(socket, "{\"type\":\"deregister\"}"));
        assertTrue(d.draining());
        assertTrue(pool.removeIdle().isEmpty());
        assertTrue(pool.find("D").isPresent());
        d.activeRequests().decrementAndGet();
        assertEquals(List.of(d), pool.removeIdle());
        assertTrue(pool.find("D").isEmpty());
    }

    @Test
    void deregisterWithoutRegisterIsBadRequest() {
        JsonObject r = send("{\"type\":\"deregister\"}");
        assertEquals("error", r.get("type").getAsString());
        assertEquals("BAD_REQUEST", r.get("code").getAsString());
        assertFalse(pool.find("A").orElseThrow().draining());
    }

    @Test
    void closingSocketKeepsBackend() {
        WebSocketSession session = new WebSocketSession("s1", null, InputStream.nullInputStream(), OutputStream.nullOutputStream(), true, 1024);
        assertNotNull(handler.handleText(session.attributes(), REG_D));
        handler.onClose(session);
        Backend d = pool.find("D").orElseThrow();
        assertFalse(d.draining());
        assertEquals(BackendStatus.UNKNOWN, d.status());
        assertTrue(pool.removeIdle().isEmpty());
        assertTrue(pool.find("D").isPresent());
    }

    @Test
    void metricsProducesNoReply() {
        assertNull(handler.handleText(socket, "{\"type\":\"metrics\",\"requestCount\":4,\"activeWsClients\":1}"));
        assertNull(handler.handleText(socket, "{\"type\":\"metrics\"}"));
    }

    @Test
    void unknownOrBrokenMessagesAreBadRequest() {
        for (String m : new String[] {"{\"type\":\"explode\"}", "{}", "{\"type\":5}", "{not json", "[1,2]", "\"x\"", ""}) {
            JsonObject r = send(m);
            assertEquals("error", r.get("type").getAsString(), m);
            assertEquals("BAD_REQUEST", r.get("code").getAsString(), m);
        }
        // handler still works afterwards
        assertEquals("registered", send(REG_D).get("type").getAsString());
    }
}
