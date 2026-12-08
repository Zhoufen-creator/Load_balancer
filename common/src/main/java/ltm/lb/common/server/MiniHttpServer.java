package ltm.lb.common.server;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

import ltm.lb.common.http.BodyCopier;
import ltm.lb.common.http.BodyFraming;
import ltm.lb.common.http.Headers;
import ltm.lb.common.http.HttpHeadReader;
import ltm.lb.common.http.HttpParseException;
import ltm.lb.common.http.HttpRequestHead;
import ltm.lb.common.http.HttpResponseHead;
import ltm.lb.common.http.HttpStatus;
import ltm.lb.common.http.SimpleResponses;
import ltm.lb.common.util.IoUtil;
import ltm.lb.common.util.Json;
import ltm.lb.common.ws.FrameCodec;
import ltm.lb.common.ws.WebSocketHandshake;
import ltm.lb.common.ws.WebSocketSession;

/**
 * Small blocking HTTP/1.1 server (one virtual thread per connection) with exact-path routes, classpath static files and
 * WebSocket routes. Used by the LB admin plane and by the demo backend.
 */
public final class MiniHttpServer {
    private static final Logger LOG = Logger.getLogger(MiniHttpServer.class.getName());

    // ---------------------------------------------------------------- API types

    public record Request(HttpRequestHead head, byte[] body, String remoteIp, Map<String, String> query) {
        public String param(String name) {
            return query.get(name);
        }

        public String method() {
            return head.method();
        }

        public String path() {
            return head.path();
        }

        public Headers headers() {
            return head.headers();
        }

        public String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    public static final class Response {
        private final int status;
        private final Headers headers = new Headers();
        private final byte[] body;
        private boolean chunked;

        public Response(int status, String contentType, byte[] body) {
            this.status = status;
            this.body = body == null ? new byte[0] : body;
            if (contentType != null) {
                headers.add("Content-Type", contentType);
            }
        }

        public static Response json(int status, Object o) {
            return new Response(status, "application/json; charset=utf-8", Json.toJson(o).getBytes(StandardCharsets.UTF_8));
        }

        public static Response text(int status, String s) {
            return new Response(status, "text/plain; charset=utf-8", s.getBytes(StandardCharsets.UTF_8));
        }

        public static Response html(int status, String s) {
            return new Response(status, "text/html; charset=utf-8", s.getBytes(StandardCharsets.UTF_8));
        }

        public Response header(String name, String value) {
            headers.add(name, value);
            return this;
        }

        public Response chunked(boolean c) {
            this.chunked = c;
            return this;
        }

        public int status() {
            return status;
        }

        public byte[] body() {
            return body;
        }

        public Headers headers() {
            return headers;
        }
    }

    @FunctionalInterface
    public interface Handler {
        Response handle(Request req) throws Exception;
    }

    public interface WsHandler {
        default void onOpen(WebSocketSession session, Request req) throws IOException {
        }

        default void onMessage(WebSocketSession session, WebSocketSession.Message msg) throws IOException {
        }

        default void onClose(WebSocketSession session) {
        }
    }

    /** Runs before routing; return a response to short-circuit (e.g. 401), or null to continue. */
    @FunctionalInterface
    public interface Filter {
        Response check(Request req);
    }

    /** Hook to decorate every response (e.g. add X-Served-By). */
    @FunctionalInterface
    public interface ResponseDecorator {
        void decorate(Request req, Response resp);
    }

    // ---------------------------------------------------------------- config

    private final String name;
    private final Map<String, Handler> routes = new ConcurrentHashMap<>();
    private final Map<String, WsHandler> wsRoutes = new ConcurrentHashMap<>();
    private final Map<String, String> staticDirs = new LinkedHashMap<>();
    private final List<Filter> filters = new ArrayList<>();
    private ResponseDecorator decorator = (r, s) -> { };
    private int headerTimeoutMs = 10_000;
    private int idleTimeoutMs = 30_000;
    private int maxHeaderBytes = 16 * 1024;
    private long maxBodyBytes = 10L * 1024 * 1024;
    private int maxWsMessageBytes = 64 * 1024;

    // ---------------------------------------------------------------- state

    private volatile ServerSocket serverSocket;
    private volatile boolean stopping;
    private final Set<Socket> connections = ConcurrentHashMap.newKeySet();
    private final Set<WebSocketSession> sessions = ConcurrentHashMap.newKeySet();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicLong sessionIds = new AtomicLong();
    private Thread acceptor;

    public MiniHttpServer(String name) {
        this.name = name;
    }

    public MiniHttpServer route(String method, String path, Handler h) {
        routes.put(method.toUpperCase() + " " + path, h);
        return this;
    }

    public MiniHttpServer websocket(String path, WsHandler h) {
        wsRoutes.put(path, h);
        return this;
    }

    /** Serve classpath resources under {@code classpathDir} for paths starting with {@code urlPrefix}. */
    public MiniHttpServer staticFiles(String urlPrefix, String classpathDir) {
        staticDirs.put(urlPrefix, classpathDir);
        return this;
    }

    public MiniHttpServer filter(Filter f) {
        filters.add(f);
        return this;
    }

    public MiniHttpServer decorator(ResponseDecorator d) {
        this.decorator = d;
        return this;
    }

    public MiniHttpServer maxWsMessageBytes(int n) {
        this.maxWsMessageBytes = n;
        return this;
    }

    public MiniHttpServer timeouts(int headerMs, int idleMs) {
        this.headerTimeoutMs = headerMs;
        this.idleTimeoutMs = idleMs;
        return this;
    }

    public Set<WebSocketSession> sessions() {
        return sessions;
    }

    public int inFlight() {
        return inFlight.get();
    }

    // ---------------------------------------------------------------- lifecycle

    public MiniHttpServer start(String host, int port) throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(InetAddress.getByName(host), port), 512);
        serverSocket = ss;
        acceptor = Thread.ofPlatform().name(name + "-acceptor").daemon(false).start(this::acceptLoop);
        return this;
    }

    public int port() {
        return serverSocket.getLocalPort();
    }

    /** Stop accepting new connections. */
    public void stopAccepting() {
        stopping = true;
        IoUtil.closeQuietly(serverSocket);
    }

    /** Wait until no request is in flight or the timeout passes. */
    public boolean awaitIdle(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (inFlight.get() > 0 && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return inFlight.get() == 0;
    }

    /** Full stop: stop accepting, close WebSockets with 1001, close every connection. */
    public void stop() {
        stopAccepting();
        for (WebSocketSession s : sessions) {
            s.close(FrameCodec.CLOSE_GOING_AWAY, "server shutting down");
        }
        for (Socket s : connections) {
            IoUtil.closeQuietly(s);
        }
    }

    private void acceptLoop() {
        var factory = Thread.ofVirtual().name(name + "-", 0).factory();
        while (!stopping) {
            Socket s;
            try {
                s = serverSocket.accept();
            } catch (IOException e) {
                if (stopping || serverSocket.isClosed()) {
                    return;
                }
                LOG.log(Level.FINE, name + " accept failed", e);
                continue;
            }
            try {
                factory.newThread(() -> handleConnection(s)).start();
            } catch (RuntimeException e) {
                IoUtil.closeQuietly(s);
            }
        }
    }

    // ---------------------------------------------------------------- connection handling

    private void handleConnection(Socket socket) {
        connections.add(socket);
        try {
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(socket.getInputStream(), 16 * 1024);
            OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 16 * 1024);
            String ip = socket.getInetAddress().getHostAddress();
            boolean first = true;
            while (!stopping || first) {
                HttpRequestHead head;
                try {
                    head = readHead(socket, in, first);
                } catch (SocketTimeoutException e) {
                    return;
                } catch (HttpParseException e) {
                    out.write(SimpleResponses.build(e.status(), e.getMessage(), null, true));
                    out.flush();
                    return;
                }
                first = false;
                if (head == null) {
                    return;
                }
                if (WebSocketHandshake.isUpgradeRequest(head) && wsRoutes.containsKey(head.path())) {
                    handleWebSocket(socket, in, out, head, ip);
                    return;
                }
                inFlight.incrementAndGet();
                boolean keepAlive;
                try {
                    keepAlive = handleRequest(socket, in, out, head, ip);
                } finally {
                    inFlight.decrementAndGet();
                }
                if (!keepAlive) {
                    return;
                }
            }
        } catch (SocketException | java.io.EOFException e) {
            // client went away
        } catch (IOException e) {
            LOG.log(Level.FINE, name + " connection error", e);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, name + " connection crashed", e);
        } finally {
            connections.remove(socket);
            IoUtil.closeQuietly(socket);
        }
    }

    private HttpRequestHead readHead(Socket socket, InputStream in, boolean first) throws IOException {
        long[] deadline = {0};
        socket.setSoTimeout(first ? headerTimeoutMs : idleTimeoutMs);
        return HttpHeadReader.readRequest(in, maxHeaderBytes, n -> {
            if (n > 0) {
                if (deadline[0] == 0) {
                    deadline[0] = System.nanoTime() + headerTimeoutMs * 1_000_000L;
                }
                long rem = (deadline[0] - System.nanoTime()) / 1_000_000L;
                if (rem <= 0) {
                    throw new HttpParseException(408, "request head not received in time");
                }
                socket.setSoTimeout((int) rem);
            }
        });
    }

    private boolean handleRequest(Socket socket, InputStream in, OutputStream out, HttpRequestHead head, String ip) throws IOException {
        boolean close = head.headers().hasToken("Connection", "close")
                || (head.isHttp10() && !head.headers().hasToken("Connection", "keep-alive"))
                || stopping;
        byte[] body;
        try {
            BodyFraming framing = BodyFraming.forRequest(head, maxBodyBytes);
            socket.setSoTimeout(Math.max(headerTimeoutMs, 30_000));
            body = BodyCopier.readFully(in, framing, maxBodyBytes);
        } catch (HttpParseException e) {
            out.write(SimpleResponses.build(e.status(), e.getMessage(), null, true));
            out.flush();
            return false;
        }
        Request req = new Request(head, body, ip, parseQuery(head.query()));
        Response resp;
        try {
            resp = dispatch(req);
        } catch (Exception e) {
            LOG.log(Level.WARNING, name + " handler failed for " + head.requestLine(), e);
            resp = Response.text(500, "500 Internal Server Error: " + e + "\n");
        }
        try {
            decorator.decorate(req, resp);
        } catch (RuntimeException e) {
            LOG.log(Level.FINE, "decorator failed", e);
        }
        writeResponse(out, req, resp, close);
        return !close;
    }

    private Response dispatch(Request req) throws Exception {
        for (Filter f : filters) {
            Response r = f.check(req);
            if (r != null) {
                return r;
            }
        }
        String method = req.method().equals("HEAD") ? "GET" : req.method();
        Handler h = routes.get(method + " " + req.path());
        if (h != null) {
            return h.handle(req);
        }
        if (method.equals("GET")) {
            Response r = serveStatic(req.path());
            if (r != null) {
                return r;
            }
        }
        boolean otherMethod = routes.keySet().stream().anyMatch(k -> k.endsWith(" " + req.path()));
        if (otherMethod) {
            return Response.text(405, "405 Method Not Allowed\n");
        }
        return Response.text(404, "404 Not Found: " + req.path() + "\n");
    }

    private Response serveStatic(String path) throws IOException {
        for (Map.Entry<String, String> e : staticDirs.entrySet()) {
            String prefix = e.getKey();
            if (!path.startsWith(prefix)) {
                continue;
            }
            String rel = path.substring(prefix.length());
            if (rel.isEmpty() || rel.endsWith("/")) {
                rel = rel + "index.html";
            }
            if (rel.contains("..") || rel.contains("\\")) {
                return Response.text(400, "400 Bad Request: invalid path\n");
            }
            String res = e.getValue() + "/" + rel;
            try (InputStream is = MiniHttpServer.class.getClassLoader().getResourceAsStream(res)) {
                if (is != null) {
                    Response r = new Response(200, contentType(rel), is.readAllBytes());
                    r.header("Cache-Control", "no-cache");
                    return r;
                }
            }
        }
        return null;
    }

    private static String contentType(String file) {
        String f = file.toLowerCase();
        if (f.endsWith(".html")) {
            return "text/html; charset=utf-8";
        }
        if (f.endsWith(".js")) {
            return "application/javascript; charset=utf-8";
        }
        if (f.endsWith(".css")) {
            return "text/css; charset=utf-8";
        }
        if (f.endsWith(".json")) {
            return "application/json; charset=utf-8";
        }
        if (f.endsWith(".svg")) {
            return "image/svg+xml";
        }
        if (f.endsWith(".png")) {
            return "image/png";
        }
        if (f.endsWith(".ico")) {
            return "image/x-icon";
        }
        return "application/octet-stream";
    }

    private void writeResponse(OutputStream out, Request req, Response resp, boolean close) throws IOException {
        Headers h = resp.headers();
        boolean head = req.method().equals("HEAD");
        boolean noBody = resp.status() == 204 || resp.status() == 304;
        if (resp.chunked && !noBody) {
            h.set("Transfer-Encoding", "chunked");
            h.remove("Content-Length");
        } else if (!noBody) {
            h.set("Content-Length", Integer.toString(resp.body().length));
        }
        h.set("Connection", close ? "close" : "keep-alive");
        out.write(new HttpResponseHead("HTTP/1.1", resp.status(), HttpStatus.reason(resp.status()), h).toBytes());
        if (!head && !noBody) {
            byte[] b = resp.body();
            if (resp.chunked) {
                int half = b.length / 2;
                writeChunk(out, b, 0, half);
                writeChunk(out, b, half, b.length - half);
                out.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            } else {
                out.write(b);
            }
        }
        out.flush();
    }

    private static void writeChunk(OutputStream out, byte[] b, int off, int len) throws IOException {
        if (len == 0) {
            return;
        }
        out.write((Integer.toHexString(len) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.write(b, off, len);
        out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
    }

    private void handleWebSocket(Socket socket, InputStream in, OutputStream out, HttpRequestHead head, String ip) throws IOException {
        Request req = new Request(head, new byte[0], ip, parseQuery(head.query()));
        for (Filter f : filters) {
            Response r = f.check(req);
            if (r != null) {
                writeResponse(out, req, r, true);
                return;
            }
        }
        WebSocketHandshake.Rejection rej = WebSocketHandshake.validate(head);
        if (rej != null) {
            Response r = Response.text(rej.status(), rej.status() + " " + HttpStatus.reason(rej.status()) + ": " + rej.message() + "\n");
            if (rej.status() == 426) {
                r.header("Sec-WebSocket-Version", "13");
            }
            decorator.decorate(req, r);
            writeResponse(out, req, r, true);
            return;
        }
        HttpResponseHead resp = WebSocketHandshake.serverResponse(head.headers().get("Sec-WebSocket-Key"));
        Response tmp = new Response(101, null, null);
        decorator.decorate(req, tmp);
        for (Headers.Field f : tmp.headers().fields()) {
            resp.headers().add(f.name(), f.value());
        }
        out.write(resp.toBytes());
        out.flush();
        socket.setSoTimeout(0);
        WsHandler handler = wsRoutes.get(head.path());
        WebSocketSession session = new WebSocketSession("s-" + sessionIds.incrementAndGet(), socket, in, out, true, maxWsMessageBytes);
        sessions.add(session);
        try {
            handler.onOpen(session, req);
            while (true) {
                WebSocketSession.Message m = session.readMessage();
                if (m == null) {
                    break;
                }
                handler.onMessage(session, m);
            }
        } catch (IOException e) {
            // closed / protocol error (close already sent)
        } finally {
            sessions.remove(session);
            session.closeNow();
            try {
                handler.onClose(session);
            } catch (RuntimeException e) {
                LOG.log(Level.FINE, "onClose failed", e);
            }
        }
    }

    public static Map<String, String> parseQuery(String q) {
        Map<String, String> m = new LinkedHashMap<>();
        if (q == null || q.isEmpty()) {
            return m;
        }
        for (String part : q.split("&")) {
            if (part.isEmpty()) {
                continue;
            }
            int eq = part.indexOf('=');
            try {
                String k = URLDecoder.decode(eq < 0 ? part : part.substring(0, eq), StandardCharsets.UTF_8);
                String v = eq < 0 ? "" : URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
                m.putIfAbsent(k, v);
            } catch (IllegalArgumentException ignored) {
                // skip bad escape
            }
        }
        return m;
    }
}
