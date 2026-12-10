package ltm.lb.common.ws;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

import ltm.lb.common.http.Headers;
import ltm.lb.common.http.HttpRequestHead;
import ltm.lb.common.http.HttpResponseHead;

/** RFC 6455 §4 opening handshake helpers. */
public final class WebSocketHandshake {
    public static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Why a handshake was rejected: status 400, or 426 (wrong version; add {@code Sec-WebSocket-Version: 13}). */
    public record Rejection(int status, String message) {
    }

    private WebSocketHandshake() {
    }

    public static String computeAccept(String key) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] d = sha1.digest((key.trim() + GUID).getBytes(StandardCharsets.ISO_8859_1));
            return Base64.getEncoder().encodeToString(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** True if the request asks for a WebSocket upgrade (Upgrade header carries the websocket token). */
    public static boolean isUpgradeRequest(HttpRequestHead head) {
        return head.headers().hasToken("Upgrade", "websocket");
    }

    /** Validate a client handshake; {@code null} when valid. */
    public static Rejection validate(HttpRequestHead head) {
        Headers h = head.headers();
        if (!"GET".equals(head.method())) {
            return new Rejection(400, "WebSocket handshake must use GET");
        }
        if (!h.hasToken("Upgrade", "websocket")) {
            return new Rejection(400, "missing Upgrade: websocket");
        }
        if (!h.hasToken("Connection", "upgrade")) {
            return new Rejection(400, "missing Connection: Upgrade");
        }
        String key = h.get("Sec-WebSocket-Key");
        if (key == null) {
            return new Rejection(400, "missing Sec-WebSocket-Key");
        }
        try {
            if (Base64.getDecoder().decode(key.trim()).length != 16) {
                return new Rejection(400, "invalid Sec-WebSocket-Key");
            }
        } catch (IllegalArgumentException e) {
            return new Rejection(400, "invalid Sec-WebSocket-Key");
        }
        if (!"13".equals(h.get("Sec-WebSocket-Version"))) {
            return new Rejection(426, "unsupported Sec-WebSocket-Version (need 13)");
        }
        return null;
    }

    public static HttpResponseHead serverResponse(String key) {
        Headers h = new Headers();
        h.add("Upgrade", "websocket");
        h.add("Connection", "Upgrade");
        h.add("Sec-WebSocket-Accept", computeAccept(key));
        return new HttpResponseHead("HTTP/1.1", 101, "Switching Protocols", h);
    }

    public static String generateKey() {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        return Base64.getEncoder().encodeToString(b);
    }

    /**
     * Validate the server's reply to a client handshake sent with {@code key}.
     *
     * @return {@code null} when valid, otherwise a short description of the problem
     */
    public static String validateServerResponse(HttpResponseHead resp, String key) {
        if (resp.status() != 101) {
            return "expected 101 Switching Protocols but got " + resp.status() + " " + resp.reason();
        }
        Headers h = resp.headers();
        if (!h.hasToken("Upgrade", "websocket")) {
            return "missing Upgrade: websocket";
        }
        if (!h.hasToken("Connection", "upgrade")) {
            return "missing Connection: Upgrade";
        }
        String accept = h.get("Sec-WebSocket-Accept");
        if (accept == null || !accept.trim().equals(computeAccept(key))) {
            return "missing or wrong Sec-WebSocket-Accept";
        }
        return null;
    }

    public static HttpRequestHead clientRequest(String hostPort, String path, String key) {
        Headers h = new Headers();
        h.add("Host", hostPort);
        h.add("Upgrade", "websocket");
        h.add("Connection", "Upgrade");
        h.add("Sec-WebSocket-Key", key);
        h.add("Sec-WebSocket-Version", "13");
        return new HttpRequestHead("GET", path, "HTTP/1.1", h);
    }
}
