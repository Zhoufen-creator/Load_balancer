package ltm.lb.balancer.proxy;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.metrics.AccessLog;
import ltm.lb.balancer.metrics.Metrics;
import ltm.lb.common.util.IoUtil;

/** Opaque bidirectional byte tunnel after a WebSocket 101 (ARCHITECTURE §6). */
public final class TunnelRelay implements Closeable {
    private static final AtomicInteger SEQ = new AtomicInteger();

    private final String rid;
    private final Socket client;
    private final InputStream clientIn;
    private final OutputStream clientOut;
    private final Socket backendSocket;
    private final InputStream backendIn;
    private final OutputStream backendOut;
    private final Backend backend;
    private final Metrics metrics;
    private final AccessLog accessLog;
    private final long idleNanos;
    private final AtomicLong lastActivity = new AtomicLong(System.nanoTime());
    private final AtomicLong up = new AtomicLong();
    private final AtomicLong down = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile String reason = "unknown";

    public TunnelRelay(String rid, Socket client, InputStream clientIn, OutputStream clientOut, Socket backendSocket, InputStream backendIn,
                       OutputStream backendOut, Backend backend, Metrics metrics, AccessLog accessLog, long idleMs) {
        this.rid = rid;
        this.client = client;
        this.clientIn = clientIn;
        this.clientOut = clientOut;
        this.backendSocket = backendSocket;
        this.backendIn = backendIn;
        this.backendOut = backendOut;
        this.backend = backend;
        this.metrics = metrics;
        this.accessLog = accessLog;
        this.idleNanos = idleMs * 1_000_000L;
    }

    /** Runs the backend→client pump on the calling thread; returns when the tunnel is closed. */
    public void run() {
        long start = System.nanoTime();
        backend.activeTunnels().incrementAndGet();
        metrics.activeTunnels.incrementAndGet();
        backend.registerTunnel(this);
        try {
            int soTimeout = (int) Math.max(1, Math.min(idleNanos / 1_000_000L, 30_000L));
            client.setSoTimeout(soTimeout);
            backendSocket.setSoTimeout(soTimeout);
            Thread.ofVirtual().name("tunnel-up-" + SEQ.incrementAndGet())
                    .start(() -> pump(clientIn, backendOut, up, "client closed", "backend write failed"));
            pump(backendIn, clientOut, down, "backend closed", "client write failed");
        } catch (IOException e) {
            close("setup failed: " + e.getMessage());
        } finally {
            close(reason);
            backend.activeTunnels().decrementAndGet();
            metrics.activeTunnels.decrementAndGet();
            backend.unregisterTunnel(this);
            accessLog.tunnel(rid, backend.id(), (System.nanoTime() - start) / 1_000_000L, up.get(), down.get(), reason);
        }
    }

    private void pump(InputStream in, OutputStream out, AtomicLong counter, String eofReason, String writeFailReason) {
        byte[] buf = new byte[16 * 1024];
        try {
            while (!closed.get()) {
                int n;
                try {
                    n = in.read(buf);
                } catch (SocketTimeoutException e) {
                    if (System.nanoTime() - lastActivity.get() > idleNanos) {
                        close("idle timeout");
                        return;
                    }
                    continue;
                }
                if (n < 0) {
                    close(eofReason);
                    return;
                }
                lastActivity.set(System.nanoTime());
                try {
                    out.write(buf, 0, n);
                    out.flush();
                } catch (IOException e) {
                    close(writeFailReason);
                    return;
                }
                counter.addAndGet(n);
            }
        } catch (IOException e) {
            close(closed.get() ? reason : "io error: " + e.getMessage());
        }
    }

    public void close(String why) {
        if (closed.compareAndSet(false, true)) {
            reason = why;
            IoUtil.closeQuietly(client);
            IoUtil.closeQuietly(backendSocket);
        }
    }

    /** Called when the backend goes DOWN. */
    @Override
    public void close() {
        close("backend down");
    }
}
