package ltm.lb.balancer.proxy;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadFactory;
import java.util.logging.Level;
import java.util.logging.Logger;

import ltm.lb.balancer.limit.ConnectionLimiter;
import ltm.lb.common.http.SimpleResponses;
import ltm.lb.common.util.IoUtil;

/** Data plane acceptor: owns the ServerSocket, enforces connection caps, one virtual thread per connection. */
public final class ProxyServer {
    private static final Logger LOG = Logger.getLogger(ProxyServer.class.getName());

    private final ProxyContext ctx;
    private ServerSocket serverSocket;
    private Thread acceptor;
    private volatile boolean stopping;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();

    public ProxyServer(ProxyContext ctx) {
        this.ctx = ctx;
    }

    public ProxyServer start(String host, int port) throws IOException {
        return start(host, port, new ServerSocket());
    }

    public ProxyServer start(String host, TlsListener tls) throws IOException {
        return start(host, tls.port(), tls.socket());
    }

    private ProxyServer start(String host, int port, ServerSocket ss) throws IOException {
        serverSocket = ss;
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(InetAddress.getByName(host), port), 1024);
        acceptor = Thread.ofPlatform().name("lb-acceptor").daemon(false).start(this::acceptLoop);
        return this;
    }

    public int port() {
        return serverSocket.getLocalPort();
    }

    private void acceptLoop() {
        ThreadFactory clientThreads = Thread.ofVirtual().name("client-", 0).factory();
        while (!stopping) {
            Socket s;
            try {
                s = serverSocket.accept();
            } catch (IOException e) {
                if (stopping || serverSocket.isClosed()) {
                    return;
                }
                LOG.log(Level.WARNING, "accept failed", e);
                continue;
            }
            try {
                String ip = s.getInetAddress().getHostAddress();
                ConnectionLimiter.Result r = ctx.connectionLimiter.tryOpen(ip);
                if (r != ConnectionLimiter.Result.OK) {
                    // Do not perform an extra handshake outside the connection limit.
                    if (s instanceof javax.net.ssl.SSLSocket) IoUtil.closeQuietly(s);
                    else clientThreads.newThread(() -> reject(s, ip, r)).start();
                    continue;
                }
                ctx.metrics.activeConnections.incrementAndGet();
                clients.add(s);
                clientThreads.newThread(() -> {
                    try {
                        new ClientConnection(s, ctx).run();
                    } finally {
                        clients.remove(s);
                        IoUtil.closeQuietly(s);
                        ctx.connectionLimiter.release(ip);
                        ctx.metrics.activeConnections.decrementAndGet();
                    }
                }).start();
            } catch (RuntimeException e) {
                // never let the acceptor die (R6)
                LOG.log(Level.WARNING, "failed to start client thread", e);
                IoUtil.closeQuietly(s);
            }
        }
    }

    private void reject(Socket s, String ip, ConnectionLimiter.Result r) {
        try {
            s.setSoTimeout(1000);
            OutputStream out = s.getOutputStream();
            byte[] resp = r == ConnectionLimiter.Result.PER_IP
                    ? SimpleResponses.build(429, "too many concurrent connections from " + ip, null, true, "Retry-After", "1")
                    : SimpleResponses.build(503, "too many concurrent connections", null, true, "Retry-After", "5");
            ctx.metrics.recordStatus(r == ConnectionLimiter.Result.PER_IP ? 429 : 503);
            if (r == ConnectionLimiter.Result.PER_IP) {
                ctx.metrics.rateLimited.increment();
            }
            out.write(resp);
            out.flush();
            IoUtil.lingerClose(s, s.getInputStream(), 64 * 1024, 500);
        } catch (IOException e) {
            IoUtil.closeQuietly(s);
        }
    }

    /** Stop accepting new connections. */
    public void stopAccepting() {
        stopping = true;
        IoUtil.closeQuietly(serverSocket);
    }

    /** Close every remaining client connection (idle keep-alive connections at shutdown). */
    public void closeAll() {
        for (Socket s : clients) {
            IoUtil.closeQuietly(s);
        }
    }
}
