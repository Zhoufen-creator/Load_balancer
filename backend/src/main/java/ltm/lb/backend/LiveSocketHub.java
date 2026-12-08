package ltm.lb.backend;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonObject;

import ltm.lb.common.server.MiniHttpServer;
import ltm.lb.common.util.Clock;
import ltm.lb.common.util.Json;
import ltm.lb.common.ws.WebSocketSession;

/** {@code /ws/live}: welcome on open, a tick every second, echo replies. */
public final class LiveSocketHub implements MiniHttpServer.WsHandler {
    private final String id;
    private final String color;
    private final long startNanos;
    private final Set<WebSocketSession> sessions = ConcurrentHashMap.newKeySet();
    private final Map<WebSocketSession, Long> openedAt = new ConcurrentHashMap<>();
    private ScheduledExecutorService ticker;

    public LiveSocketHub(String id, String color, long startNanos) {
        this.id = id;
        this.color = color;
        this.startNanos = startNanos;
    }

    public int clients() {
        return sessions.size();
    }

    public void start() {
        ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "live-ticker");
            t.setDaemon(true);
            return t;
        });
        ticker.scheduleAtFixedRate(this::tick, 1, 1, TimeUnit.SECONDS);
    }

    public void stop() {
        if (ticker != null) {
            ticker.shutdownNow();
        }
    }

    private void tick() {
        long now = System.nanoTime();
        for (WebSocketSession s : sessions) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "tick");
            m.put("server", id);
            m.put("ts", Clock.SYSTEM.isoNow());
            m.put("uptimeSec", (now - startNanos) / 1_000_000_000L);
            m.put("clientsOnServer", sessions.size());
            m.put("sessionAgeSec", (now - openedAt.getOrDefault(s, now)) / 1_000_000_000L);
            String json = Json.toJson(m);
            // send on a virtual thread so one slow client never blocks the ticker
            Thread.ofVirtual().start(() -> {
                if (!s.trySendText(json)) {
                    sessions.remove(s);
                }
            });
        }
    }

    @Override
    public void onOpen(WebSocketSession session, MiniHttpServer.Request req) throws IOException {
        sessions.add(session);
        openedAt.put(session, System.nanoTime());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "welcome");
        m.put("server", id);
        m.put("color", color);
        m.put("sessionId", session.id());
        m.put("clientsOnServer", sessions.size());
        session.sendText(Json.toJson(m));
    }

    @Override
    public void onMessage(WebSocketSession session, WebSocketSession.Message msg) throws IOException {
        String text = "";
        try {
            JsonObject o = Json.parseObject(msg.text());
            if (o.has("type") && "echo".equals(o.get("type").getAsString()) && o.has("text")) {
                text = o.get("text").getAsString();
            } else {
                return;
            }
        } catch (RuntimeException e) {
            return;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "echo");
        m.put("server", id);
        m.put("text", text);
        session.sendText(Json.toJson(m));
    }

    @Override
    public void onClose(WebSocketSession session) {
        sessions.remove(session);
        openedAt.remove(session);
    }
}
