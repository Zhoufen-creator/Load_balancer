package ltm.lb.balancer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.ConsoleHandler;
import java.util.logging.FileHandler;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import ltm.lb.balancer.config.ConfigLoader;
import ltm.lb.balancer.config.LbConfig;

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
        setupLogging(cfg.logging);
        Logger log = Logger.getLogger(App.class.getName());
        LoadBalancer lb = new LoadBalancer(cfg);
        try {
            lb.start();
        } catch (IOException e) {
            log.severe("cannot start: " + e.getMessage() + " (is the port already in use?)");
            System.exit(1);
            return;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            lb.stop();
            for (Handler h : Logger.getLogger("").getHandlers()) {
                h.flush();
            }
        }, "lb-shutdown"));
        String dataHost = cfg.listen.host.equals("0.0.0.0") ? "127.0.0.1" : cfg.listen.host;
        log.info("""
                
                ==================================================================
                 LTM Load Balancer started  (config %s)
                   data plane : http://%s:%d/   (listening on %s)
                   dashboard  : http://%s:%d/
                   algorithm  : %s   backends: %d   health: every %d ms
                ==================================================================""".formatted(
                configPath, dataHost, lb.port(), cfg.listen.host, cfg.admin.host, lb.adminPort(), cfg.algorithm, cfg.backends.size(),
                cfg.healthCheck.intervalMs));
    }

    /** One-line formatter, console + rotating file logs/lb.log (5 × 5 MB). */
    static void setupLogging(LbConfig.Logging lc) {
        Logger root = Logger.getLogger("");
        for (Handler h : root.getHandlers()) {
            root.removeHandler(h);
        }
        Level level = Level.parse(lc.level);
        Formatter f = new Formatter() {
            @Override
            public String format(LogRecord r) {
                String lvl = r.getLevel().getName();
                String src = r.getLoggerName() == null ? "" : r.getLoggerName().substring(r.getLoggerName().lastIndexOf('.') + 1);
                String msg = formatMessage(r);
                StringBuilder sb = new StringBuilder();
                sb.append(String.format("%1$tH:%1$tM:%1$tS.%1$tL", r.getMillis())).append(' ').append(String.format("%-7s", lvl))
                        .append(' ').append(String.format("%-14s", src)).append(' ').append(msg).append(System.lineSeparator());
                if (r.getThrown() != null) {
                    sb.append("    ").append(r.getThrown()).append(System.lineSeparator());
                }
                return sb.toString();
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
        root.addHandler(ch);
        try {
            Files.createDirectories(Path.of(lc.dir));
            FileHandler fh = new FileHandler(Path.of(lc.dir, "lb.%g.log").toString(), 5 * 1024 * 1024, 5, true);
            fh.setLevel(level);
            fh.setFormatter(f);
            fh.setEncoding("UTF-8");
            root.addHandler(fh);
        } catch (IOException e) {
            System.err.println("warning: cannot open log file in " + lc.dir + ": " + e.getMessage());
        }
        root.setLevel(level);
    }
}
