package ltm.lb.loadgen;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Minimal client for the LB admin WebSocket, built on the JDK {@link WebSocket}. Independent of the
 * {@code common} module. Sends {@code command} messages with an id and waits for the matching {@code ack}.
 */
final class AdminClient implements AutoCloseable {

    /** Connection failure, timeout, or a command answered with {@code ok:false}. */
    static final class AdminException extends Exception {
        private static final long serialVersionUID = 1L;

        AdminException(String message) {
            super(message);
        }

        AdminException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final long timeoutMs;
    private final Map<String, CompletableFuture<JsonObject>> pending = new ConcurrentHashMap<>();
    private final CompletableFuture<JsonObject> hello = new CompletableFuture<>();
    private final CompletableFuture<JsonObject> firstSnapshot = new CompletableFuture<>();
    private final AtomicInteger seq = new AtomicInteger();
    private volatile JsonObject latestSnapshot;
    private Telemetry window;

    private synchronized void acceptSnapshot(JsonObject snapshot) {
        latestSnapshot = snapshot;
        if (window != null) window.sample(snapshot);
        notifyAll();
    }

    /** Use the next admin sample as a boundary to avoid counting the warmup phase. */
    synchronized void boundary(Telemetry next) throws InterruptedException, AdminException {
        JsonObject before = latestSnapshot;
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (latestSnapshot == before) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new AdminException("No snapshot at measurement boundary");
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        window = next;
        if (window != null) window.sample(latestSnapshot);
    }
    private volatile boolean closed;
    private volatile String closeReason;
    private WebSocket ws;

    private AdminClient(long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    /**
     * Connect to {@code url} (adding {@code ?token=} when a token is given) and wait for {@code hello} and the first
     * {@code snapshot}.
     */
    static AdminClient connect(HttpClient http, String url, String token, long timeoutMs) throws AdminException {
        String full = url;
        if (token != null && !token.isEmpty()) {
            full = url + (url.contains("?") ? "&" : "?") + "token=" + URLEncoder.encode(token, StandardCharsets.UTF_8);
        }
        AdminClient c = new AdminClient(timeoutMs);
        try {
            c.ws = http.newWebSocketBuilder().connectTimeout(Duration.ofMillis(timeoutMs)).buildAsync(URI.create(full), c.new Listener())
                    .get(timeoutMs + 1000, TimeUnit.MILLISECONDS);
            c.hello.get(timeoutMs, TimeUnit.MILLISECONDS);
            c.firstSnapshot.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            c.close();
            throw new AdminException("interrupted while connecting to " + url, e);
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            c.close();
            Throwable t = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
            throw new AdminException("cannot connect to admin " + url + ": " + describe(t), t);
        }
        return c;
    }

    private static String describe(Throwable t) {
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null || m.isBlank() ? "" : ": " + m);
    }

    JsonObject hello() {
        return hello.getNow(null);
    }

    JsonObject firstSnapshot() {
        return firstSnapshot.getNow(null);
    }

    /** The most recent snapshot received (never null after a successful connect). */
    JsonObject latestSnapshot() {
        return latestSnapshot;
    }

    /**
     * Send a command and wait for its ack.
     *
     * @return the ack's {@code result} (may be null when the server sent none)
     * @throws AdminException on {@code ok:false}, timeout, or a closed connection
     */
    JsonElement command(String action, JsonObject params) throws AdminException {
        if (closed) {
            throw new AdminException("admin connection is closed" + (closeReason == null ? "" : " (" + closeReason + ")"));
        }
        String id = "x-" + seq.incrementAndGet();
        JsonObject msg = new JsonObject();
        msg.addProperty("type", "command");
        msg.addProperty("id", id);
        msg.addProperty("action", action);
        msg.add("params", params == null ? new JsonObject() : params);
        CompletableFuture<JsonObject> f = new CompletableFuture<>();
        pending.put(id, f);
        try {
            synchronized (this) {
                ws.sendText(msg.toString(), true).get(timeoutMs, TimeUnit.MILLISECONDS);
            }
            JsonObject ack = f.get(timeoutMs, TimeUnit.MILLISECONDS);
            if (ack.has("ok") && ack.get("ok").getAsBoolean()) {
                return ack.get("result");
            }
            String code = "ERROR";
            String message = "command rejected";
            if (ack.has("error") && ack.get("error").isJsonObject()) {
                JsonObject e = ack.getAsJsonObject("error");
                code = e.has("code") ? e.get("code").getAsString() : code;
                message = e.has("message") ? e.get("message").getAsString() : message;
            }
            throw new AdminException(action + " rejected: " + code + " - " + message);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AdminException(action + " interrupted", e);
        } catch (TimeoutException e) {
            throw new AdminException(action + ": no ack within " + timeoutMs + " ms", e);
        } catch (ExecutionException e) {
            Throwable t = e.getCause() == null ? e : e.getCause();
            throw new AdminException(action + " failed: " + describe(t), t);
        } finally {
            pending.remove(id);
        }
    }

    @Override
    public void close() {
        closed = true;
        WebSocket w = ws;
        if (w != null) {
            try {
                w.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(1, TimeUnit.SECONDS);
            } catch (Exception e) {
                w.abort();
            }
        }
        failPending(new AdminException("admin connection closed"));
    }

    private void failPending(Exception e) {
        pending.values().forEach(f -> f.completeExceptionally(e));
        hello.completeExceptionally(e);
        firstSnapshot.completeExceptionally(e);
    }

    private final class Listener implements WebSocket.Listener {
        private final StringBuilder buf = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String text = buf.toString();
                buf.setLength(0);
                try {
                    handle(JsonParser.parseString(text).getAsJsonObject());
                } catch (RuntimeException ignored) {
                    // not a JSON object: ignore
                }
            }
            webSocket.request(1);
            return null;
        }

        private void handle(JsonObject o) {
            String type = o.has("type") ? o.get("type").getAsString() : "";
            switch (type) {
                case "hello" -> hello.complete(o);
                case "snapshot" -> {
                    acceptSnapshot(o);
                    firstSnapshot.complete(o);
                }
                case "ack" -> {
                    CompletableFuture<JsonObject> f = o.has("id") ? pending.get(o.get("id").getAsString()) : null;
                    if (f != null) {
                        f.complete(o);
                    }
                }
                default -> {
                    // event, experiments: not needed here
                }
            }
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closed = true;
            closeReason = "closed " + statusCode + " " + reason;
            failPending(new AdminException("admin connection closed by server (" + statusCode + ")"));
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            closed = true;
            closeReason = describe(error);
            failPending(new AdminException("admin connection error: " + describe(error), error));
        }
    }
}
