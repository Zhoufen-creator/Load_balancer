package ltm.lb.balancer.health;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

import ltm.lb.balancer.core.Backend;

/** One health probe with our own socket code: GET {path}, success ⇔ 2xx status line within timeout. */
public final class HealthProbe {
    public record Result(boolean ok, long ms, String error) {
    }

    private final String path;
    private final int timeoutMs;

    public HealthProbe(String path, int timeoutMs) {
        this.path = path;
        this.timeoutMs = timeoutMs;
    }

    public Result probe(Backend b) {
        long start = System.nanoTime();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(b.host(), b.port()), timeoutMs);
            long deadline = start + timeoutMs * 1_000_000L;
            s.setSoTimeout(remaining(deadline));
            OutputStream out = s.getOutputStream();
            String req = "GET " + path + " HTTP/1.1\r\nHost: " + b.host() + ":" + b.port()
                    + "\r\nUser-Agent: ltm-lb-health\r\nConnection: close\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = new BufferedInputStream(s.getInputStream());
            StringBuilder line = new StringBuilder();
            int c;
            while (true) {
                s.setSoTimeout(remaining(deadline));
                c = in.read();
                if (c < 0 || c == '\n' || line.length() > 200) {
                    break;
                }
                line.append((char) c);
            }
            long ms = (System.nanoTime() - start) / 1_000_000L;
            String sl = line.toString().trim();
            if (!sl.startsWith("HTTP/1.") || sl.length() < 12) {
                return new Result(false, ms, "bad status line");
            }
            int code = Integer.parseInt(sl.substring(9, 12));
            if (code >= 200 && code < 300) {
                return new Result(true, ms, null);
            }
            return new Result(false, ms, "status " + code);
        } catch (ConnectException e) {
            return new Result(false, elapsed(start), "connection refused");
        } catch (SocketTimeoutException e) {
            return new Result(false, elapsed(start), "timeout");
        } catch (IOException | RuntimeException e) {
            return new Result(false, elapsed(start), e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
        }
    }

    private static long elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000L;
    }

    private static int remaining(long deadline) throws SocketTimeoutException {
        long ms = (deadline - System.nanoTime()) / 1_000_000L;
        if (ms <= 0) {
            throw new SocketTimeoutException("probe timeout");
        }
        return (int) ms;
    }
}
