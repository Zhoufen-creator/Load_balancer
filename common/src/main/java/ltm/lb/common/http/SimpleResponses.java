package ltm.lb.common.http;

import java.nio.charset.StandardCharsets;

/** Responses generated locally (by the LB): text/plain one-line body "<code> <reason>: <detail>\n". */
public final class SimpleResponses {
    private SimpleResponses() {
    }

    public static byte[] build(int status, String detail, String requestId, boolean close, String... extraHeaders) {
        String reason = HttpStatus.reason(status);
        byte[] body = (status + " " + reason + ": " + detail + "\n").getBytes(StandardCharsets.UTF_8);
        Headers h = new Headers();
        h.add("Content-Type", "text/plain; charset=utf-8");
        h.add("Content-Length", Integer.toString(body.length));
        if (requestId != null) {
            h.add("X-Request-Id", requestId);
        }
        for (int i = 0; i + 1 < extraHeaders.length; i += 2) {
            h.add(extraHeaders[i], extraHeaders[i + 1]);
        }
        h.add("Connection", close ? "close" : "keep-alive");
        byte[] head = new HttpResponseHead("HTTP/1.1", status, reason, h).toBytes();
        byte[] out = new byte[head.length + body.length];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(body, 0, out, head.length, body.length);
        return out;
    }
}
