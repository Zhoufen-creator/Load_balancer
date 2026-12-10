package ltm.lb.backend;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.logging.Logger;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import ltm.lb.common.http.HttpHeadReader;
import ltm.lb.common.http.HttpResponseHead;
import ltm.lb.common.util.IoUtil;
import ltm.lb.common.util.Json;
import ltm.lb.common.ws.FrameCodec;
import ltm.lb.common.ws.WebSocketHandshake;
import ltm.lb.common.ws.WebSocketSession;

/**
 * Backend side of self-registration (Ext 2, FR-31, API.md §3.5). Connects to the LB's {@code /ws/register} over a plain
 * {@link Socket} (no JDK HTTP client, PROJECT_SPEC §8), sends {@code register}, then {@code metrics} every 5 s. On failure it reconnects with
 * full-jitter exponential backoff (base 500 ms, cap 8 s, D-009) and registers again. {@link #stop()} sends {@code deregister}
 * and close 1001; {@link #kill()} just drops the connection.
 */
final class RegisterClient {
    private static final Logger LOG = Logger.getLogger(RegisterClient.class.getName());
    private static final long BASE_MS = 500;
    private static final long CAP_MS = 8000;
    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int HANDSHAKE_TIMEOUT_MS = 5000;

    private final String url;
    private final String wsHost;
    private final int wsPort;
    private final String requestUri;
    private final String id;
    private final String host;
    private final int port;
    private final LongSupplier requestCount;
    private final IntSupplier activeWsClients;
    private volatile long metricsIntervalMs = 5000;

    private volatile boolean stopping;
    private volatile Socket socket;
    private volatile WebSocketSession session;
    private volatile CountDownLatch readerDone;
    private volatile boolean registerSent;
    private Thread thread;
    private volatile int attempt;

    /**
     * @param host the configured {@code --host}; the local address of the register socket is advertised when it is a wildcard
     */
    RegisterClient(String url, String id, String host, int port, LongSupplier requestCount, IntSupplier activeWsClients) {
        URI u = parse(url);
        // never log the query: it may carry ?token=<admin token>
        this.url = u.getRawQuery() == null ? url : url.substring(0, url.indexOf('?')) + "?<redacted>";
        this.wsHost = u.getHost();
        this.wsPort = u.getPort() >= 0 ? u.getPort() : 80;
        String path = u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath();
        this.requestUri = u.getRawQuery() == null ? path : path + "?" + u.getRawQuery();
        this.id = id;
        this.host = host;
        this.port = port;
        this.requestCount = requestCount;
        this.activeWsClients = activeWsClients;
    }

    /** Validates a {@code ws://host[:port]/path[?query]} URL. */
    static URI parse(String url) {
        URI u;
        try {
            u = new URI(url);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("invalid --register URL: " + e.getMessage());
        }
        if (!"ws".equalsIgnoreCase(u.getScheme()) || u.getHost() == null) {
            throw new IllegalArgumentException("--register must be ws://host[:port]/path (wss is not supported)");
        }
        return u;
    }

    /** Test hook: how often metrics are sent (default 5000 ms). */
    RegisterClient metricsIntervalMs(long ms) {
        this.metricsIntervalMs = ms;
        return this;
    }

    synchronized void start() {
        if (thread != null) {
            return;
        }
        thread = new Thread(this::loop, "register-client-" + id);
        thread.setDaemon(true);
        thread.start();
    }

    /** Graceful: deregister + close 1001, then stop the thread. */
    void stop() {
        stopping = true;
        WebSocketSession ws = session;
        if (ws != null && ws.isOpen()) {
            if (registerSent) {
                try {
                    ws.sendText(message("deregister"));
                } catch (IOException e) {
                    LOG.fine("deregister failed: " + e.getMessage());
                }
            }
            ws.sendClose(FrameCodec.CLOSE_GOING_AWAY, "backend shutting down");
            CountDownLatch done = readerDone;
            if (done != null) {
                try {
                    done.await(1000, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        halt();
    }

    /** Abrupt: drop the connection without deregistering. */
    void kill() {
        stopping = true;
        halt();
    }

    private void halt() {
        stopping = true;
        WebSocketSession ws = session;
        if (ws != null) {
            ws.closeNow();
        }
        IoUtil.closeQuietly(socket);
        Thread t;
        synchronized (this) {
            t = thread;
        }
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try {
                t.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ------------------------------------------------------------------ connection loop

    private void loop() {
        while (!stopping) {
            try {
                connectAndServe();
            } catch (IOException | RuntimeException e) {
                if (!stopping) {
                    LOG.warning("register: connection to " + url + " failed: " + e);
                }
            } catch (InterruptedException e) {
                return;
            } finally {
                session = null;
                registerSent = false;
                IoUtil.closeQuietly(socket);
            }
            if (stopping) {
                return;
            }
            long delay = backoffMs(attempt++);
            LOG.info("register: retrying " + url + " in " + delay + " ms");
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Full-jitter exponential backoff: random(0, min(cap, base * 2^attempt)). */
    static long backoffMs(int attempt) {
        long max = Math.min(CAP_MS, BASE_MS << Math.min(attempt, 10));
        return ThreadLocalRandom.current().nextLong(0, max + 1);
    }

    private void connectAndServe() throws IOException, InterruptedException {
        Socket s = new Socket();
        socket = s;
        if (stopping) {
            return;
        }
        s.connect(new InetSocketAddress(wsHost, wsPort), CONNECT_TIMEOUT_MS);
        s.setTcpNoDelay(true);
        s.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
        InputStream in = new BufferedInputStream(s.getInputStream());
        OutputStream out = s.getOutputStream();

        String key = WebSocketHandshake.generateKey();
        out.write(WebSocketHandshake.clientRequest(wsHost + ":" + wsPort, requestUri, key).toBytes());
        out.flush();
        HttpResponseHead resp = HttpHeadReader.readResponse(in, 16 * 1024, HttpHeadReader.NO_HOOK);
        if (resp == null) {
            throw new IOException("connection closed during handshake");
        }
        String problem = WebSocketHandshake.validateServerResponse(resp, key);
        if (problem != null) {
            throw new IOException("handshake rejected: " + problem);
        }
        s.setSoTimeout(0);

        WebSocketSession ws = new WebSocketSession("register", s, in, out, false, 64 * 1024);
        CountDownLatch done = new CountDownLatch(1);
        readerDone = done;
        session = ws;

        String advertised = isWildcard(host) ? s.getLocalAddress().getHostAddress() : host;
        Map<String, Object> reg = new LinkedHashMap<>();
        reg.put("type", "register");
        reg.put("id", id);
        reg.put("host", advertised);
        reg.put("port", port);
        reg.put("weight", 1);
        registerSent = true;
        ws.sendText(Json.toJson(reg));
        LOG.info("register: connected to " + url + ", registering " + id + " as " + advertised + ":" + port);

        Thread reader = new Thread(() -> readLoop(ws, done), "register-reader-" + id);
        reader.setDaemon(true);
        reader.start();

        while (!done.await(metricsIntervalMs, TimeUnit.MILLISECONDS)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "metrics");
            m.put("requestCount", requestCount.getAsLong());
            m.put("activeWsClients", activeWsClients.getAsInt());
            try {
                ws.sendText(Json.toJson(m));
            } catch (IOException e) {
                if (!stopping) {
                    LOG.warning("register: sending metrics failed: " + e.getMessage());
                    ws.closeNow();
                }
                break;
            }
        }
        if (!stopping) {
            ws.closeNow();
        }
    }

    private void readLoop(WebSocketSession ws, CountDownLatch done) {
        try {
            WebSocketSession.Message m;
            while ((m = ws.readMessage()) != null) {
                handleReply(m.text());
            }
            if (!stopping) {
                LOG.warning("register: LB closed the registration socket (code " + ws.closeCode() + ")");
            }
        } catch (IOException | RuntimeException e) {
            if (!stopping) {
                LOG.warning("register: read failed: " + e);
            }
        } finally {
            ws.closeNow();
            done.countDown();
        }
    }

    private void handleReply(String text) {
        try {
            JsonObject o = Json.parseObject(text);
            String type = str(o, "type");
            if ("registered".equals(type)) {
                attempt = 0; // reset the backoff only once the LB has accepted us
                LOG.info("register: registered as " + str(o, "id"));
            } else if ("error".equals(type)) {
                LOG.warning("register: LB error " + str(o, "code") + ": " + str(o, "message"));
            } else {
                LOG.fine("register: ignoring message " + text);
            }
        } catch (RuntimeException e) {
            LOG.warning("register: unparsable message from LB: " + text);
        }
    }

    private static String str(JsonObject o, String k) {
        JsonElement e = o.get(k);
        return e == null || e.isJsonNull() ? null : e.getAsString();
    }

    private static String message(String type) {
        return "{\"type\":\"" + type + "\"}";
    }

    private static boolean isWildcard(String h) {
        return "0.0.0.0".equals(h) || "::".equals(h) || "[::]".equals(h) || "0:0:0:0:0:0:0:0".equals(h);
    }
}
