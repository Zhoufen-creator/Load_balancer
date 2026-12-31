package ltm.lb.balancer.proxy;

import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

import ltm.lb.balancer.config.LbConfig;
import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendPool;
import ltm.lb.balancer.core.BackendStatus;
import ltm.lb.balancer.core.RequestContext;
import ltm.lb.balancer.core.StickySessions;
import ltm.lb.common.http.BodyCopier;
import ltm.lb.common.http.BodyFraming;
import ltm.lb.common.http.BodyTooLargeException;
import ltm.lb.common.http.HttpHeadReader;
import ltm.lb.common.http.HttpParseException;
import ltm.lb.common.http.HttpRequestHead;
import ltm.lb.common.http.HttpResponseHead;
import ltm.lb.common.http.SimpleResponses;
import ltm.lb.common.util.IoUtil;
import ltm.lb.common.ws.WebSocketHandshake;

/**
 * Keep-alive loop for one client socket: read head → rate limit → select backend → relay one exchange
 * (with retries), or switch to a WebSocket tunnel.
 */
public final class ClientConnection implements Runnable {
    private static final Logger LOG = Logger.getLogger(ClientConnection.class.getName());

    private final Socket socket;
    private final String ip;
    private final ProxyContext ctx;
    private final LbConfig cfg;
    private InputStream in;
    private TrackingOutputStream out;
    private int served;

    public ClientConnection(Socket socket, ProxyContext ctx) {
        this.socket = socket;
        this.ctx = ctx;
        this.cfg = ctx.config;
        this.ip = socket.getInetAddress().getHostAddress();
    }

    public String ip() {
        return ip;
    }

    @Override
    public void run() {
        try {
            socket.setTcpNoDelay(true);
            if (socket instanceof javax.net.ssl.SSLSocket tls) {
                tls.setSoTimeout(cfg.timeouts.clientHeaderMs);
                tls.startHandshake();
            }
            in = new SocketBufferedInputStream(socket.getInputStream(), 16 * 1024);
            out = new TrackingOutputStream(new BufferedOutputStream(socket.getOutputStream(), 16 * 1024));
            boolean keepAlive = true;
            while (keepAlive) {
                HeadResult hr = readHead(served == 0);
                if (hr.head == null) {
                    return;
                }
                served++;
                keepAlive = handle(hr.head);
            }
        } catch (IOException e) {
            if (out != null && out.failed) {
                ctx.metrics.clientAborts.increment();
            }
            LOG.log(Level.FINE, "client " + ip + " connection ended: " + e);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "client " + ip + " connection crashed", e);
        } finally {
            IoUtil.closeQuietly(socket);
        }
    }

    // ------------------------------------------------------------------ head reading

    private record HeadResult(HttpRequestHead head) {
    }

    private HeadResult readHead(boolean first) throws IOException {
        int headerMs = cfg.timeouts.clientHeaderMs;
        socket.setSoTimeout(first ? headerMs : cfg.timeouts.clientIdleMs);
        long[] deadline = {0};
        boolean[] started = {false};
        try {
            HttpRequestHead head = HttpHeadReader.readRequest(in, cfg.limits.maxHeaderBytes, n -> {
                if (n == 0 && !started[0]) {
                    return; // still waiting for the first byte: idle / header timeout already set
                }
                started[0] = true;
                if (deadline[0] == 0) {
                    deadline[0] = System.nanoTime() + headerMs * 1_000_000L;
                }
                long rem = (deadline[0] - System.nanoTime()) / 1_000_000L;
                if (rem <= 0) {
                    throw new HttpParseException(408, "request head not received within " + headerMs + " ms");
                }
                socket.setSoTimeout((int) rem);
            });
            return new HeadResult(head);
        } catch (SocketTimeoutException e) {
            if (started[0] || in.available() > 0) {
                sendErrorAndClose(408, "request head not received within " + headerMs + " ms", null, false);
            }
            return new HeadResult(null);
        } catch (HttpParseException e) {
            sendErrorAndClose(e.status(), e.getMessage(), null, false);
            return new HeadResult(null);
        } catch (EOFException e) {
            return new HeadResult(null);
        }
    }

    // ------------------------------------------------------------------ one request

    /** @return true to keep the connection open for another request */
    private boolean handle(HttpRequestHead head) throws IOException {
        long startNanos = System.nanoTime();
        String rid = ctx.rewriter.requestId(head);
        BodyFraming reqFraming;
        try {
            reqFraming = BodyFraming.forRequest(head, cfg.limits.maxBodyBytes);
        } catch (HttpParseException e) {
            finishLocal(head, rid, e.status(), startNanos);
            sendErrorAndClose(e.status(), e.getMessage(), rid, true);
            return false;
        }
        boolean bodyPending = reqFraming.hasBody();

        // rate limit (every data-plane request, including WebSocket upgrades)
        long retryAfter = ctx.rateLimiter.tryAcquire(ip);
        if (retryAfter > 0) {
            ctx.metrics.rateLimited.increment();
            finishLocal(head, rid, 429, startNanos);
            if (bodyPending) {
                sendErrorAndClose(429, "rate limit exceeded for " + ip, rid, true, "Retry-After", Long.toString(retryAfter));
                return false;
            }
            boolean keep = clientKeepAlive(head);
            sendError(429, "rate limit exceeded for " + ip, rid, !keep, "Retry-After", Long.toString(retryAfter));
            return keep;
        }

        boolean websocket = WebSocketHandshake.isUpgradeRequest(head);
        if (websocket) {
            WebSocketHandshake.Rejection rej = WebSocketHandshake.validate(head);
            if (rej != null) {
                finishLocal(head, rid, 400, startNanos);
                sendErrorAndClose(400, "invalid WebSocket handshake: " + rej.message(), rid, bodyPending);
                return false;
            }
        }

        RequestContext rc = new RequestContext(ip, head.method(), head.path(), head.headers(), websocket);
        BackendPool pool = ctx.router.route(rc);
        int maxAttempts = Math.min(cfg.retry.maxAttempts, Math.max(1, pool.eligible().size()));
        List<Backend> excluded = new ArrayList<>();
        boolean idempotent = !bodyPending && (head.method().equals("GET") || head.method().equals("HEAD") || head.method().equals("OPTIONS"));
        boolean emptyRetryUsed = false;
        int attempts = 0;
        boolean continueSent = false;
        // Only body-less, non-upgrade requests may run on (and return) a pooled keep-alive backend socket
        BackendConnectionPool conns = ctx.backendConnections;
        boolean poolable = conns != null && !bodyPending && !websocket;
        String pinnedId = ctx.stickyEnabled ? StickySessions.findCookie(head.headers().getAll("Cookie"), ctx.stickyName) : null;

        attempt:
        while (true) {
            var sel = pool.selectAndReserve(rc, excluded, pinnedId, ctx.metrics);
            if (sel.isEmpty()) {
                if (attempts == 0) {
                    finishLocal(head, rid, 503, startNanos);
                    return errorKeepAlive(head, bodyPending, 503, "no healthy backend available", rid, "Retry-After", "5");
                }
                ctx.metrics.retryFailures.increment();
                finishLocal(head, rid, 502, startNanos);
                return errorKeepAlive(head, bodyPending, 502, "all " + attempts + " attempts to reach a backend failed", rid);
            }
            var reservation = sel.get();
            Backend b = reservation.backend();
            attempts++;
            Socket bs = null;
            boolean release = false;
            try {
                String setCookie = ctx.stickyEnabled && !b.id().equals(pinnedId)
                        ? StickySessions.setCookieValue(ctx.stickyName, b.id()) : null;
                boolean staleRetryUsed = false;
                while (true) {
                    // 1. reuse an idle pooled socket, else connect. After a stale pooled socket, the one free retry
                    // always uses a fresh connection to the same backend.
                    bs = null;
                    boolean pooled = false;
                    if (poolable && !staleRetryUsed) {
                        Optional<Socket> idle = conns.acquire(b.id());
                        if (idle.isPresent()) {
                            bs = idle.get();
                            pooled = true;
                        }
                    }
                    if (bs == null) {
                        bs = new Socket();
                        try {
                            bs.connect(new InetSocketAddress(b.host(), b.port()), cfg.timeouts.backendConnectMs);
                            bs.setTcpNoDelay(true);
                        } catch (IOException e) {
                            IoUtil.closeQuietly(bs);
                            if (e instanceof SocketTimeoutException) ctx.metrics.connectTimeouts.increment();
                            LOG.fine("connect to " + b + " failed: " + e);
                            b.recordPassiveFailure();
                            excluded.add(b);
                            if (attempts < maxAttempts) {
                                ctx.metrics.retries.increment();
                                continue attempt;
                            }
                            finishLocal(head, rid, 502, startNanos, b, attempts);
                            return errorKeepAlive(head, bodyPending, 502, "could not connect to backend " + b.id() + ": " + e.getMessage(), rid);
                        }
                    }
                    ExchangeOutcome oc = exchange(head, reqFraming, rid, reservation, bs, websocket,
                            idempotent && !emptyRetryUsed && cfg.retry.retryIdempotentOnEmptyResponse, continueSent, startNanos, attempts,
                            setCookie, pooled, poolable);
                    continueSent = oc.continueSent;
                    if (oc.stale) {
                        // pooled socket died before the first response byte: not the backend's fault, not a retry
                        LOG.fine("pooled socket to " + b + " was stale; retrying once on a new connection");
                        IoUtil.closeQuietly(bs);
                        staleRetryUsed = true;
                        continue;
                    }
                    if (oc.retry) {
                        emptyRetryUsed = true;
                        excluded.add(b);
                        ctx.metrics.retries.increment();
                        continue attempt;
                    }
                    release = oc.release;
                    return oc.keepAlive;
                }
            } finally {
                // release (only after the whole response reached the client) before the request stops counting as active
                try (reservation) {
                    if (release && !ctx.shuttingDown()) {
                        conns.release(b.id(), bs);
                    } else {
                        IoUtil.closeQuietly(bs);
                    }
                }
            }
        }
    }

    /**
     * @param stale   a pooled socket failed before any response byte: close it and retry once on a new socket
     * @param release the backend socket may go back to the pool
     */
    private record ExchangeOutcome(boolean keepAlive, boolean retry, boolean continueSent, boolean stale, boolean release) {
        ExchangeOutcome(boolean keepAlive, boolean retry, boolean continueSent) {
            this(keepAlive, retry, continueSent, false, false);
        }

        static ExchangeOutcome stale(boolean continueSent) {
            return new ExchangeOutcome(false, false, continueSent, true, false);
        }
    }

    /**
     * @param pooled   {@code bs} came from the pool: a failure before the first response byte is reported as stale
     * @param poolable the request may keep {@code bs} alive ({@code Connection: keep-alive}) and release it afterwards
     */
    private ExchangeOutcome exchange(HttpRequestHead head, BodyFraming reqFraming, String rid, BackendPool.SelectionResult reservation, Socket bs, boolean websocket,
                                     boolean mayRetryEmpty, boolean continueSent, long startNanos, int attempts, String setCookie,
                                     boolean pooled, boolean poolable) throws IOException {
        Backend b = reservation.backend();
        InputStream bin = new SocketBufferedInputStream(bs.getInputStream(), 16 * 1024);
        // tracked so a failed write to the backend can be told apart from the client failing to send its body
        TrackingOutputStream bout = new TrackingOutputStream(new BufferedOutputStream(bs.getOutputStream(), 16 * 1024));
        b.totalRequests().increment();

        // 2. forward request head + body
        HttpRequestHead fwd = ctx.rewriter.forRequest(head, ip, rid, websocket, poolable, socket instanceof javax.net.ssl.SSLSocket);
        try {
            bout.write(fwd.toBytes());
            if (reqFraming.hasBody()) {
                if (!continueSent && head.headers().hasToken("Expect", "100-continue")) {
                    out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    continueSent = true;
                }
                socket.setSoTimeout(cfg.timeouts.clientIdleMs);
                BodyCopier.copy(in, bout, reqFraming, cfg.limits.maxBodyBytes);
            }
            bout.flush();
        } catch (BodyTooLargeException e) {
            finishLocal(head, rid, 413, startNanos, b, attempts);
            sendErrorAndClose(413, e.getMessage(), rid, false);
            return new ExchangeOutcome(false, false, continueSent);
        } catch (IOException e) {
            // Without a body nothing is read from the client here, so the failure is the backend's; with a body,
            // only a failed write to the backend socket counts against the backend.
            boolean backendSide = !reqFraming.hasBody() || bout.failed;
            if (!backendSide) {
                return clientBodyFailed(head, rid, e, startNanos, b, attempts, continueSent);
            }
            if (pooled) {
                b.totalRequests().decrement(); // the retry on a new socket counts the request again
                return ExchangeOutcome.stale(continueSent);
            }
            // backend reset / closed before sending any response byte: same rule as EOF on the response head
            LOG.fine("forwarding request to " + b + " failed: " + e);
            b.recordPassiveFailure();
            if (mayRetryEmpty && !websocket) {
                return new ExchangeOutcome(false, true, continueSent);
            }
            finishLocal(head, rid, 502, startNanos, b, attempts);
            if (reqFraming.hasBody()) {
                // the rest of the client's body may still be unread: the connection cannot be reused
                sendErrorAndClose(502, "failed to forward request to backend " + b.id(), rid, true);
                return new ExchangeOutcome(false, false, continueSent);
            }
            return new ExchangeOutcome(sendError(502, "failed to forward request to backend " + b.id(), rid, !clientKeepAlive(head))
                    && clientKeepAlive(head), false, continueSent);
        }

        // 3. read response head(s)
        bs.setSoTimeout(cfg.timeouts.backendReadMs);
        HttpResponseHead resp;
        byte[] rawHead;
        boolean anyByte = false;
        while (true) {
            try {
                rawHead = HttpHeadReader.readHeadBytes(bin, 64 * 1024, HttpHeadReader.NO_HOOK);
                if (rawHead == null) {
                    throw new EOFException("backend closed before responding");
                }
                anyByte = true;
                resp = HttpHeadReader.parseResponse(rawHead);
            } catch (SocketTimeoutException e) {
                ctx.metrics.readTimeouts.increment();
                b.failures().increment();
                finishLocal(head, rid, 504, startNanos, b, attempts);
                return new ExchangeOutcome(sendError(504, "backend " + b.id() + " did not respond within " + cfg.timeouts.backendReadMs + " ms",
                        rid, !clientKeepAlive(head)) && clientKeepAlive(head), false, continueSent);
            } catch (HttpParseException e) {
                b.failures().increment();
                finishLocal(head, rid, 502, startNanos, b, attempts);
                return new ExchangeOutcome(sendError(502, "invalid response from backend " + b.id() + ": " + e.getMessage(), rid,
                        !clientKeepAlive(head)) && clientKeepAlive(head), false, continueSent);
            } catch (IOException e) {
                if (!anyByte && pooled) {
                    // idle pooled socket closed or reset by the backend before it answered
                    b.totalRequests().decrement();
                    return ExchangeOutcome.stale(continueSent);
                }
                if (!anyByte) {
                    b.recordPassiveFailure();
                    if (mayRetryEmpty && !websocket) {
                        return new ExchangeOutcome(false, true, continueSent);
                    }
                } else {
                    b.failures().increment();
                }
                finishLocal(head, rid, 502, startNanos, b, attempts);
                return new ExchangeOutcome(sendError(502, "backend " + b.id() + " closed the connection without a response", rid,
                        !clientKeepAlive(head)) && clientKeepAlive(head), false, continueSent);
            }
            if (resp.status() == 101) {
                if (websocket) {
                    break;
                }
                b.failures().increment();
                finishLocal(head, rid, 502, startNanos, b, attempts);
                return new ExchangeOutcome(sendError(502, "unexpected 101 from backend " + b.id(), rid, !clientKeepAlive(head))
                        && clientKeepAlive(head), false, continueSent);
            }
            if (resp.isInterim()) {
                if (resp.status() == 100 && continueSent) {
                    continue; // already answered 100-continue ourselves
                }
                out.write(ctx.rewriter.forResponse(resp, rid, true).toBytes());
                out.flush();
                continue;
            }
            break;
        }

        // 4a. WebSocket: relay 101 byte-for-byte, then tunnel
        if (websocket && resp.status() == 101) {
            out.write(rawHead);
            out.flush();
            finishLocal(head, rid, 101, startNanos, b, attempts);
            reservation.upgradeToTunnel();
            new TunnelRelay(rid, socket, in, out, bs, bin, bout, b, ctx.accessLog, cfg.timeouts.tunnelIdleMs).run();
            return new ExchangeOutcome(false, false, continueSent);
        }

        // 4b. normal response
        BodyFraming respFraming;
        try {
            respFraming = BodyFraming.forResponse(head.method(), resp);
        } catch (HttpParseException e) {
            b.failures().increment();
            finishLocal(head, rid, 502, startNanos, b, attempts);
            return new ExchangeOutcome(sendError(502, "invalid response framing from backend " + b.id(), rid, !clientKeepAlive(head))
                    && clientKeepAlive(head), false, continueSent);
        }
        boolean keepAlive = clientKeepAlive(head)
                && respFraming.type() != BodyFraming.Type.UNTIL_CLOSE
                && served < cfg.limits.maxRequestsPerConnection
                && !ctx.shuttingDown();
        HttpResponseHead outHead = ctx.rewriter.forResponse(resp, rid, keepAlive);
        if (setCookie != null) {
            outHead.headers().add("Set-Cookie", setCookie); // only the head is touched; the body still streams through
        }
        out.write(outHead.toBytes());
        long bytes;
        try {
            bytes = BodyCopier.copy(bin, out, respFraming, Long.MAX_VALUE);
            out.flush();
        } catch (IOException e) {
            if (out.failed) {
                ctx.metrics.clientAborts.increment();
            } else {
                if (e instanceof SocketTimeoutException) ctx.metrics.readTimeouts.increment();
                b.failures().increment();
            }
            finish(head, rid, resp.status(), startNanos, b, attempts, -1);
            return new ExchangeOutcome(false, false, continueSent);
        }
        finish(head, rid, resp.status(), startNanos, b, attempts, bytes);
        return new ExchangeOutcome(keepAlive, false, continueSent, false, poolable && reusable(resp, respFraming, b, bin));
    }

    /**
     * Connection reuse rule: the response was read completely with self-delimiting framing (Content-Length, chunked or no
     * body), is HTTP/1.1 without {@code Connection: close}, nothing extra is buffered, the backend is not DOWN and the
     * LB is not shutting down. Every other case (including UNTIL_CLOSE) closes the socket.
     */
    public static boolean reusable(HttpResponseHead resp, BodyFraming respFraming, Backend b, InputStream bin, boolean shuttingDown) throws IOException {
        if (shuttingDown || b.status() == BackendStatus.DOWN) {
            return false;
        }
        if (respFraming.type() == BodyFraming.Type.UNTIL_CLOSE) {
            return false;
        }
        if (!"HTTP/1.1".equals(resp.version()) || resp.headers().hasToken("Connection", "close")) {
            return false;
        }
        return bin.available() == 0; // unsolicited bytes after the response: framing cannot be trusted
    }

    private boolean reusable(HttpResponseHead resp, BodyFraming respFraming, Backend b, InputStream bin) {
        try {
            return reusable(resp, respFraming, b, bin, ctx.shuttingDown());
        } catch (IOException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ helpers

    /** The client failed while its request body was being forwarded: not a backend failure. */
    private ExchangeOutcome clientBodyFailed(HttpRequestHead head, String rid, IOException e, long startNanos, Backend b, int attempts,
                                             boolean continueSent) {
        LOG.fine("client " + ip + " failed while sending its request body: " + e);
        int status;
        String detail;
        if (e instanceof HttpParseException pe) {
            status = pe.status();
            detail = pe.getMessage();
        } else if (e instanceof SocketTimeoutException) {
            status = 408;
            detail = "request body not received within " + cfg.timeouts.clientIdleMs + " ms";
        } else {
            ctx.metrics.clientAborts.increment();
            status = 400;
            detail = "incomplete request body";
        }
        finishLocal(head, rid, status, startNanos, b, attempts);
        if (out.failed) {
            IoUtil.closeQuietly(socket);
        } else {
            sendErrorAndClose(status, detail, rid, true);
        }
        return new ExchangeOutcome(false, false, continueSent);
    }

    private boolean clientKeepAlive(HttpRequestHead head) {
        if (ctx.shuttingDown() || served >= cfg.limits.maxRequestsPerConnection) {
            return false;
        }
        if (head.headers().hasToken("Connection", "close")) {
            return false;
        }
        return !head.isHttp10() || head.headers().hasToken("Connection", "keep-alive");
    }

    private boolean errorKeepAlive(HttpRequestHead head, boolean bodyPending, int status, String detail, String rid, String... extra) throws IOException {
        if (bodyPending) {
            sendErrorAndClose(status, detail, rid, true, extra);
            return false;
        }
        boolean keep = clientKeepAlive(head);
        sendError(status, detail, rid, !keep, extra);
        return keep;
    }

    /** @return true (always) so callers can combine with keep-alive decisions */
    private boolean sendError(int status, String detail, String rid, boolean close, String... extra) throws IOException {
        out.write(SimpleResponses.build(status, detail, rid, close, extra));
        out.flush();
        return true;
    }

    /** Error with Connection: close; if the request body was not read, half-close and drain so the client sees it. */
    private void sendErrorAndClose(int status, String detail, String rid, boolean bodyUnread, String... extra) {
        try {
            out.write(SimpleResponses.build(status, detail, rid, true, extra));
            out.flush();
            IoUtil.lingerClose(socket, in, 64 * 1024, 1000);
        } catch (IOException e) {
            IoUtil.closeQuietly(socket);
        }
    }

    private void finishLocal(HttpRequestHead head, String rid, int status, long startNanos) {
        finish(head, rid, status, startNanos, null, 0, 0);
    }

    private void finishLocal(HttpRequestHead head, String rid, int status, long startNanos, Backend b, int attempts) {
        long ms = (System.nanoTime() - startNanos) / 1_000_000L;
        ctx.metrics.recordStatus(status);
        if (attempts > 1) (status == 101 ? ctx.metrics.retrySuccesses : ctx.metrics.retryFailures).increment();
        ctx.accessLog.request(rid, ip, head.requestLine(), b == null ? null : b.id(), status, 0, ms, attempts);
    }

    private void finish(HttpRequestHead head, String rid, int status, long startNanos, Backend b, int attempts, long bytes) {
        long ms = (System.nanoTime() - startNanos) / 1_000_000L;
        ctx.metrics.recordStatus(status);
        if (b != null && bytes >= 0) {
            b.recordLatency((System.nanoTime() - startNanos) / 1e6);
        }
        if (attempts > 1) (bytes >= 0 && status < 400 ? ctx.metrics.retrySuccesses : ctx.metrics.retryFailures).increment();
        ctx.accessLog.request(rid, ip, head.requestLine(), b == null ? null : b.id(), status, Math.max(0, bytes), ms, attempts);
    }

    /**
     * Buffered input for one socket, read by one thread at a time. Unlike {@link java.io.BufferedInputStream},
     * {@link #available()} answers from the buffer when it holds data instead of always asking the socket: the head
     * reader calls {@code available()} before every byte, which with {@code BufferedInputStream} costs one socket
     * {@code ioctl} (plus the socket lock) per head byte. Not synchronized (no monitor held around socket reads).
     */
    public static final class SocketBufferedInputStream extends InputStream {
        private final InputStream in;
        private final byte[] buf;
        private int pos;
        private int count;

        public SocketBufferedInputStream(InputStream in, int size) {
            this.in = in;
            this.buf = new byte[size];
        }

        private int fill() throws IOException {
            pos = 0;
            count = 0;
            int n;
            do {
                n = in.read(buf, 0, buf.length); // blocking read never returns 0 for len > 0; loop just in case
            } while (n == 0);
            if (n > 0) {
                count = n;
            }
            return n;
        }

        @Override
        public int read() throws IOException {
            if (pos >= count && fill() <= 0) {
                return -1;
            }
            return buf[pos++] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            java.util.Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) {
                return 0;
            }
            int avail = count - pos;
            if (avail <= 0) {
                if (len >= buf.length) {
                    return in.read(b, off, len); // large read: bypass the buffer
                }
                if (fill() <= 0) {
                    return -1;
                }
                avail = count;
            }
            int n = Math.min(avail, len);
            System.arraycopy(buf, pos, b, off, n);
            pos += n;
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            if (n <= 0) {
                return 0;
            }
            int avail = count - pos;
            if (avail > 0) {
                int k = (int) Math.min(avail, n);
                pos += k;
                return k;
            }
            return in.skip(n);
        }

        @Override
        public int available() throws IOException {
            int avail = count - pos;
            return avail > 0 ? avail : in.available();
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    /** Output stream that remembers whether a write to the client failed (client abort vs backend failure). */
    static final class TrackingOutputStream extends FilterOutputStream {
        volatile boolean failed;

        TrackingOutputStream(OutputStream o) {
            super(o);
        }

        @Override
        public void write(int b) throws IOException {
            try {
                out.write(b);
            } catch (IOException e) {
                failed = true;
                throw e;
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            try {
                out.write(b, off, len);
            } catch (IOException e) {
                failed = true;
                throw e;
            }
        }

        @Override
        public void flush() throws IOException {
            try {
                out.flush();
            } catch (IOException e) {
                failed = true;
                throw e;
            }
        }
    }
}
