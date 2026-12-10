package ltm.lb.balancer.admin;

import java.io.IOException;

import ltm.lb.common.server.MiniHttpServer;
import ltm.lb.common.server.MiniHttpServer.Response;
import ltm.lb.common.util.Json;

/** Admin plane: dashboard files, /api/snapshot, /ws/admin; optional token. */
public final class AdminServer {
    private final MiniHttpServer server = new MiniHttpServer("admin");

    public AdminServer(DashboardHub hub, SnapshotBuilder snapshots, RegistrationHandler registration, String token) {
        if (token != null) {
            server.filter(req -> {
                String t = req.param("token");
                if (t == null) {
                    t = req.headers().get("X-Admin-Token");
                }
                return token.equals(t) ? null : Response.text(401, "401 Unauthorized: admin token required\n");
            });
        }
        server.route("GET", "/", r -> resource("dashboard/index.html", "text/html; charset=utf-8"));
        server.staticFiles("/static/", "dashboard");
        server.route("GET", "/api/snapshot", r -> new Response(200, "application/json; charset=utf-8",
                Json.toJson(snapshots.build()).getBytes(java.nio.charset.StandardCharsets.UTF_8)).header("Cache-Control", "no-store"));
        server.websocket("/ws/admin", hub);
        server.websocket("/ws/register", registration);
        server.maxWsMessageBytes(64 * 1024);
    }

    private static Response resource(String path, String type) throws IOException {
        try (var in = AdminServer.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                return Response.text(404, "404 Not Found\n");
            }
            return new Response(200, type, in.readAllBytes()).header("Cache-Control", "no-cache");
        }
    }

    public AdminServer start(String host, int port) throws IOException {
        server.start(host, port);
        return this;
    }

    public int port() {
        return server.port();
    }

    public void stop() {
        server.stop();
    }
}
