package ltm.lb.common.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;

import org.junit.jupiter.api.Test;

class BodyFramingTest {
    static HttpRequestHead req(String headers) throws IOException {
        return HttpHeadReaderTest.req("POST / HTTP/1.1\r\nHost: x\r\n" + headers + "\r\n");
    }

    static BodyFraming frame(String headers) throws IOException {
        return BodyFraming.forRequest(req(headers), 1000);
    }

    static int err(String headers) {
        return assertThrows(HttpParseException.class, () -> frame(headers)).status();
    }

    @Test
    void teAndClRejected() {
        assertEquals(400, err("Transfer-Encoding: chunked\r\nContent-Length: 5\r\n"));
    }

    @Test
    void transferEncodings() throws IOException {
        assertEquals(BodyFraming.Type.CHUNKED, frame("Transfer-Encoding: gzip, chunked\r\n").type());
        assertEquals(400, err("Transfer-Encoding: gzip\r\n"));
    }

    @Test
    void contentLengths() throws IOException {
        assertEquals(5, frame("Content-Length: 5, 5\r\n").length());
        assertEquals(5, frame("Content-Length: 5\r\nContent-Length: 5\r\n").length());
        assertEquals(400, err("Content-Length: 5, 6\r\n"));
        assertEquals(400, err("Content-Length: -1\r\n"));
        assertEquals(400, err("Content-Length: abc\r\n"));
        assertEquals(413, err("Content-Length: 1001\r\n"));
        assertEquals(BodyFraming.Type.NONE, frame("").type());
    }

    static HttpResponseHead resp(String s) throws IOException {
        return HttpHeadReader.parseResponse(s.getBytes());
    }

    @Test
    void responseFraming() throws IOException {
        assertEquals(BodyFraming.Type.NONE, BodyFraming.forResponse("HEAD", resp("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n")).type());
        assertEquals(BodyFraming.Type.NONE, BodyFraming.forResponse("GET", resp("HTTP/1.1 100 Continue\r\n\r\n")).type());
        assertEquals(BodyFraming.Type.NONE, BodyFraming.forResponse("GET", resp("HTTP/1.1 204 No Content\r\n\r\n")).type());
        assertEquals(BodyFraming.Type.NONE, BodyFraming.forResponse("GET", resp("HTTP/1.1 304 Not Modified\r\nContent-Length: 10\r\n\r\n")).type());
        assertEquals(BodyFraming.Type.UNTIL_CLOSE, BodyFraming.forResponse("GET", resp("HTTP/1.1 200 OK\r\n\r\n")).type());
        assertEquals(BodyFraming.Type.CHUNKED, BodyFraming.forResponse("GET", resp("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n")).type());
        assertEquals(7, BodyFraming.forResponse("GET", resp("HTTP/1.1 200 OK\r\nContent-Length: 7\r\n\r\n")).length());
    }
}
