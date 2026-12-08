package ltm.lb.common.http;

import java.nio.charset.StandardCharsets;

/** Parsed request line + headers. */
public final class HttpRequestHead {
    private final String method;
    private final String target;
    private final String version;
    private final Headers headers;

    public HttpRequestHead(String method, String target, String version, Headers headers) {
        this.method = method;
        this.target = target;
        this.version = version;
        this.headers = headers;
    }

    public String method() {
        return method;
    }

    public String target() {
        return target;
    }

    public String version() {
        return version;
    }

    public Headers headers() {
        return headers;
    }

    public boolean isHttp10() {
        return "HTTP/1.0".equals(version);
    }

    /** Path part of the target (without query). */
    public String path() {
        int q = target.indexOf('?');
        return q < 0 ? target : target.substring(0, q);
    }

    public String query() {
        int q = target.indexOf('?');
        return q < 0 ? "" : target.substring(q + 1);
    }

    public HttpRequestHead withHeaders(Headers h) {
        return new HttpRequestHead(method, target, version, h);
    }

    public byte[] toBytes() {
        StringBuilder sb = new StringBuilder(256);
        sb.append(method).append(' ').append(target).append(' ').append(version).append("\r\n");
        headers.appendTo(sb);
        sb.append("\r\n");
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    public String requestLine() {
        return method + " " + target + " " + version;
    }

    @Override
    public String toString() {
        return requestLine();
    }
}
