package ltm.lb.common.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

class HttpHeadReaderTest {
    static InputStream in(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.ISO_8859_1));
    }

    static HttpRequestHead req(String s) throws IOException {
        return HttpHeadReader.readRequest(in(s), 16384, HttpHeadReader.NO_HOOK);
    }

    static int status(String s) {
        return assertThrows(HttpParseException.class, () -> req(s)).status();
    }

    @Test
    void simpleGet() throws IOException {
        HttpRequestHead h = req("GET /a?b=1 HTTP/1.1\r\nHost: x\r\nAccept: */*\r\n\r\n");
        assertEquals("GET", h.method());
        assertEquals("/a?b=1", h.target());
        assertEquals("/a", h.path());
        assertEquals("b=1", h.query());
        assertEquals("HTTP/1.1", h.version());
        assertEquals("x", h.headers().get("host"));
        assertEquals("*/*", h.headers().get("ACCEPT"));
    }

    @Test
    void caseInsensitiveAndRepeatsKeptInOrder() throws IOException {
        HttpRequestHead h = req("GET / HTTP/1.1\r\nHost: x\r\nX-A: 1\r\nx-a: 2\r\nX-A: 3\r\n\r\n");
        assertEquals(List.of("1", "2", "3"), h.headers().getAll("x-A"));
    }

    @Test
    void lfOnlyAccepted() throws IOException {
        HttpRequestHead h = req("GET / HTTP/1.1\nHost: x\n\n");
        assertEquals("x", h.headers().get("Host"));
    }

    @Test
    void doesNotConsumeBody() throws IOException {
        InputStream s = in("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n\r\nhelloGET");
        HttpHeadReader.readRequest(s, 16384, HttpHeadReader.NO_HOOK);
        assertEquals('h', s.read());
    }

    @Test
    void headTooLarge() {
        String big = "GET / HTTP/1.1\r\nHost: x\r\nX: " + "a".repeat(20000) + "\r\n\r\n";
        assertEquals(431, status(big));
    }

    @Test
    void obsoleteFoldingAndSpaceBeforeColon() {
        assertEquals(400, status("GET / HTTP/1.1\r\nHost: x\r\nX: a\r\n b\r\n\r\n"));
        assertEquals(400, status("GET / HTTP/1.1\r\nHost : x\r\n\r\n"));
    }

    @Test
    void hostRequiredFor11Only() throws IOException {
        assertEquals(400, status("GET / HTTP/1.1\r\nAccept: x\r\n\r\n"));
        assertEquals("HTTP/1.0", req("GET / HTTP/1.0\r\n\r\n").version());
    }

    @Test
    void versions() {
        assertEquals(505, status("GET / HTTP/2.0\r\nHost: x\r\n\r\n"));
        assertEquals(505, status("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"));
        assertEquals(400, status("GET / FOO\r\nHost: x\r\n\r\n"));
        assertEquals(400, status("garbage\r\n\r\n"));
    }

    @Test
    void eofHandling() throws IOException {
        assertNull(req(""));
        assertThrows(EOFException.class, () -> req("GET / HTTP/1.1\r\nHost: x\r\n"));
    }

    @Test
    void responseParsing() throws IOException {
        HttpResponseHead r = HttpHeadReader.readResponse(in("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"), 16384, HttpHeadReader.NO_HOOK);
        assertEquals(404, r.status());
        assertEquals("Not Found", r.reason());
        HttpResponseHead r2 = HttpHeadReader.readResponse(in("HTTP/1.1 200\r\n\r\n"), 16384, HttpHeadReader.NO_HOOK);
        assertEquals(200, r2.status());
        assertEquals(502, assertThrows(HttpParseException.class,
                () -> HttpHeadReader.readResponse(in("FOO 200 OK\r\n\r\n"), 16384, HttpHeadReader.NO_HOOK)).status());
    }
}
