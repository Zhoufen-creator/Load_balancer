package ltm.lb.common.util;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;

public final class IoUtil {
    private IoUtil() {
    }

    public static void closeQuietly(Closeable c) {
        if (c == null) {
            return;
        }
        try {
            c.close();
        } catch (IOException | RuntimeException ignored) {
            // ignore
        }
    }

    public static void closeQuietly(Socket s) {
        if (s == null) {
            return;
        }
        try {
            s.close();
        } catch (IOException | RuntimeException ignored) {
            // ignore
        }
    }

    /**
     * Half-close the output and drain up to {@code maxBytes} of input for at most {@code maxMs}, so the peer receives
     * a response that was written before the request body was consumed (avoids a TCP RST destroying it).
     */
    public static void lingerClose(Socket s, InputStream in, int maxBytes, int maxMs) {
        try {
            if (s instanceof javax.net.ssl.SSLSocket) return; // finally closes TLS with close_notify
            s.shutdownOutput();
            long deadline = System.nanoTime() + maxMs * 1_000_000L;
            byte[] buf = new byte[4096];
            int total = 0;
            while (total < maxBytes) {
                long remaining = (deadline - System.nanoTime()) / 1_000_000L;
                if (remaining <= 0) {
                    break;
                }
                s.setSoTimeout((int) Math.max(1, remaining));
                int n = in.read(buf);
                if (n < 0) {
                    break;
                }
                total += n;
            }
        } catch (IOException | RuntimeException ignored) {
            // ignore
        } finally {
            closeQuietly(s);
        }
    }

    public static boolean isLoopback(String ip) {
        if (ip == null) {
            return false;
        }
        return ip.startsWith("127.") || ip.equals("::1") || ip.equals("0:0:0:0:0:0:0:1");
    }
}
