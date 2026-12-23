package ltm.lb.balancer.monitor;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.logging.Logger;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import ltm.lb.balancer.config.LbConfig;
import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendPool;
import ltm.lb.common.util.Clock;

/**
 * Pulls {@code GET {metrics.path}} from every backend in the pool.
 * One virtual thread {@code metrics-<id>} per poll, at most one poll in flight per backend. Own socket code like
 * {@code HealthProbe}. Never touches health status (only {@code HealthChecker} does). Scheduling is done by
 * the caller ({@link #pollRound()} every {@code metrics.intervalMs}).
 */
public final class MetricsCollector {
    private static final Logger LOG = Logger.getLogger(MetricsCollector.class.getName());
    /** A backend that answered 404 is retried only this often. */
    public static final long UNSUPPORTED_RETRY_MS = 30_000;
    private static final int MAX_HEAD = 16 * 1024;
    private static final int MAX_BODY = 64 * 1024;

    /** Outcome of one HTTP exchange; {@code status} -1 = no valid response (timeout, I/O error, bad status line). */
    record Response(int status, String body) {
    }

    private final BackendPool pool;
    private final LbConfig.MetricsConfig cfg;
    private final Clock clock;
    private volatile boolean stopped;

    public MetricsCollector(BackendPool pool, LbConfig.MetricsConfig cfg, Clock clock) {
        this.pool = pool;
        this.cfg = cfg;
        this.clock = clock;
    }

    /** One round: start a poll for every backend in the pool (any status). Only dispatches; no I/O here. */
    public void pollRound() {
        if (stopped) {
            return;
        }
        for (Backend b : pool.all()) {
            pollNow(b);
        }
    }

    /** Start a poll of {@code b} unless one is in flight or the backend is in its 404 back-off window. */
    public void pollNow(Backend b) {
        if (stopped) {
            return;
        }
        BackendMetrics m = b.metrics();
        if (!m.supported() && clock.currentTimeMillis() - m.unsupportedAtMillis() < UNSUPPORTED_RETRY_MS) {
            return;
        }
        if (!m.tryStartPoll()) {
            return;
        }
        try {
            Thread.ofVirtual().name("metrics-" + b.id()).start(() -> {
                try {
                    poll(b, m);
                } catch (RuntimeException e) {
                    LOG.warning("metrics poll crashed for " + b.id() + ": " + e);
                } finally {
                    m.endPoll();
                }
            });
        } catch (RuntimeException e) {
            m.endPoll();
            throw e;
        }
    }

    /** Wait until no backend in the pool has a poll in flight; returns false on timeout. */
    public boolean awaitIdle(long timeoutMs) {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (pool.all().stream().anyMatch(b -> b.metrics().pollInFlight())) {
            if (System.nanoTime() >= deadline) {
                return false;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    public void stop() {
        stopped = true;
    }

    private void poll(Backend b, BackendMetrics m) {
        Response r = fetch(b);
        if (r.status() == 404) {
            m.markUnsupported(clock.currentTimeMillis());
            return;
        }
        if (r.status() != 200) {
            return; // timeout, connection error, other status: no update
        }
        BackendMetrics.Sample s = parse(r.body());
        if (s == null) {
            return; // invalid JSON: no update
        }
        m.apply(s, cfg.ewmaAlpha, clock.currentTimeMillis());
    }

    /** Parse a backend metrics response. {@code null} = invalid JSON. Missing/null/non-numeric fields = not provided. */
    static BackendMetrics.Sample parse(String body) {
        JsonElement root;
        try {
            root = JsonParser.parseString(body);
        } catch (RuntimeException e) {
            return null;
        }
        if (root == null || !root.isJsonObject()) {
            return null;
        }
        JsonObject o = root.getAsJsonObject();
        var runtime = new java.util.LinkedHashMap<String, Long>();
        for (String key : java.util.List.of("gcCount", "gcTimeMs", "jvmStartMs", "imageMaxConcurrent",
                "cpuCores", "memUsedBytes", "memMaxBytes")) {
            Double value = number(o, key);
            if (value != null) runtime.put(key, value.longValue());
        }
        return new BackendMetrics.Sample(number(o, "cpu"), number(o, "mem"), number(o, "capacity"), number(o, "inFlight"), runtime);
    }

    private static Double number(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive()) {
            return null;
        }
        JsonPrimitive p = e.getAsJsonPrimitive();
        if (!p.isNumber()) {
            return null;
        }
        try {
            double v = p.getAsDouble();
            return Double.isFinite(v) && v >= 0 ? v : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** {@code GET path HTTP/1.1}, {@code Connection: close}; connect and whole read bounded by {@code timeoutMs}. */
    Response fetch(Backend b) {
        int timeoutMs = cfg.timeoutMs;
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(b.host(), b.port()), timeoutMs);
            s.setSoTimeout(remaining(deadline));
            OutputStream out = s.getOutputStream();
            String req = "GET " + cfg.path + " HTTP/1.1\r\nHost: " + b.host() + ":" + b.port()
                    + "\r\nUser-Agent: ltm-lb-metrics\r\nAccept: application/json\r\nConnection: close\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = new BufferedInputStream(s.getInputStream());
            String statusLine = readLine(s, in, deadline);
            if (statusLine == null || !statusLine.startsWith("HTTP/1.") || statusLine.length() < 12) {
                return new Response(-1, null);
            }
            int code = Integer.parseInt(statusLine.substring(9, 12));
            long contentLength = -1;
            boolean chunked = false;
            int headBytes = statusLine.length();
            while (true) {
                String h = readLine(s, in, deadline);
                if (h == null) {
                    return new Response(-1, null);
                }
                if (h.isEmpty()) {
                    break;
                }
                headBytes += h.length();
                if (headBytes > MAX_HEAD) {
                    return new Response(-1, null);
                }
                int colon = h.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String name = h.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String value = h.substring(colon + 1).trim();
                if (name.equals("content-length")) {
                    contentLength = Long.parseLong(value);
                } else if (name.equals("transfer-encoding") && value.toLowerCase(Locale.ROOT).contains("chunked")) {
                    chunked = true;
                }
            }
            if (code != 200) {
                return new Response(code, null); // body not needed
            }
            byte[] body;
            if (chunked) {
                body = readChunked(s, in, deadline);
            } else if (contentLength >= 0) {
                if (contentLength > MAX_BODY) {
                    return new Response(-1, null);
                }
                body = readN(s, in, (int) contentLength, deadline);
            } else {
                body = readToEof(s, in, deadline);
            }
            if (body == null) {
                return new Response(-1, null);
            }
            return new Response(code, new String(body, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            if (e instanceof SocketTimeoutException) b.metrics().metricsTimeouts.increment();
            return new Response(-1, null);
        }
    }

    /** Reads one CRLF/LF-terminated ISO-8859-1 line (without terminator); {@code null} on EOF before any byte. */
    private static String readLine(Socket s, InputStream in, long deadline) throws IOException {
        StringBuilder sb = new StringBuilder();
        while (true) {
            s.setSoTimeout(remaining(deadline));
            int c = in.read();
            if (c < 0) {
                return sb.isEmpty() ? null : sb.toString();
            }
            if (c == '\n') {
                int n = sb.length();
                if (n > 0 && sb.charAt(n - 1) == '\r') {
                    sb.setLength(n - 1);
                }
                return sb.toString();
            }
            if (sb.length() > MAX_HEAD) {
                throw new IOException("line too long");
            }
            sb.append((char) c);
        }
    }

    private static byte[] readN(Socket s, InputStream in, int n, long deadline) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            s.setSoTimeout(remaining(deadline));
            int r = in.read(buf, off, n - off);
            if (r < 0) {
                return null;
            }
            off += r;
        }
        return buf;
    }

    private static byte[] readToEof(Socket s, InputStream in, long deadline) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        while (true) {
            s.setSoTimeout(remaining(deadline));
            int r = in.read(buf);
            if (r < 0) {
                return out.toByteArray();
            }
            out.write(buf, 0, r);
            if (out.size() > MAX_BODY) {
                return null;
            }
        }
    }

    private static byte[] readChunked(Socket s, InputStream in, long deadline) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(s, in, deadline);
            if (sizeLine == null) {
                return null;
            }
            int semi = sizeLine.indexOf(';');
            int size = Integer.parseInt((semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim(), 16);
            if (size == 0) {
                return out.toByteArray(); // trailers ignored (Connection: close)
            }
            if (size < 0 || out.size() + size > MAX_BODY) {
                return null;
            }
            byte[] chunk = readN(s, in, size, deadline);
            if (chunk == null) {
                return null;
            }
            out.write(chunk);
            readLine(s, in, deadline); // CRLF after chunk
        }
    }

    private static int remaining(long deadline) throws SocketTimeoutException {
        long ms = (deadline - System.nanoTime()) / 1_000_000L;
        if (ms <= 0) {
            throw new SocketTimeoutException("metrics timeout");
        }
        return (int) ms;
    }
}
