package ltm.lb.balancer.core;

import ltm.lb.common.http.Headers;

/** What a strategy may look at when choosing a backend. */
public record RequestContext(String clientIp, String method, String path, Headers headers, boolean websocket) {
    public static RequestContext of(String ip) {
        return new RequestContext(ip, "GET", "/", new Headers(), false);
    }
}
