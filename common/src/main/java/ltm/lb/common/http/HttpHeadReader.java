package ltm.lb.common.http;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * Reads an HTTP head byte-by-byte from a (buffered) stream until CRLFCRLF (bare LF LF accepted) and parses it.
 * The same stream must then be used for the body: no bytes past the head are consumed.
 */
public final class HttpHeadReader {

    /** Called before a read that may block (nothing buffered), e.g. to set the socket timeout to the remaining deadline. */
    @FunctionalInterface
    public interface ReadHook {
        void beforeBlockingRead(int bytesSoFar) throws IOException;
    }

    public static final ReadHook NO_HOOK = n -> { };

    private static final Pattern TOKEN = Pattern.compile("[!#$%&'*+\\-.^_`|~0-9A-Za-z]+");
    private static final Pattern VERSION = Pattern.compile("HTTP/\\d\\.\\d");

    private HttpHeadReader() {
    }

    /**
     * Read raw head bytes (including the terminating empty line). Returns {@code null} on EOF before the first byte.
     *
     * @throws HttpParseException 431 when the head exceeds {@code maxBytes}
     * @throws EOFException       when the stream ends inside the head
     */
    public static byte[] readHeadBytes(InputStream in, int maxBytes, ReadHook hook) throws IOException {
        byte[] buf = new byte[Math.min(1024, Math.max(16, maxBytes))];
        int n = 0;
        boolean started = false;
        while (true) {
            if (in.available() == 0) {
                hook.beforeBlockingRead(n);
            }
            int b = in.read();
            if (b < 0) {
                if (n == 0 && !started) {
                    return null;
                }
                throw new EOFException("connection closed inside HTTP head");
            }
            started = true;
            // ignore leading empty lines before the start line (RFC 9112 §2.2)
            if (n == 0 && (b == '\r' || b == '\n')) {
                continue;
            }
            if (n >= maxBytes) {
                throw new HttpParseException(431, "head larger than " + maxBytes + " bytes");
            }
            if (n == buf.length) {
                byte[] nb = new byte[Math.min(maxBytes, buf.length * 2)];
                System.arraycopy(buf, 0, nb, 0, n);
                buf = nb;
            }
            buf[n++] = (byte) b;
            if (b == '\n' && endsHead(buf, n)) {
                byte[] out = new byte[n];
                System.arraycopy(buf, 0, out, 0, n);
                return out;
            }
        }
    }

    private static boolean endsHead(byte[] b, int n) {
        // ...\n\n  or ...\n\r\n
        if (n >= 2 && b[n - 2] == '\n') {
            return true;
        }
        return n >= 3 && b[n - 2] == '\r' && b[n - 3] == '\n';
    }

    public static HttpRequestHead readRequest(InputStream in, int maxBytes, ReadHook hook) throws IOException {
        byte[] raw = readHeadBytes(in, maxBytes, hook);
        return raw == null ? null : parseRequest(raw);
    }

    public static HttpResponseHead readResponse(InputStream in, int maxBytes, ReadHook hook) throws IOException {
        byte[] raw = readHeadBytes(in, maxBytes, hook);
        return raw == null ? null : parseResponse(raw);
    }

    private static String[] lines(byte[] raw) {
        String s = new String(raw, StandardCharsets.ISO_8859_1);
        String[] parts = s.split("\n", -1);
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.endsWith("\r")) {
                parts[i] = p.substring(0, p.length() - 1);
            }
        }
        return parts;
    }

    public static HttpRequestHead parseRequest(byte[] raw) throws HttpParseException {
        String[] lines = lines(raw);
        String start = lines[0];
        if (start.equals("PRI * HTTP/2.0")) {
            throw new HttpParseException(505, "HTTP/2 connection preface not supported");
        }
        String[] p = start.split(" ", -1);
        if (p.length != 3) {
            throw new HttpParseException(400, "malformed request line");
        }
        String method = p[0];
        String target = p[1];
        String version = p[2];
        if (!TOKEN.matcher(method).matches()) {
            throw new HttpParseException(400, "invalid method");
        }
        if (target.isEmpty() || target.chars().anyMatch(c -> c <= 0x20 || c == 0x7f)) {
            throw new HttpParseException(400, "invalid request target");
        }
        if (!VERSION.matcher(version).matches()) {
            throw new HttpParseException(400, "invalid HTTP version");
        }
        if (!version.equals("HTTP/1.1") && !version.equals("HTTP/1.0")) {
            throw new HttpParseException(505, "version " + version + " not supported");
        }
        Headers h = parseHeaders(lines, 400);
        if (version.equals("HTTP/1.1") && h.getAll("Host").isEmpty()) {
            throw new HttpParseException(400, "missing Host header");
        }
        if (h.getAll("Host").size() > 1) {
            throw new HttpParseException(400, "multiple Host headers");
        }
        return new HttpRequestHead(method, target, version, h);
    }

    public static HttpResponseHead parseResponse(byte[] raw) throws HttpParseException {
        String[] lines = lines(raw);
        String start = lines[0];
        if (!start.startsWith("HTTP/1.") || start.length() < 12) {
            throw new HttpParseException(502, "malformed status line");
        }
        String version = start.substring(0, 8);
        if (!VERSION.matcher(version).matches() || start.charAt(8) != ' ') {
            throw new HttpParseException(502, "malformed status line");
        }
        String codeStr = start.substring(9, 12);
        if (!codeStr.chars().allMatch(Character::isDigit)) {
            throw new HttpParseException(502, "malformed status code");
        }
        int code = Integer.parseInt(codeStr);
        if (code < 100) {
            throw new HttpParseException(502, "malformed status code");
        }
        String reason = start.length() > 13 ? start.substring(13) : (start.length() == 12 ? "" : start.substring(12).trim());
        if (start.length() > 12 && start.charAt(12) != ' ') {
            throw new HttpParseException(502, "malformed status line");
        }
        Headers h = parseHeaders(lines, 502);
        return new HttpResponseHead(version, code, reason, h);
    }

    private static Headers parseHeaders(String[] lines, int errorStatus) throws HttpParseException {
        Headers h = new Headers();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                break;
            }
            char c0 = line.charAt(0);
            if (c0 == ' ' || c0 == '\t') {
                throw new HttpParseException(errorStatus, "obsolete line folding not allowed");
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new HttpParseException(errorStatus, "malformed header line");
            }
            String name = line.substring(0, colon);
            if (!TOKEN.matcher(name).matches()) {
                throw new HttpParseException(errorStatus, "invalid header name '" + name + "'");
            }
            String value = line.substring(colon + 1).strip();
            for (int k = 0; k < value.length(); k++) {
                char c = value.charAt(k);
                if ((c < 0x20 && c != '\t') || c == 0x7f) {
                    throw new HttpParseException(errorStatus, "invalid character in header value");
                }
            }
            h.add(name, value);
        }
        return h;
    }
}
