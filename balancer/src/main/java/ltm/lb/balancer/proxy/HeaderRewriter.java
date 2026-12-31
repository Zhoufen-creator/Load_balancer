package ltm.lb.balancer.proxy;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import ltm.lb.common.http.Headers;
import ltm.lb.common.http.HttpRequestHead;
import ltm.lb.common.http.HttpResponseHead;
import ltm.lb.common.util.Ids;

/** Request/response header rewriting. */
public final class HeaderRewriter {
    private static final Set<String> HOP_BY_HOP = Set.of("connection", "keep-alive", "proxy-connection", "te", "trailer", "upgrade");

    private final Ids ids;

    public HeaderRewriter(Ids ids) {
        this.ids = ids;
    }

    /** Keep a valid client X-Request-Id, else generate one. */
    public String requestId(HttpRequestHead head) {
        String id = head.headers().get("X-Request-Id");
        return Ids.isValid(id) ? id : ids.next();
    }

    /** Request head for a one-shot backend socket ({@code Connection: close}, or {@code Upgrade} for WebSocket). */
    public HttpRequestHead forRequest(HttpRequestHead head, String clientIp, String requestId, boolean websocket) {
        return forRequest(head, clientIp, requestId, websocket, false);
    }

    /**
     * @param backendKeepAlive the backend socket may be reused: send {@code Connection: keep-alive} instead of
     *                         {@code close}; ignored for WebSocket upgrades, which always send {@code Connection: Upgrade}
     */
    public HttpRequestHead forRequest(HttpRequestHead head, String clientIp, String requestId, boolean websocket, boolean backendKeepAlive) {
        return forRequest(head, clientIp, requestId, websocket, backendKeepAlive, false);
    }

    public HttpRequestHead forRequest(HttpRequestHead head, String clientIp, String requestId, boolean websocket,
                                      boolean backendKeepAlive, boolean secure) {
        Headers in = head.headers();
        Headers out = new Headers();
        List<String> named = in.tokens("Connection");
        for (Headers.Field f : in.fields()) {
            String n = f.name().toLowerCase(Locale.ROOT);
            if (websocket && n.equals("upgrade")) {
                out.add(f.name(), f.value());
                continue;
            }
            if (HOP_BY_HOP.contains(n) || named.contains(n) || n.equals("http2-settings")) {
                continue;
            }
            if (n.equals("x-forwarded-for") || n.equals("x-forwarded-proto") || n.equals("x-forwarded-host") || n.equals("x-request-id")) {
                continue;
            }
            if (n.equals("expect")) {
                continue; // the LB answers 100-continue itself
            }
            out.add(f.name(), f.value());
        }
        out.add("Connection", websocket ? "Upgrade" : backendKeepAlive ? "keep-alive" : "close");
        List<String> xff = in.getAll("X-Forwarded-For");
        out.add("X-Forwarded-For", xff.isEmpty() ? clientIp : String.join(", ", xff) + ", " + clientIp);
        out.add("X-Forwarded-Proto", secure ? "https" : "http");
        String host = in.get("Host");
        if (host != null) {
            out.add("X-Forwarded-Host", host);
        }
        out.add("X-Request-Id", requestId);
        return head.withHeaders(out);
    }

    public HttpResponseHead forResponse(HttpResponseHead resp, String requestId, boolean keepAlive) {
        Headers in = resp.headers();
        Headers out = new Headers();
        List<String> named = in.tokens("Connection");
        for (Headers.Field f : in.fields()) {
            String n = f.name().toLowerCase(Locale.ROOT);
            if (HOP_BY_HOP.contains(n) || named.contains(n) || n.equals("x-request-id")) {
                continue;
            }
            out.add(f.name(), f.value());
        }
        out.add("X-Request-Id", requestId);
        if (!resp.isInterim()) {
            out.add("Connection", keepAlive ? "keep-alive" : "close");
        }
        return resp.withHeaders(out);
    }
}
