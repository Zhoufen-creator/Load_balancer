package ltm.lb.common.http;

import java.nio.charset.StandardCharsets;

/** Parsed status line + headers. */
public final class HttpResponseHead {
    private final String version;
    private final int status;
    private final String reason;
    private final Headers headers;

    public HttpResponseHead(String version, int status, String reason, Headers headers) {
        this.version = version;
        this.status = status;
        this.reason = reason;
        this.headers = headers;
    }

    public String version() {
        return version;
    }

    public int status() {
        return status;
    }

    public String reason() {
        return reason;
    }

    public Headers headers() {
        return headers;
    }

    public boolean isInterim() {
        return status >= 100 && status < 200;
    }

    public HttpResponseHead withHeaders(Headers h) {
        return new HttpResponseHead(version, status, reason, h);
    }

    public byte[] toBytes() {
        StringBuilder sb = new StringBuilder(256);
        sb.append(version).append(' ').append(status).append(' ').append(reason).append("\r\n");
        headers.appendTo(sb);
        sb.append("\r\n");
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    @Override
    public String toString() {
        return version + " " + status + " " + reason;
    }
}
