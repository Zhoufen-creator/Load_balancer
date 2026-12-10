package ltm.lb.common.ws;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import ltm.lb.common.http.HttpHeadReader;
import ltm.lb.common.http.HttpRequestHead;
import ltm.lb.common.http.HttpResponseHead;

class WebSocketTest {
    static byte[] hex(String h) {
        return HexFormat.of().parseHex(h.replace(" ", ""));
    }

    @Test
    void acceptKeyRfcVector() {
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WebSocketHandshake.computeAccept("dGhlIHNhbXBsZSBub25jZQ=="));
    }

    @Test
    void unmaskedTextClientRole() throws IOException {
        Frame f = FrameCodec.read(new ByteArrayInputStream(hex("81 05 48 65 6c 6c 6f")), false, 1000);
        assertEquals(Opcode.TEXT, f.opcode());
        assertEquals("Hello", new String(f.payload(), StandardCharsets.UTF_8));
    }

    @Test
    void maskedTextServerRole() throws IOException {
        Frame f = FrameCodec.read(new ByteArrayInputStream(hex("81 85 37 fa 21 3d 7f 9f 4d 51 58")), true, 1000);
        assertEquals("Hello", new String(f.payload(), StandardCharsets.UTF_8));
    }

    @Test
    void lengths16And64Bit() throws IOException {
        byte[] f256 = new byte[4 + 256];
        System.arraycopy(hex("82 7E 01 00"), 0, f256, 0, 4);
        assertEquals(256, FrameCodec.read(new ByteArrayInputStream(f256), false, 1 << 20).payload().length);
        byte[] f64k = new byte[10 + 65536];
        System.arraycopy(hex("82 7F 00 00 00 00 00 01 00 00"), 0, f64k, 0, 10);
        assertEquals(65536, FrameCodec.read(new ByteArrayInputStream(f64k), false, 1 << 20).payload().length);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 125, 126, 65535, 65536})
    void roundTrip(int len) throws IOException {
        byte[] p = new byte[len];
        for (int i = 0; i < len; i++) {
            p[i] = (byte) i;
        }
        for (boolean mask : new boolean[] {true, false}) {
            byte[] enc = FrameCodec.encode(new Frame(true, Opcode.BINARY, p), mask);
            Frame f = FrameCodec.read(new ByteArrayInputStream(enc), mask, 1 << 20);
            assertArrayEquals(p, f.payload());
        }
    }

    /** Server session reading the given client bytes; returns what the server wrote. */
    static ByteArrayOutputStream out;

    static WebSocketSession server(byte[] in, int max) {
        out = new ByteArrayOutputStream();
        return new WebSocketSession("t", null, new ByteArrayInputStream(in), out, true, max);
    }

    static int closeCodeWritten() throws IOException {
        Frame f = FrameCodec.read(new ByteArrayInputStream(out.toByteArray()), false, 1000);
        assertEquals(Opcode.CLOSE, f.opcode());
        return ((f.payload()[0] & 0xff) << 8) | (f.payload()[1] & 0xff);
    }

    @Test
    void fragmentedReassembled() throws IOException {
        byte[] a = FrameCodec.encode(new Frame(false, Opcode.TEXT, "Hel".getBytes()), true);
        byte[] b = FrameCodec.encode(new Frame(true, Opcode.CONTINUATION, "lo".getBytes()), true);
        byte[] all = new byte[a.length + b.length];
        System.arraycopy(a, 0, all, 0, a.length);
        System.arraycopy(b, 0, all, a.length, b.length);
        assertEquals("Hello", server(all, 1000).readMessage().text());
    }

    @Test
    void fragmentedClientRoleVector() throws IOException {
        byte[] in = hex("01 03 48 65 6c 80 02 6c 6f");
        WebSocketSession s = new WebSocketSession("t", null, new ByteArrayInputStream(in), new ByteArrayOutputStream(), false, 1000);
        assertEquals("Hello", s.readMessage().text());
    }

    @Test
    void unmaskedFromClientIs1002() throws IOException {
        assertThrows(WebSocketException.class, () -> server(hex("81 05 48 65 6c 6c 6f"), 1000).readMessage());
        assertEquals(1002, closeCodeWritten());
    }

    @Test
    void bigOrFragmentedControlIs1002() throws IOException {
        assertThrows(WebSocketException.class, () -> server(FrameCodec.encode(new Frame(true, Opcode.PING, new byte[126]), true), 1000).readMessage());
        assertEquals(1002, closeCodeWritten());
        assertThrows(WebSocketException.class, () -> server(FrameCodec.encode(new Frame(false, Opcode.PING, new byte[1]), true), 1000).readMessage());
        assertEquals(1002, closeCodeWritten());
    }

    @Test
    void invalidUtf8Is1007() throws IOException {
        byte[] bad = FrameCodec.encode(new Frame(true, Opcode.TEXT, new byte[] {(byte) 0xC3, (byte) 0x28}), true);
        assertThrows(WebSocketException.class, () -> server(bad, 1000).readMessage());
        assertEquals(1007, closeCodeWritten());
    }

    @Test
    void tooBigIs1009() throws IOException {
        assertThrows(WebSocketException.class, () -> server(FrameCodec.encode(new Frame(true, Opcode.BINARY, new byte[2000]), true), 1000).readMessage());
        assertEquals(1009, closeCodeWritten());
    }

    @Test
    void pingGetsPongAndCloseIsEchoed() throws IOException {
        byte[] ping = FrameCodec.encode(new Frame(true, Opcode.PING, "abc".getBytes()), true);
        byte[] close = FrameCodec.encode(new Frame(true, Opcode.CLOSE, FrameCodec.closePayload(1000, "bye")), true);
        byte[] all = new byte[ping.length + close.length];
        System.arraycopy(ping, 0, all, 0, ping.length);
        System.arraycopy(close, 0, all, ping.length, close.length);
        WebSocketSession s = server(all, 1000);
        assertNull(s.readMessage());
        assertEquals(1000, s.closeCode());
        ByteArrayInputStream written = new ByteArrayInputStream(out.toByteArray());
        Frame pong = FrameCodec.read(written, false, 1000);
        assertEquals(Opcode.PONG, pong.opcode());
        assertArrayEquals("abc".getBytes(), pong.payload());
        Frame echo = FrameCodec.read(written, false, 1000);
        assertEquals(Opcode.CLOSE, echo.opcode());
        assertEquals(1000, ((echo.payload()[0] & 0xff) << 8) | (echo.payload()[1] & 0xff));
    }

    static HttpRequestHead head(String extra) throws IOException {
        return HttpHeadReader.parseRequest(("GET /ws HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: keep-alive, Upgrade\r\n" + extra + "\r\n")
                .getBytes(StandardCharsets.ISO_8859_1));
    }

    @Test
    void clientHandshakeKeyAndRequest() throws IOException {
        String k1 = WebSocketHandshake.generateKey();
        String k2 = WebSocketHandshake.generateKey();
        assertEquals(16, java.util.Base64.getDecoder().decode(k1).length);
        assertTrue(!k1.equals(k2));
        HttpRequestHead req = WebSocketHandshake.clientRequest("127.0.0.1:8081", "/ws/register", k1);
        assertNull(WebSocketHandshake.validate(HttpHeadReader.parseRequest(req.toBytes())));
    }

    @Test
    void serverResponseValidation() throws IOException {
        String key = "dGhlIHNhbXBsZSBub25jZQ==";
        HttpResponseHead ok = HttpHeadReader.parseResponse(WebSocketHandshake.serverResponse(key).toBytes());
        assertNull(WebSocketHandshake.validateServerResponse(ok, key));
        // wrong key -> wrong accept
        assertNotNull(WebSocketHandshake.validateServerResponse(ok, WebSocketHandshake.generateKey()));
        HttpResponseHead refused = HttpHeadReader.parseResponse("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        assertTrue(WebSocketHandshake.validateServerResponse(refused, key).contains("401"));
        HttpResponseHead noAccept = HttpHeadReader.parseResponse(
                "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        assertNotNull(WebSocketHandshake.validateServerResponse(noAccept, key));
    }

    @Test
    void clientFramesAreMasked() throws IOException {
        byte[] enc = FrameCodec.encode(new Frame(true, Opcode.TEXT, "hi".getBytes()), true);
        assertTrue((enc[1] & 0x80) != 0);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        WebSocketSession client = new WebSocketSession("c", null, new ByteArrayInputStream(new byte[0]), o, false, 1000);
        client.sendText("hi");
        byte[] w = o.toByteArray();
        assertTrue((w[1] & 0x80) != 0);
        assertEquals("hi", new String(FrameCodec.read(new ByteArrayInputStream(w), true, 1000).payload(), StandardCharsets.UTF_8));
    }

    @Test
    void handshakeValidation() throws IOException {
        assertNull(WebSocketHandshake.validate(head("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n")));
        WebSocketHandshake.Rejection noKey = WebSocketHandshake.validate(head("Sec-WebSocket-Version: 13\r\n"));
        assertNotNull(noKey);
        assertEquals(400, noKey.status());
        WebSocketHandshake.Rejection badVer = WebSocketHandshake.validate(head("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 8\r\n"));
        assertEquals(426, badVer.status());
        assertTrue(WebSocketHandshake.isUpgradeRequest(head("")));
    }
}
