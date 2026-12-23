package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Test;

import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendPool;
import ltm.lb.balancer.core.BackendStatus;
import ltm.lb.balancer.proxy.BackendConnectionPool;
import ltm.lb.balancer.proxy.ClientConnection;
import ltm.lb.balancer.proxy.HeaderRewriter;
import ltm.lb.balancer.strategy.Strategies;
import ltm.lb.common.http.BodyFraming;
import ltm.lb.common.http.Headers;
import ltm.lb.common.http.HttpHeadReader;
import ltm.lb.common.http.HttpRequestHead;
import ltm.lb.common.http.HttpResponseHead;
import ltm.lb.common.util.Clock;
import ltm.lb.common.util.Ids;

class HeaderRewriterTest {
    @Test
    void forwardedProtocolComesFromListenerEvenForUpgrade() throws IOException {
        for (boolean upgrade : new boolean[]{true, false}) {
            for (boolean secure : new boolean[]{true, false}) {
                var head = req("X-Forwarded-Proto: spoof\r\nX-Forwarded-Proto: other\r\n");
                var forwarded = rw.forRequest(head, "127.0.0.1", "r1", upgrade, false, secure);
                assertEquals(List.of(secure ? "https" : "http"), forwarded.headers().getAll("X-Forwarded-Proto"));
            }
        }
    }

    final HeaderRewriter rw = new HeaderRewriter(new Ids());

    static HttpRequestHead req(String headers) throws IOException {
        return HttpHeadReader.parseRequest(("GET / HTTP/1.1\r\nHost: lb:8080\r\n" + headers + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
    }

    @Test
    void forwardedFor() throws IOException {
        Headers h = rw.forRequest(req(""), "1.2.3.4", "r1", false).headers();
        assertEquals("1.2.3.4", h.get("X-Forwarded-For"));
        assertEquals("http", h.get("X-Forwarded-Proto"));
        assertEquals("lb:8080", h.get("X-Forwarded-Host"));
        assertEquals("lb:8080", h.get("Host"));
        assertEquals("r1", h.get("X-Request-Id"));
        assertEquals("close", h.get("Connection"));
        Headers h2 = rw.forRequest(req("X-Forwarded-For: 9.9.9.9\r\n"), "1.2.3.4", "r1", false).headers();
        assertEquals("9.9.9.9, 1.2.3.4", h2.get("X-Forwarded-For"));
    }

    @Test
    void hopByHopRemovedTransferEncodingKept() throws IOException {
        Headers h = rw.forRequest(req("Connection: keep-alive, X-Custom\r\nKeep-Alive: 5\r\nProxy-Connection: x\r\nTE: trailers\r\n"
                + "Trailer: X\r\nUpgrade: foo\r\nX-Custom: 1\r\nTransfer-Encoding: chunked\r\nX-Keep: y\r\n"), "1.1.1.1", "r", false).headers();
        for (String n : new String[] {"Keep-Alive", "Proxy-Connection", "TE", "Trailer", "Upgrade", "X-Custom"}) {
            assertNull(h.get(n), n);
        }
        assertEquals("close", h.get("Connection"));
        assertEquals("chunked", h.get("Transfer-Encoding"));
        assertEquals("y", h.get("X-Keep"));
    }

    @Test
    void requestIdKeptOrGenerated() throws IOException {
        assertEquals("abc-123", rw.requestId(req("X-Request-Id: abc-123\r\n")));
        String gen = rw.requestId(req("X-Request-Id: bad id!\r\n"));
        assertNotEquals("bad id!", gen);
        assertTrue(gen.matches("[0-9a-f]{8}"));
        assertTrue(rw.requestId(req("")).matches("[0-9a-f]{8}"));
    }

    @Test
    void websocketHandshakeKeepsUpgrade() throws IOException {
        Headers h = rw.forRequest(req("Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: k\r\nSec-WebSocket-Version: 13\r\n"),
                "1.1.1.1", "r", true).headers();
        assertEquals("websocket", h.get("Upgrade"));
        assertEquals("Upgrade", h.get("Connection"));
        assertEquals("k", h.get("Sec-WebSocket-Key"));
        assertEquals("13", h.get("Sec-WebSocket-Version"));
    }

    @Test
    void h2cUpgradeRemoved() throws IOException {
        Headers h = rw.forRequest(req("Upgrade: h2c\r\nHTTP2-Settings: AAA\r\nConnection: Upgrade, HTTP2-Settings\r\n"), "1.1.1.1", "r", false).headers();
        assertNull(h.get("Upgrade"));
        assertNull(h.get("HTTP2-Settings"));
        assertEquals("close", h.get("Connection"));
    }

    @Test
    void responseRewrite() throws IOException {
        HttpResponseHead r = HttpHeadReader.parseResponse("HTTP/1.1 200 OK\r\nConnection: close\r\nKeep-Alive: 1\r\nX-Served-By: A\r\n\r\n".getBytes());
        Headers h = rw.forResponse(r, "rid", true).headers();
        assertEquals("keep-alive", h.get("Connection"));
        assertEquals("rid", h.get("X-Request-Id"));
        assertEquals("A", h.get("X-Served-By"));
        assertFalse(h.contains("Keep-Alive"));
    }

    @Test
    void backendKeepAliveWhenPooled() throws IOException {
        Headers h = rw.forRequest(req("Connection: close\r\nKeep-Alive: 5\r\n"), "1.1.1.1", "r", false, true).headers();
        assertEquals(List.of("keep-alive"), h.getAll("Connection"));
        assertNull(h.get("Keep-Alive"));
        assertEquals("close", rw.forRequest(req(""), "1.1.1.1", "r", false, false).headers().get("Connection"));
        Headers ws = rw.forRequest(req("Upgrade: websocket\r\nConnection: Upgrade\r\n"), "1.1.1.1", "r", true, true).headers();
        assertEquals("Upgrade", ws.get("Connection"));
    }

    static HttpResponseHead resp(String raw) throws IOException {
        return HttpHeadReader.parseResponse((raw + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
    }

    @Test
    void backendSocketReusableOnlyAfterCleanHttp11Response() throws IOException {
        Backend b = new Backend("A", "127.0.0.1", 1, 1);
        b.status(BackendStatus.UP);
        InputStream empty = new ByteArrayInputStream(new byte[0]);
        HttpResponseHead ok = resp("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n");
        BodyFraming cl = new BodyFraming(BodyFraming.Type.CONTENT_LENGTH, 2);
        assertTrue(ClientConnection.reusable(ok, cl, b, empty, false));
        assertTrue(ClientConnection.reusable(resp("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n"), BodyFraming.CHUNKED, b, empty, false));
        assertTrue(ClientConnection.reusable(resp("HTTP/1.1 204 No Content\r\n"), BodyFraming.NONE, b, empty, false));
        assertFalse(ClientConnection.reusable(resp("HTTP/1.1 200 OK\r\n"), BodyFraming.UNTIL_CLOSE, b, empty, false), "until-close");
        assertFalse(ClientConnection.reusable(resp("HTTP/1.0 200 OK\r\nContent-Length: 2\r\n"), cl, b, empty, false), "HTTP/1.0");
        assertFalse(ClientConnection.reusable(resp("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 2\r\n"), cl, b, empty, false),
                "Connection: close");
        assertFalse(ClientConnection.reusable(ok, cl, b, empty, true), "shutting down");
        assertFalse(ClientConnection.reusable(ok, cl, b, new ByteArrayInputStream(new byte[] {'x'}), false), "extra bytes");
        b.status(BackendStatus.DOWN);
        assertFalse(ClientConnection.reusable(ok, cl, b, empty, false), "backend DOWN");
    }

    @Test
    void sweepClosesIdleSocketsOfDownAndRemovedBackends() throws IOException {
        Backend a = new Backend("A", "127.0.0.1", 1, 1);
        Backend d = new Backend("D", "127.0.0.1", 2, 1);
        a.status(BackendStatus.UP);
        d.status(BackendStatus.DOWN);
        BackendPool pool = new BackendPool("default", List.of(a, d), Strategies.create("ROUND_ROBIN"));
        BackendConnectionPool conns = new BackendConnectionPool(Clock.SYSTEM);
        Set<String> known = ConcurrentHashMap.newKeySet();
        known.add("GONE");
        try (Socket sa = new Socket(); Socket sd = new Socket(); Socket sg = new Socket()) {
            conns.release("A", sa);
            conns.release("D", sd);
            conns.release("GONE", sg);
            LoadBalancer.sweepBackendConnections(conns, pool, known);
            assertFalse(sa.isClosed());
            assertEquals(1, conns.idleCount("A"));
            assertTrue(sd.isClosed());
            assertTrue(sg.isClosed());
            assertEquals(0, conns.idleCount("D"));
            assertEquals(0, conns.idleCount("GONE"));
        }
    }
}
