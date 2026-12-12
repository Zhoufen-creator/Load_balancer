package ltm.lb.balancer.admin;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

import com.google.gson.JsonObject;

import ltm.lb.balancer.core.EventSink;
import ltm.lb.balancer.strategy.Strategies;
import ltm.lb.common.server.MiniHttpServer;
import ltm.lb.common.util.Clock;
import ltm.lb.common.util.Json;
import ltm.lb.common.ws.FrameCodec;
import ltm.lb.common.ws.WebSocketSession;

/** Dashboard sessions: periodic snapshots, immediate events, commands → acks, ping/pong liveness. */
public final class DashboardHub implements MiniHttpServer.WsHandler, EventSink {
    private static final Logger LOG = Logger.getLogger(DashboardHub.class.getName());
    private static final int RECENT_EVENTS = 50;

    private final Set<WebSocketSession> sessions = ConcurrentHashMap.newKeySet();
    private final Deque<String> recent = new ArrayDeque<>();
    private final Clock clock;
    private final boolean stickyCookie;
    private final boolean metricsEnabled;
    private volatile SnapshotBuilder snapshots;
    private volatile CommandHandler commands;

    public DashboardHub(Clock clock) {
        this(clock, false);
    }

    public DashboardHub(Clock clock, boolean stickyCookie) {
        this(clock, stickyCookie, true);
    }

    /** @param metricsEnabled {@code metrics.enabled}, reported as {@code hello.features.metrics} */
    public DashboardHub(Clock clock, boolean stickyCookie, boolean metricsEnabled) {
        this.clock = clock;
        this.stickyCookie = stickyCookie;
        this.metricsEnabled = metricsEnabled;
    }

    public void wire(SnapshotBuilder snapshots, CommandHandler commands) {
        this.snapshots = snapshots;
        this.commands = commands;
    }

    public int sessionCount() {
        return sessions.size();
    }

    // ------------------------------------------------------------------ EventSink

    @Override
    public void emit(String level, String kind, String backendId, String message, Map<String, Object> data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "event");
        m.put("ts", clock.isoNow());
        m.put("level", level);
        m.put("kind", kind);
        m.put("backendId", backendId);
        m.put("message", message);
        m.put("data", data == null ? Map.of() : data);
        String json = Json.toJson(m);
        synchronized (recent) {
            recent.addLast(json);
            while (recent.size() > RECENT_EVENTS) {
                recent.removeFirst();
            }
        }
        broadcast(json);
    }

    // ------------------------------------------------------------------ periodic tasks (called by lb-scheduler)

    public void broadcastSnapshot() {
        if (sessions.isEmpty() || snapshots == null) {
            return;
        }
        broadcast(Json.toJson(snapshots.build()));
    }

    /** Ping every {@code pingIntervalMs}; close sessions whose ping got no pong within {@code pongTimeoutMs}. Call often. */
    public void pingAll(long pingIntervalMs, long pongTimeoutMs) {
        long now = System.nanoTime();
        for (WebSocketSession s : sessions) {
            long sent = s.pingSentNanos();
            if (sent != 0 && s.lastPongNanos() < sent && now - sent > pongTimeoutMs * 1_000_000L) {
                LOG.info("dashboard " + s.id() + " did not answer ping; closing");
                s.close(FrameCodec.CLOSE_GOING_AWAY, "ping timeout");
                sessions.remove(s);
                continue;
            }
            if (sent == 0 || (s.lastPongNanos() >= sent && now - sent >= pingIntervalMs * 1_000_000L)) {
                Thread.ofVirtual().start(() -> {
                    try {
                        s.sendPing("p".getBytes());
                    } catch (IOException e) {
                        s.closeNow();
                        sessions.remove(s);
                    }
                });
            }
        }
    }

    private void broadcast(String json) {
        for (WebSocketSession s : sessions) {
            // one virtual thread per send so a slow dashboard never blocks the scheduler (R2)
            Thread.ofVirtual().start(() -> {
                if (!s.trySendText(json)) {
                    sessions.remove(s);
                }
            });
        }
    }

    public void closeAll() {
        for (WebSocketSession s : sessions) {
            s.close(FrameCodec.CLOSE_GOING_AWAY, "load balancer shutting down");
        }
        sessions.clear();
    }

    // ------------------------------------------------------------------ WsHandler

    @Override
    public void onOpen(WebSocketSession session, MiniHttpServer.Request req) throws IOException {
        session.sendText(Json.toJson(hello()));
        if (snapshots != null) {
            session.sendText(Json.toJson(snapshots.build()));
        }
        List<String> past;
        synchronized (recent) {
            past = new ArrayList<>(recent);
        }
        for (String e : past) {
            session.sendText(e);
        }
        sessions.add(session);
    }

    /** The hello message sent first on every dashboard connection (API.md §3.3). */
    public Map<String, Object> hello() {
        Map<String, Object> hello = new LinkedHashMap<>();
        hello.put("type", "hello");
        hello.put("version", 1);
        hello.put("serverTime", clock.isoNow());
        hello.put("algorithms", Strategies.NAMES);
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("websocketProxy", true);
        f.put("rateLimit", true);
        f.put("drain", true);
        f.put("register", true);
        f.put("stickyCookie", stickyCookie);
        f.put("latencyPercentiles", true);
        f.put("metrics", metricsEnabled);
        f.put("scoring", true);
        hello.put("features", f);
        return hello;
    }

    @Override
    public void onMessage(WebSocketSession session, WebSocketSession.Message msg) throws IOException {
        Map<String, Object> ack;
        try {
            JsonObject o = Json.parseObject(msg.text());
            ack = commands.handle(o);
        } catch (RuntimeException e) {
            ack = new LinkedHashMap<>();
            ack.put("type", "ack");
            ack.put("id", null);
            ack.put("ok", false);
            ack.put("error", Map.of("code", "BAD_REQUEST", "message", "invalid JSON command"));
        }
        session.sendText(Json.toJson(ack));
    }

    @Override
    public void onClose(WebSocketSession session) {
        sessions.remove(session);
    }
}
