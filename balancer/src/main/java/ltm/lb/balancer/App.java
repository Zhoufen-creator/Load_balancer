package ltm.lb.balancer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.ConsoleHandler;
import java.util.logging.FileHandler;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import ltm.lb.balancer.config.ConfigLoader;
import ltm.lb.balancer.config.LbConfig;
import ltm.lb.balancer.metrics.AccessLog;

/** Entry point: load + validate config, wire components, start planes, install the shutdown hook. */
public final class App {
    private App() {
    }

    public static void main(String[] args) {
        String configPath = "config/lb.json";
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--config") && i + 1 < args.length) {
                configPath = args[++i];
            } else if (args[i].equals("--help") || args[i].equals("-h")) {
                System.out.println("usage: java -jar balancer.jar [--config config/lb.json]");
                return;
            } else {
                System.err.println("error: unknown argument " + args[i]);
                System.err.println("usage: java -jar balancer.jar [--config config/lb.json]");
                System.exit(2);
            }
        }
        LbConfig cfg;
        try {
            cfg = ConfigLoader.load(Path.of(configPath));
        } catch (ConfigLoader.ConfigException e) {
            System.err.println("Invalid configuration (" + configPath + "):");
            for (String p : e.problems()) {
                System.err.println("  - " + p);
            }
            System.exit(2);
            return;
        }
        String guard = System.getenv("MEMORY_GUARD_ENABLED");
        if (guard != null) {
            if (!guard.equalsIgnoreCase("true") && !guard.equalsIgnoreCase("false")) {
                throw new IllegalArgumentException("MEMORY_GUARD_ENABLED must be true or false");
            }
            cfg.scoring.memoryGuardEnabled = Boolean.parseBoolean(guard);
        }
        setupLogging(cfg.logging);
        Logger log = Logger.getLogger(App.class.getName());
        LoadBalancer lb = new LoadBalancer(cfg);
        try {
            String tlsPort = System.getenv("LB_TLS_PORT");
            if (tlsPort == null) {
                lb.start();
            } else {
                var env = System.getenv();
                var tls = ltm.lb.balancer.proxy.TlsListener.load(Integer.parseInt(tlsPort),
                        Path.of(env.getOrDefault("LB_TLS_STORE", "/run/secrets/server.p12")),
                        Path.of(env.getOrDefault("LB_TLS_PASSWORD_FILE", "/run/secrets/tls-password")));
                lb.start(tls);
                log.info("HTTPS and WSS listening on port " + tls.port());
            }
        } catch (IOException e) {
            log.severe("cannot start: " + e.getMessage() + " (is the port already in use?)");
            System.exit(1);
            return;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            lb.stop();
            // Drain the background access-log writer and switch it to synchronous writes. It publishes straight to the
            // handlers below, which the JUL shutdown hook (running concurrently) cannot close: see KeepOpenHandler.
            AccessLog.shutdownShared(5000);
            flushLogHandlers();
        }, "lb-shutdown"));
        String dataHost = cfg.listen.host.equals("0.0.0.0") ? "127.0.0.1" : cfg.listen.host;
        log.info("""
                
                ==================================================================
                 LTM Load Balancer started  (config %s)
                   data plane : http://%s:%d/   (listening on %s)
                   dashboard  : http://%s:%d/
                   algorithm  : %s   backends: %d   health: every %d ms
                ==================================================================""".formatted(
                configPath, dataHost, lb.port(), cfg.listen.host, cfg.admin.host, lb.adminPort(), ltm.lb.balancer.strategy.Strategies.canonicalName(cfg.algorithm), cfg.backends.size(),
                cfg.healthCheck.intervalMs));
    }

    /** The real console/file handlers (root only holds {@link KeepOpenHandler} wrappers around them). */
    private static volatile List<Handler> logHandlers = List.of();

    static void flushLogHandlers() {
        for (Handler h : logHandlers) {
            try {
                h.flush();
            } catch (RuntimeException ignored) {
                // best effort at shutdown
            }
        }
    }

    /**
     * Root-logger wrapper whose {@code close()} only flushes. {@code LogManager}'s own shutdown hook resets the logger tree
     * (closing every root handler) concurrently with ours; without this wrapper it could close the file handler before the
     * access-log writer has written its last lines. The real handlers stay open (and flush per record) until the JVM exits,
     * so lines logged during or after our shutdown hook still reach console and file.
     */
    static final class KeepOpenHandler extends Handler {
        private final Handler delegate;

        KeepOpenHandler(Handler delegate) {
            this.delegate = delegate;
            setLevel(delegate.getLevel());
        }

        @Override
        public void publish(LogRecord r) {
            delegate.publish(r);
        }

        @Override
        public void flush() {
            delegate.flush();
        }

        @Override
        public void close() {
            delegate.flush();
        }
    }

    /** One-line formatter, console + rotating file logs/lb.log (5 × 5 MB). */
    static void setupLogging(LbConfig.Logging lc) {
        Logger root = Logger.getLogger("");
        for (Handler h : root.getHandlers()) {
            root.removeHandler(h);
        }
        List<Handler> handlers = new ArrayList<>();
        Level level = Level.parse(lc.level);
        Formatter f = new Formatter() {
            @Override
            public String format(LogRecord r) {
                return formatLine(r, formatMessage(r));
            }
        };
        ConsoleHandler ch = new ConsoleHandler();
        ch.setLevel(level);
        ch.setFormatter(f);
        try {
            ch.setEncoding("UTF-8");
        } catch (Exception ignored) {
            // keep default
        }
        handlers.add(ch);
        try {
            Files.createDirectories(Path.of(lc.dir));
            FileHandler fh = new FileHandler(Path.of(lc.dir, "lb.%g.log").toString(), 5 * 1024 * 1024, 5, true);
            fh.setLevel(level);
            fh.setFormatter(f);
            fh.setEncoding("UTF-8");
            handlers.add(fh);
        } catch (IOException e) {
            System.err.println("warning: cannot open log file in " + lc.dir + ": " + e.getMessage());
        }
        for (Handler h : handlers) {
            root.addHandler(new KeepOpenHandler(h));
        }
        logHandlers = List.copyOf(handlers);
        AccessLog.publishTo(handlers.toArray(new Handler[0]));
        root.setLevel(level);
    }

    /**
     * One log line: {@code HH:mm:ss.SSS LEVEL   source         message}. Built by hand instead of three
     * {@code String.format} calls (each parses its pattern and the {@code %t} one allocates a Calendar): this runs once per
     * access-log line.
     */
    static String formatLine(LogRecord r, String msg) {
        String lvl = r.getLevel().getName();
        String name = r.getLoggerName();
        String src = name == null ? "" : name.substring(name.lastIndexOf('.') + 1);
        LocalTime t = LocalTime.ofInstant(r.getInstant(), ZoneId.systemDefault());
        StringBuilder sb = new StringBuilder(40 + msg.length());
        pad2(sb, t.getHour()).append(':');
        pad2(sb, t.getMinute()).append(':');
        pad2(sb, t.getSecond()).append('.');
        int ms = t.getNano() / 1_000_000;
        if (ms < 100) {
            sb.append('0');
        }
        pad2(sb, ms).append(' ');
        padRight(sb, lvl, 7).append(' ');
        padRight(sb, src, 14).append(' ').append(msg).append(System.lineSeparator());
        if (r.getThrown() != null) {
            sb.append("    ").append(r.getThrown()).append(System.lineSeparator());
        }
        return sb.toString();
    }

    private static StringBuilder pad2(StringBuilder sb, int v) {
        if (v < 10) {
            sb.append('0');
        }
        return sb.append(v);
    }

    private static StringBuilder padRight(StringBuilder sb, String s, int width) {
        sb.append(s);
        for (int i = s.length(); i < width; i++) {
            sb.append(' ');
        }
        return sb;
    }
}
