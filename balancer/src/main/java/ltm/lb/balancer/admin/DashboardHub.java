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
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Logger;

import com.google.gson.JsonObject;

import ltm.lb.balancer.core.EventSink;
import ltm.lb.balancer.strategy.Strategies;
import ltm.lb.common.server.MiniHttpServer;
import ltm.lb.common.util.Clock;
import ltm.lb.common.util.Json;
import ltm.lb.common.ws.FrameCodec;
import ltm.lb.common.ws.WebSocketSession;

/**
 * Dashboard sessions: periodic snapshots, immediate events, commands → acks, ping/pong liveness, and (V2) the full
 * experiment list after {@code hello} and on every {@link ExperimentStore} change.
 */
public final class DashboardHub implements MiniHttpServer.WsHandler, EventSink {
    private static final Logger LOG = Logger.getLogger(DashboardHub.class.getName());
    private static final int RECENT_EVENTS = 50;
    /** Session attribute holding the lock that keeps {@code experiments} pushes to one session in order. */
    private static final String EXPERIMENTS_LOCK = "dashboard.experimentsLock";

    private final Set<WebSocketSession> sessions = ConcurrentHashMap.newKeySet();
    private final Deque<String> recent = new ArrayDeque<>();
    private final Clock clock;
    private final boolean stickyCookie;
    private final boolean metricsEnabled;
    private final ExperimentStore experiments;
    /** {@code algorithm} of the config file at startup (canonical name, D-031); never changed by set_algorithm. */
    private final String defaultAlgorithm;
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
        this(clock, stickyCookie, metricsEnabled, new ExperimentStore(), "ROUND_ROBIN");
    }

    /**
     * @param experiments      store whose changes are pushed to every dashboard as an {@code experiments} message
     * @param defaultAlgorithm {@code algorithm} from the config file at startup, reported as {@code hello.defaultAlgorithm}
     *                         (the v1 alias is mapped to its canonical name)
     */
    public DashboardHub(Clock clock, boolean stickyCookie, boolean metricsEnabled, ExperimentStore experiments,
            String defaultAlgorithm) {
        this.clock = clock;
        this.stickyCookie = stickyCookie;
        this.metricsEnabled = metricsEnabled;
        this.experiments = experiments;
        this.defaultAlgorithm = Strategies.canonicalName(defaultAlgorithm);
        experiments.addListener(this::broadcastExperiments);
    }

    public ExperimentStore experiments() {
        return experiments;
    }

    public String defaultAlgorithm() {
        return defaultAlgorithm;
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

    /** Pushes the current full experiment list to every session (each send reads the newest list, see below). */
    private void broadcastExperiments() {
        for (WebSocketSession s : sessions) {
            Thread.ofVirtual().start(() -> {
                if (!sendExperiments(s)) {
                    sessions.remove(s);
                }
            });
        }
    }

    /**
     * Sends the current list to one session. The list is read while holding that session's lock, so the last
     * {@code experiments} message a dashboard receives always carries the newest state even if pushes race.
     */
    private boolean sendExperiments(WebSocketSession s) {
        ReentrantLock lock = (ReentrantLock) s.attributes().computeIfAbsent(EXPERIMENTS_LOCK, k -> new ReentrantLock());
        lock.lock();
        try {
            return s.trySendText(Json.toJson(experimentsMessage()));
        } finally {
            lock.unlock();
        }
    }

    /** The {@code experiments} message (API.md §3.3): every stored result, newest last. */
    public Map<String, Object> experimentsMessage() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "experiments");
        m.put("results", experiments.list());
        return m;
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
        long seen = experiments.version();
        if (!sendExperiments(session)) {
            throw new IOException("dashboard closed during handshake");
        }
        List<String> past;
        synchronized (recent) {
            past = new ArrayList<>(recent);
        }
        for (String e : past) {
            session.sendText(e);
        }
        sessions.add(session);
        if (experiments.version() != seen) {
            sendExperiments(session); // the store changed before this session was registered for pushes
        }
    }

    /** The hello message sent first on every dashboard connection (API.md §3.3). */
    public Map<String, Object> hello() {
        Map<String, Object> hello = new LinkedHashMap<>();
        hello.put("type", "hello");
        hello.put("version", 2);
        hello.put("serverTime", clock.isoNow());
        hello.put("algorithms", Strategies.NAMES);
        hello.put("defaultAlgorithm", defaultAlgorithm);
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("websocketProxy", true);
        f.put("rateLimit", true);
        f.put("drain", true);
        f.put("register", true);
        f.put("stickyCookie", stickyCookie);
        f.put("latencyPercentiles", true);
        f.put("metrics", metricsEnabled);
        f.put("scoring", true);
        f.put("experiments", true);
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
