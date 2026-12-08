package ltm.lb.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import ltm.lb.balancer.proxy.HeaderRewriter;
import ltm.lb.common.http.Headers;
import ltm.lb.common.http.HttpHeadReader;
import ltm.lb.common.http.HttpRequestHead;
import ltm.lb.common.http.HttpResponseHead;
import ltm.lb.common.util.Ids;

class HeaderRewriterTest {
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
}
