package ltm.lb.backend;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

import ltm.lb.common.http.Headers;
import ltm.lb.common.server.MiniHttpServer;
import ltm.lb.common.server.MiniHttpServer.Request;
import ltm.lb.common.server.MiniHttpServer.Response;

/** Demo backend (API.md §4). Several instances run with different id/port/color. */
public final class BackendApp {
    private static final Logger LOG = Logger.getLogger(BackendApp.class.getName());

    public record Options(String id, String host, int port, String color, int delayMs, int maxConcurrent, int cpuWorkMs,
            String register) {
        /** Options without CPU work (cpuWorkMs = 0). */
        public Options(String id, String host, int port, String color, int delayMs, int maxConcurrent, String register) {
            this(id, host, port, color, delayMs, maxConcurrent, 0, register);
        }
    }

    private final Options opts;
    private final FaultState fault;
    private final Semaphore capacity;
    private final AtomicLong requestCount = new AtomicLong();
    /** Business requests holding or waiting for a permit (API.md §4.5). */
    private final AtomicInteger inFlight = new AtomicInteger();
    private final CpuWork cpuWork;
    private final MetricsEndpoint metrics;
    private final long startNanos = System.nanoTime();
    private final LiveSocketHub live;
    private final MiniHttpServer server;
    private volatile RegisterClient registerClient;
    private String pageTemplate;

    public BackendApp(Options opts) {
        this.opts = opts;
        this.fault = new FaultState(opts.delayMs());
        this.capacity = opts.maxConcurrent() > 0 ? new Semaphore(opts.maxConcurrent(), true) : null;
        this.cpuWork = new CpuWork(opts.cpuWorkMs());
        this.metrics = new MetricsEndpoint(opts.id(), startNanos, opts.maxConcurrent(), inFlight::get, requestCount::get);
        this.live = new LiveSocketHub(opts.id(), opts.color(), startNanos);
        this.server = new MiniHttpServer("backend-" + opts.id());
        server.decorator((req, resp) -> resp.headers().set("X-Served-By", opts.id()));
        server.route("GET", "/", r -> work(r, this::page));
        server.route("GET", "/index.html", r -> work(r, this::page));
        server.staticFiles("/static/", "public");
        server.route("GET", "/health", this::health);
        server.route("GET", "/metrics", metrics::handle);
        server.route("GET", "/api/info", r -> work(r, this::info));
        Workloads tasks = new Workloads(opts.id());
        server.route("GET", "/api/prime", r -> work(r, tasks::prime));
        server.route("GET", "/api/sleep", r -> work(r, tasks::sleep));
        server.route("GET", "/api/image/resize", r -> work(r, tasks::image));
        server.route("GET", "/api/headers", r -> work(r, this::headers));
        server.route("GET", "/slow", this::slow);
        server.route("POST", "/echo", r -> work(r, this::echo));
        server.route("POST", "/admin/health", this::adminHealth);
        server.route("POST", "/admin/delay", this::adminDelay);
        server.route("POST", "/admin/cpu-work", this::adminCpuWork);
        server.websocket("/ws/live", live);
    }

    public BackendApp start() throws IOException {
        server.start(opts.host(), opts.port());
        live.start();
        metrics.start();
        if (opts.register() != null) {
            registerClient = new RegisterClient(opts.register(), opts.id(), opts.host(), server.port(),
                    requestCount::get, live::clients);
            registerClient.start();
        }
        return this;
    }

    public int port() {
        return server.port();
    }

    public String id() {
        return opts.id();
    }

    public FaultState fault() {
        return fault;
    }

    public CpuWork cpuWork() {
        return cpuWork;
    }

    /** Business requests currently holding or waiting for a permit. */
    public int inFlight() {
        return inFlight.get();
    }

    /** Graceful stop: refuse new connections, let in-flight requests finish (≤ 2 s), close WebSockets with 1001. */
    public void stop() {
        if (registerClient != null) {
            registerClient.stop();
        }
        server.stopAccepting();
        server.awaitIdle(2000);
        live.stop();
        metrics.stop();
        server.stop();
    }

    /** Hard stop (for tests simulating a crash): close everything immediately. */
    public void kill() {
        if (registerClient != null) {
            registerClient.kill();
        }
        live.stop();
        metrics.stop();
        server.stop();
    }

    // ------------------------------------------------------------------ handlers

    private interface Work {
        Response run(Request r) throws Exception;
    }

    /**
     * Business request pipeline (ARCHITECTURE §16): acquire permit → CPU work → artificial delay → respond →
     * release permit. {@code inFlight} covers the whole span, including the wait for the permit.
     */
    private Response work(Request r, Work w) throws Exception {
        inFlight.incrementAndGet();
        try {
            if (capacity != null) {
                capacity.acquire();
            }
            try {
                cpuWork.run();
                int d = fault.delayMs();
                if (d > 0) {
                    Thread.sleep(d);
                }
                requestCount.incrementAndGet();
                return w.run(r);
            } finally {
                if (capacity != null) {
                    capacity.release();
                }
            }
        } finally {
            inFlight.decrementAndGet();
        }
    }

    private Response page(Request r) throws IOException {
        if (pageTemplate == null) {
            try (InputStream in = BackendApp.class.getClassLoader().getResourceAsStream("public/index.html")) {
                pageTemplate = in == null ? "<h1>Served by {{ID}}</h1>" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        String html = pageTemplate.replace("{{ID}}", opts.id()).replace("{{COLOR}}", opts.color());
        return Response.html(200, html).header("Cache-Control", "no-store");
    }

    private Response health(Request r) {
        Map<String, Object> m = new LinkedHashMap<>();
        boolean ok = fault.healthy();
        m.put("status", ok ? "UP" : "DOWN");
        m.put("id", opts.id());
        return Response.json(ok ? 200 : 503, m);
    }

    private Response info(Request r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", opts.id());
        m.put("color", opts.color());
        m.put("requestCount", requestCount.get());
        m.put("activeWsClients", live.clients());
        m.put("delayMs", fault.delayMs());
        m.put("healthy", fault.healthy());
        m.put("uptimeSec", (System.nanoTime() - startNanos) / 1_000_000_000L);
        m.put("forwardedFor", r.headers().get("X-Forwarded-For"));
        m.put("requestId", r.headers().get("X-Request-Id"));
        return Response.json(200, m).chunked("1".equals(r.param("chunked")));
    }

    private Response headers(Request r) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (Headers.Field f : r.headers().fields()) {
            String k = f.name().toLowerCase(Locale.ROOT);
            Object prev = m.get(k);
            if (prev == null) {
                m.put(k, f.value());
            } else if (prev instanceof List<?> l) {
                @SuppressWarnings("unchecked")
                List<String> ls = (List<String>) l;
                ls.add(f.value());
            } else {
                List<String> ls = new java.util.ArrayList<>();
                ls.add((String) prev);
                ls.add(f.value());
                m.put(k, ls);
            }
        }
        return Response.json(200, m);
    }

    private Response slow(Request r) throws InterruptedException {
        int ms;
        try {
            ms = Integer.parseInt(r.param("ms") == null ? "0" : r.param("ms"));
        } catch (NumberFormatException e) {
            return Response.text(400, "400 Bad Request: ms must be an integer\n");
        }
        if (ms < 0 || ms > 60000) {
            return Response.text(400, "400 Bad Request: ms must be 0..60000\n");
        }
        requestCount.incrementAndGet();
        Thread.sleep(ms);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", opts.id());
        m.put("sleptMs", ms);
        return Response.json(200, m);
    }

    private Response echo(Request r) {
        String ct = r.headers().get("Content-Type");
        return new Response(200, ct == null ? "application/octet-stream" : ct, r.body());
    }

    private Response forbidThroughLb(Request r) {
        if (r.headers().contains("X-Forwarded-For")) {
            return Response.text(403, "403 Forbidden: admin endpoints must be called directly on the backend\n");
        }
        return null;
    }

    private Response adminHealth(Request r) {
        Response f = forbidThroughLb(r);
        if (f != null) {
            return f;
        }
        String state = r.param("state");
        if (!"up".equals(state) && !"down".equals(state)) {
            return Response.text(400, "400 Bad Request: state must be up or down\n");
        }
        fault.healthy("up".equals(state));
        LOG.info("backend " + opts.id() + " healthy=" + fault.healthy());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", opts.id());
        m.put("healthy", fault.healthy());
        return Response.json(200, m);
    }

    private Response adminDelay(Request r) {
        Response f = forbidThroughLb(r);
        if (f != null) {
            return f;
        }
        int ms;
        try {
            ms = Integer.parseInt(r.param("ms"));
        } catch (NumberFormatException e) {
            return Response.text(400, "400 Bad Request: ms must be an integer\n");
        }
        if (ms < 0 || ms > 60000) {
            return Response.text(400, "400 Bad Request: ms must be 0..60000\n");
        }
        fault.delayMs(ms);
        LOG.info("backend " + opts.id() + " delayMs=" + ms);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", opts.id());
        m.put("delayMs", ms);
        return Response.json(200, m);
    }

    private Response adminCpuWork(Request r) {
        Response f = forbidThroughLb(r);
        if (f != null) {
            return f;
        }
        int ms;
        try {
            ms = Integer.parseInt(r.param("ms"));
        } catch (NumberFormatException e) {
            return Response.text(400, "400 Bad Request: ms must be an integer\n");
        }
        if (ms < 0 || ms > CpuWork.MAX_MS) {
            return Response.text(400, "400 Bad Request: ms must be 0.." + CpuWork.MAX_MS + "\n");
        }
        cpuWork.ms(ms);
        LOG.info("backend " + opts.id() + " cpuWorkMs=" + ms);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", opts.id());
        m.put("cpuWorkMs", ms);
        return Response.json(200, m);
    }

    // ------------------------------------------------------------------ main

    static String defaultColor(String id) {
        return switch (id.toUpperCase(Locale.ROOT)) {
            case "A" -> "#1565c0";
            case "B" -> "#2e7d32";
            case "C" -> "#e65100";
            case "D" -> "#6a1b9a";
            default -> "#455a64";
        };
    }

    public static Options parseArgs(String[] args) {
        String id = null;
        String host = "0.0.0.0";
        int port = -1;
        String color = null;
        int delay = 0;
        int maxc = 0;
        int cpuWorkMs = 0;
        String register = null;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            String v = i + 1 < args.length ? args[i + 1] : null;
            switch (a) {
                case "--id" -> { id = req(a, v); i++; }
                case "--host" -> { host = req(a, v); i++; }
                case "--port" -> { port = Integer.parseInt(req(a, v)); i++; }
                case "--color" -> { color = req(a, v); i++; }
                case "--delay-ms" -> { delay = Integer.parseInt(req(a, v)); i++; }
                case "--max-concurrent" -> { maxc = Integer.parseInt(req(a, v)); i++; }
                case "--cpu-work-ms" -> { cpuWorkMs = CpuWork.check(Integer.parseInt(req(a, v))); i++; }
                case "--register" -> { register = req(a, v); i++; }
                default -> throw new IllegalArgumentException("unknown argument " + a);
            }
        }
        if (id == null || port < 0) {
            throw new IllegalArgumentException("--id and --port are required");
        }
        if (register != null) {
            RegisterClient.parse(register);
        }
        return new Options(id, host, port, color == null ? defaultColor(id) : color, delay, maxc, cpuWorkMs, register);
    }

    private static String req(String flag, String v) {
        if (v == null) {
            throw new IllegalArgumentException(flag + " needs a value");
        }
        return v;
    }

    public static void main(String[] args) {
        System.setProperty("java.util.logging.SimpleFormatter.format", "%1$tT %4$s %5$s%6$s%n");
        Options o;
        try {
            o = parseArgs(args);
        } catch (RuntimeException e) {
            System.err.println("error: " + e.getMessage());
            System.err.println("usage: java -jar backend.jar --id B --port 9002 [--host 0.0.0.0] [--color #2e7d32] [--delay-ms 0] [--max-concurrent 0] [--cpu-work-ms 0] [--register ws://127.0.0.1:8081/ws/register]");
            System.exit(2);
            return;
        }
        BackendApp app = new BackendApp(o);
        Workloads.warmupImages();
        try {
            app.start();
        } catch (IOException e) {
            System.err.println("error: cannot listen on " + o.host() + ":" + o.port() + " - " + e.getMessage());
            System.exit(1);
            return;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            LOG.info("backend " + o.id() + " shutting down");
            app.stop();
        }, "shutdown"));
        LOG.info("backend " + o.id() + " listening on " + o.host() + ":" + app.port() + " color=" + o.color()
                + " delayMs=" + o.delayMs() + " maxConcurrent=" + o.maxConcurrent() + " cpuWorkMs=" + o.cpuWorkMs());
    }
}
