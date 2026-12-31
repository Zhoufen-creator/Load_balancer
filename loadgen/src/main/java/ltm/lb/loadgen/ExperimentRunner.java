package ltm.lb.loadgen;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import ltm.lb.loadgen.AdminClient.AdminException;

/**
 * {@code loadgen experiment} compares algorithms and writes CSV and Markdown results.
 * The admin WebSocket switches algorithms and reports each run to the LB.
 *
 * <p>{@link #run(String[], PrintStream, PrintStream)} returns the exit code (0 normal, 2 bad arguments or unknown
 * algorithm, 3 admin connection failed or command rejected) and never calls {@code System.exit}.
 */
public final class ExperimentRunner {

    static final String DWS = "DYNAMIC_WEIGHTED_SCORING";
    private static final String[] WEIGHT_KEYS = {"cpu", "mem", "load", "latency"};
    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    // ------------------------------------------------------------------ arguments

    /** Parsed and validated command line. */
    static final class Config {
        String url;
        String admin;
        String adminToken;
        List<String> algorithms;
        int requests;
        int durationS;
        int concurrency;
        int repeats = 3;
        int warmupRequests = 200;
        int warmupSeconds;
        int pauseS = 5;
        String scenario = "-";
        String label = "main";
        double[] weights;
        String selection;
        double midrunAtS = -1;
        String midrunUrl;
        final List<String> afterRun = new ArrayList<>();
        String certificate;
        String out = "reports/experiments";
        int timeoutMs = 10000;
        Workload workload;

        static Config parse(String[] args) {
            int from = args.length > 0 && "experiment".equals(args[0]) ? 1 : 0;
            Map<String, String> single = new LinkedHashMap<>();
            List<String> afterRuns = new ArrayList<>();
            for (int i = from; i < args.length; i++) {
                if (!args[i].startsWith("--")) {
                    throw new IllegalArgumentException("unexpected argument " + args[i]);
                }
                String k = args[i].substring(2);
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("--" + k + " needs a value");
                }
                String v = args[++i];
                switch (k) {
                    case "after-run" -> afterRuns.add(v);
                    case "url", "ca-cert", "admin", "admin-token", "algorithms", "requests", "duration-s", "concurrency", "repeats", "warmup-requests", "warmup-s", "pause-s",
                            "scenario", "label", "weights", "selection", "midrun", "out", "timeout-ms", "task", "mode", "seed" -> single.put(k, v);
                    default -> throw new IllegalArgumentException("unknown option --" + k);
                }
            }
            Config c = new Config();
            c.certificate = single.get("ca-cert");
            c.url = need(single, "url");
            c.admin = need(single, "admin");
            checkUri(c.url, "--url", "http", "https");
            c.workload = new Workload(URI.create(c.url), single.getOrDefault("task", "url"),
                    single.getOrDefault("mode", "medium"), Long.parseLong(single.getOrDefault("seed", "42")));
            checkUri(c.admin, "--admin", "ws", "wss");
            c.adminToken = single.get("admin-token");
            c.algorithms = new ArrayList<>();
            for (String a : need(single, "algorithms").split(",")) {
                String n = a.trim().toUpperCase(Locale.ROOT);
                if (n.equals("LEAST_CONNECTIONS")) {
                    n = "LEAST_ACTIVE_REQUESTS";
                }
                if (n.isEmpty()) {
                    throw new IllegalArgumentException("--algorithms has an empty entry");
                }
                if (c.algorithms.contains(n)) {
                    throw new IllegalArgumentException("--algorithms lists " + n + " twice");
                }
                c.algorithms.add(n);
            }
            boolean hasReq = single.containsKey("requests");
            boolean hasDur = single.containsKey("duration-s");
            if (hasReq == hasDur) {
                throw new IllegalArgumentException("exactly one of --requests and --duration-s is required");
            }
            if (hasReq) {
                c.requests = num(single, "requests", 1);
            } else {
                c.durationS = num(single, "duration-s", 1);
            }
            c.concurrency = Integer.parseInt(need(single, "concurrency").trim());
            if (c.concurrency < 1) {
                throw new IllegalArgumentException("--concurrency must be >= 1");
            }
            c.repeats = single.containsKey("repeats") ? num(single, "repeats", 1) : c.repeats;
            if (single.containsKey("warmup-s")) {
                if (single.containsKey("warmup-requests")) throw new IllegalArgumentException("Choose one warmup unit");
                c.warmupSeconds = num(single, "warmup-s", 1);
                c.warmupRequests = 0;
            }
            c.warmupRequests = single.containsKey("warmup-requests") ? num(single, "warmup-requests", 0) : c.warmupRequests;
            c.pauseS = single.containsKey("pause-s") ? num(single, "pause-s", 0) : c.pauseS;
            c.timeoutMs = single.containsKey("timeout-ms") ? num(single, "timeout-ms", 1) : c.timeoutMs;
            c.scenario = single.getOrDefault("scenario", c.scenario);
            c.label = single.getOrDefault("label", c.label);
            if (c.scenario.isBlank() || c.label.isBlank()) {
                throw new IllegalArgumentException("--scenario and --label must not be blank");
            }
            c.out = single.getOrDefault("out", c.out);
            if (single.containsKey("weights")) {
                String[] parts = single.get("weights").split(",");
                if (parts.length != 4) {
                    throw new IllegalArgumentException("--weights needs 4 numbers: cpu,mem,load,latency");
                }
                c.weights = new double[4];
                double sum = 0;
                for (int i = 0; i < 4; i++) {
                    try {
                        c.weights[i] = Double.parseDouble(parts[i].trim());
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("--weights: '" + parts[i].trim() + "' is not a number");
                    }
                    if (!(c.weights[i] >= 0) || Double.isInfinite(c.weights[i])) {
                        throw new IllegalArgumentException("--weights values must be >= 0");
                    }
                    sum += c.weights[i];
                }
                if (sum <= 0) {
                    throw new IllegalArgumentException("--weights must not be all 0");
                }
            }
            if (single.containsKey("selection")) {
                String s = single.get("selection").trim().toUpperCase(Locale.ROOT);
                if (!s.equals("P2C") && !s.equals("BEST")) {
                    throw new IllegalArgumentException("--selection must be P2C or BEST");
                }
                c.selection = s;
            }
            if (single.containsKey("midrun")) {
                String m = single.get("midrun");
                int colon = m.indexOf(':');
                if (colon < 1) {
                    throw new IllegalArgumentException("--midrun must look like SECONDS:URL");
                }
                try {
                    c.midrunAtS = Double.parseDouble(m.substring(0, colon).trim());
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("--midrun: seconds is not a number");
                }
                if (!(c.midrunAtS >= 0)) {
                    throw new IllegalArgumentException("--midrun: seconds must be >= 0");
                }
                c.midrunUrl = m.substring(colon + 1);
                checkUri(c.midrunUrl, "--midrun URL", "http", "https");
            }
            for (String u : afterRuns) {
                checkUri(u, "--after-run", "http", "https");
                c.afterRun.add(u);
            }
            return c;
        }

        private static String need(Map<String, String> m, String k) {
            String v = m.get(k);
            if (v == null || v.isBlank()) {
                throw new IllegalArgumentException("--" + k + " is required");
            }
            return v;
        }

        private static int num(Map<String, String> m, String k, int min) {
            int v;
            try {
                v = Integer.parseInt(m.get(k).trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("--" + k + " must be an integer");
            }
            if (v < min) {
                throw new IllegalArgumentException("--" + k + " must be >= " + min);
            }
            return v;
        }

        private static void checkUri(String s, String what, String... schemes) {
            URI u;
            try {
                u = URI.create(s);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(what + " is not a valid URL: " + s);
            }
            String sc = u.getScheme();
            boolean ok = false;
            for (String x : schemes) {
                ok |= x.equalsIgnoreCase(sc);
            }
            if (!ok || u.getHost() == null) {
                throw new IllegalArgumentException(what + " must be a " + String.join("/", schemes) + " URL with a host: " + s);
            }
        }
    }

    // ------------------------------------------------------------------ entry points

    /** Run with the process console. */
    public static int run(String[] args) {
        return run(args, System.out, System.err);
    }

    /**
     * Run the experiment. {@code args} are the CLI options, with or without a leading {@code experiment}.
     *
     * @return 0 normal, 2 bad arguments or unknown algorithm, 3 admin connection failed or command rejected (or the
     *         report could not be written)
     */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        Config cfg;
        try {
            cfg = Config.parse(args);
        } catch (IllegalArgumentException e) {
            err.println("error: " + e.getMessage());
            err.println("usage: loadgen experiment --url URL --admin WS_URL --algorithms A,B (--requests N | --duration-s T) --concurrency C [options]");
            return 2;
        }
        ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
        HttpClient http;
        try {
            http = LoadGen.httpClient(cfg.timeoutMs, exec, cfg.certificate);
        } catch (IllegalArgumentException e) {
            exec.shutdownNow();
            err.println(e.getMessage());
            return 2;
        }
        AdminClient admin = null;
        try {
            try {
                admin = AdminClient.connect(http, cfg.admin, cfg.adminToken, cfg.timeoutMs);
            } catch (AdminException e) {
                err.println("error: " + e.getMessage());
                return 3;
            }
            return new ExperimentRunner(cfg, admin, http, exec, out, err).execute();
        } finally {
            if (admin != null) {
                admin.close();
            }
            exec.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ one run

    /** The summary of one measured run. */
    record RunResult(String algorithm, int repeat, String selection, Map<String, Double> weights, long requests, int concurrency, double durationS,
            double throughput, double p50, double p95, double p99, long errors, Map<String, Double> share, Map<String, Double> taskP95,
            Map<String, Number> telemetry) {
    }

    private final Config cfg;
    private final AdminClient admin;
    private final HttpClient http;
    private final ExecutorService exec;
    private final PrintStream out;
    private final PrintStream err;
    private final List<RunResult> results = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();

    ExperimentRunner(Config cfg, AdminClient admin, HttpClient http, ExecutorService exec, PrintStream out, PrintStream err) {
        this.cfg = cfg;
        this.admin = admin;
        this.http = http;
        this.exec = exec;
        this.out = out;
        this.err = err;
    }

    int execute() {
        Set<String> known = new LinkedHashSet<>();
        JsonObject hello = admin.hello();
        if (hello != null && hello.has("algorithms") && hello.get("algorithms").isJsonArray()) {
            hello.getAsJsonArray("algorithms").forEach(e -> known.add(e.getAsString()));
        }
        for (String a : cfg.algorithms) {
            if (!known.contains(a)) {
                err.println("error: algorithm " + a + " is not offered by the LB (hello.algorithms: " + String.join(", ", known) + ")");
                return 2;
            }
        }
        JsonObject first = admin.firstSnapshot();
        String original = first != null && first.has("algorithm") && first.get("algorithm").isJsonPrimitive() ? first.get("algorithm").getAsString() : null;
        String stamp = LocalDateTime.now().format(FILE_TS);
        out.printf("Experiment %s/%s: %s, %d repeat(s), concurrency %d, %s%n", cfg.scenario, cfg.label, String.join(",", cfg.algorithms), cfg.repeats,
                cfg.concurrency, cfg.durationS > 0 ? cfg.durationS + " s per run" : cfg.requests + " requests per run");
        boolean touched = false;
        int code = 0;
        try {
            int total = cfg.repeats * cfg.algorithms.size();
            int n = 0;
            for (int r = 1; r <= cfg.repeats; r++) {
                for (String alg : ExperimentSummary.rotate(cfg.algorithms, r - 1)) {
                    n++;
                    touched = true;
                    runOne(alg, r);
                    if (n < total && cfg.pauseS > 0) {
                        Thread.sleep(cfg.pauseS * 1000L);
                    }
                }
            }
        } catch (AdminException e) {
            err.println("error: " + e.getMessage());
            code = 3;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("error: interrupted");
            code = 3;
        } catch (RuntimeException e) {
            err.println("error: " + e);
            code = 3;
        } finally {
            if (touched && original != null) {
                try {
                    admin.command("set_algorithm", obj("algorithm", original));
                    out.println("Restored algorithm " + original);
                } catch (AdminException e) {
                    String w = "could not restore algorithm " + original + ": " + e.getMessage();
                    warnings.add(w);
                    err.println("warning: " + w);
                    if (code == 0) {
                        code = 3;
                    }
                }
            }
            if (!results.isEmpty()) {
                try {
                    writeReports(stamp);
                } catch (IOException e) {
                    err.println("error: cannot write the report: " + e.getMessage());
                    if (code == 0) {
                        code = 3;
                    }
                }
            }
        }
        return code;
    }

    private void runOne(String alg, int repeat) throws AdminException, InterruptedException {
        admin.command("set_algorithm", obj("algorithm", alg));
        String selection = null;
        Map<String, Double> weights = null;
        if (DWS.equals(alg)) {
            if (cfg.weights != null) {
                JsonObject p = new JsonObject();
                for (int i = 0; i < 4; i++) {
                    p.addProperty(WEIGHT_KEYS[i], cfg.weights[i]);
                }
                weights = numberMap(admin.command("set_scoring_weights", p));
                if (weights == null) {
                    double sum = 0;
                    for (double w : cfg.weights) {
                        sum += w;
                    }
                    weights = new LinkedHashMap<>();
                    for (int i = 0; i < 4; i++) {
                        weights.put(WEIGHT_KEYS[i], cfg.weights[i] / sum);
                    }
                }
            }
            if (cfg.selection != null) {
                admin.command("set_scoring_selection", obj("selection", cfg.selection));
                selection = cfg.selection;
            }
            JsonObject snap = admin.latestSnapshot();
            JsonObject scoring = snap != null && snap.has("scoring") && snap.get("scoring").isJsonObject() ? snap.getAsJsonObject("scoring") : null;
            if (scoring != null) {
                if (weights == null && scoring.has("weights")) {
                    weights = numberMap(scoring.get("weights"));
                }
                if (selection == null && scoring.has("selection") && scoring.get("selection").isJsonPrimitive()) {
                    selection = scoring.get("selection").getAsString();
                }
            }
        }

        if (cfg.warmupRequests > 0 || cfg.warmupSeconds > 0) {
            LoadGen.runLoad(http, exec, cfg.workload, cfg.warmupRequests, cfg.warmupSeconds, cfg.concurrency, cfg.timeoutMs, false);
        }

        var telemetry = new Telemetry();
        admin.boundary(telemetry);
        String tag = alg + " run " + repeat;
        AtomicBoolean fired = new AtomicBoolean();
        Thread mid = null;
        if (cfg.midrunUrl != null) {
            long delayMs = (long) (cfg.midrunAtS * 1000);
            mid = Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    return;
                }
                fired.set(true);
                post(cfg.midrunUrl, "midrun POST (" + tag + ")");
            });
        }
        LoadGen.Phase phase = LoadGen.runLoad(http, exec, cfg.workload, cfg.requests, cfg.durationS, cfg.concurrency, cfg.timeoutMs, false);
        if (mid != null) {
            if (fired.get()) {
                mid.join();
            } else {
                mid.interrupt();
                warn(String.format(Locale.ROOT, "midrun POST missed in %s: the measured phase ended after %.1f s, before %.1f s", tag, phase.secs(),
                        cfg.midrunAtS));
            }
        }
        admin.boundary(null);
        for (String u : cfg.afterRun) {
            post(u, "after-run POST (" + tag + ")");
        }

        RunResult res = summarize(alg, repeat, selection, weights, phase, telemetry);
        results.add(res);
        out.println(runLine(res));
        sendResult(res);
    }

    private RunResult summarize(String alg, int repeat, String selection, Map<String, Double> weights, LoadGen.Phase phase, Telemetry telemetry) {
        LoadGen.Stats st = phase.stats();
        List<Double> lat = st.sortedLatencies();
        long total = st.total();
        long ok2xx = st.status.entrySet().stream().filter(e -> e.getKey() >= 200 && e.getKey() < 300).mapToLong(e -> e.getValue().sum()).sum();
        long servedTotal = st.servedBy.values().stream().mapToLong(LongAdder::sum).sum();
        Map<String, Double> share = new LinkedHashMap<>();
        new java.util.TreeMap<>(st.servedBy).forEach((k, v) -> share.put(k, (double) v.sum() / Math.max(1, servedTotal)));
        Map<String, Double> taskP95 = new LinkedHashMap<>();
        st.byTask.forEach((task, stats) -> {
            var samples = stats.sortedLatencies();
            if (!samples.isEmpty()) taskP95.put(task, ExperimentSummary.percentile(samples, 95));
        });
        var columns = telemetry.columns();
        columns.put("successRps", ok2xx / Math.max(phase.secs(), 1e-9));
        for (String task : Workload.TASKS) {
            var part = st.byTask.get(task);
            if (part != null) {
                columns.put("requests_" + task, part.total());
                columns.put("failed_" + task, part.failed.sum());
            }
        }
        return new RunResult(alg, repeat, selection, weights, total, cfg.concurrency, phase.secs(), total / Math.max(phase.secs(), 1e-9),
                ExperimentSummary.percentile(lat, 50), ExperimentSummary.percentile(lat, 95), ExperimentSummary.percentile(lat, 99), total - ok2xx,
                share, taskP95, columns);
    }

    private void sendResult(RunResult r) {
        JsonObject p = new JsonObject();
        p.addProperty("scenario", cfg.scenario);
        p.addProperty("label", cfg.label);
        p.addProperty("algorithm", r.algorithm());
        p.addProperty("repeat", r.repeat());
        if (r.selection() == null) {
            p.add("selection", JsonNull.INSTANCE);
        } else {
            p.addProperty("selection", r.selection());
        }
        if (r.weights() == null) {
            p.add("weights", JsonNull.INSTANCE);
        } else {
            p.add("weights", toJson(r.weights()));
        }
        p.addProperty("requests", r.requests());
        p.addProperty("concurrency", r.concurrency());
        p.addProperty("durationS", round(r.durationS(), 3));
        p.addProperty("throughput", round(r.throughput(), 3));
        p.addProperty("p50", round(r.p50(), 3));
        p.addProperty("p95", round(r.p95(), 3));
        p.addProperty("p99", round(r.p99(), 3));
        p.addProperty("errors", r.errors());
        Map<String, Double> sh = new LinkedHashMap<>();
        r.share().forEach((k, v) -> sh.put(k, round(v, 4)));
        p.add("share", toJson(sh));
        try {
            admin.command("experiment_result", p);
        } catch (AdminException e) {
            warn("experiment_result for " + r.algorithm() + " run " + r.repeat() + " was not recorded by the LB: " + e.getMessage());
        }
    }

    private void post(String url, String what) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMillis(cfg.timeoutMs)).POST(HttpRequest.BodyPublishers.noBody()).build();
            HttpResponse<Void> resp = http.send(req, HttpResponse.BodyHandlers.discarding());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                warn(what + " to " + url + " returned HTTP " + resp.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            warn(what + " to " + url + " failed: " + e);
        }
    }

    private void warn(String w) {
        synchronized (warnings) {
            warnings.add(w);
        }
        err.println("warning: " + w);
    }

    // ------------------------------------------------------------------ reports

    private String runLine(RunResult r) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "[%d/%d] %-26s requests=%d dur=%.2fs thr=%.1f req/s p50=%.1f p95=%.1f p99=%.1f errors=%d share:", r.repeat(),
                cfg.repeats, r.algorithm(), r.requests(), r.durationS(), r.throughput(), r.p50(), r.p95(), r.p99(), r.errors()));
        r.share().forEach((k, v) -> sb.append(String.format(Locale.ROOT, " %s=%.1f%%", k, v * 100)));
        return sb.toString();
    }

    private void writeReports(String stamp) throws IOException {
        Path dir = Path.of(cfg.out);
        Files.createDirectories(dir);
        String base = stamp + "_" + safe(cfg.scenario) + "_" + safe(cfg.label);
        Path csv = dir.resolve(base + ".csv");
        Path md = dir.resolve(base + ".md");
        Files.writeString(csv, csv(), StandardCharsets.UTF_8);
        String table = markdown(stamp);
        Files.writeString(md, table, StandardCharsets.UTF_8);
        out.println();
        // the console may not be able to show the plus-minus sign (e.g. a legacy Windows code page)
        out.print(out.charset().newEncoder().canEncode('\u00b1') ? table : table.replace("\u00b1", "+/-"));
        out.println("Wrote " + csv + " and " + md);
    }

    private static String safe(String s) {
        return s.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /** CSV with one row per run and {@code share_<id>} for every backend id seen. */
    String csv() {
        Set<String> ids = shareIds();
        StringBuilder sb = new StringBuilder("scenario,label,algorithm,repeat,selection,weights,requests,concurrency,durationS,throughput,p50,p95,p99,errors");
        ids.forEach(id -> sb.append(",share_").append(cell(id)));
        if (cfg.workload.type.equals("mixed")) {
            sb.append(",mode,seed");
            Workload.TASKS.forEach(t -> sb.append(",p95_").append(t));
        }
        Set<String> columns = new LinkedHashSet<>();
        results.forEach(run -> columns.addAll(run.telemetry().keySet()));
        columns.forEach(key -> sb.append(',').append(key));
        sb.append('\n');
        for (RunResult r : results) {
            sb.append(cell(cfg.scenario)).append(',').append(cell(cfg.label)).append(',').append(r.algorithm()).append(',').append(r.repeat()).append(',')
                    .append(r.selection() == null ? "" : r.selection()).append(',').append(weightsCell(r.weights())).append(',').append(r.requests())
                    .append(',').append(r.concurrency()).append(',').append(f(r.durationS(), 3)).append(',').append(f(r.throughput(), 3)).append(',')
                    .append(f(r.p50(), 3)).append(',').append(f(r.p95(), 3)).append(',').append(f(r.p99(), 3)).append(',').append(r.errors());
            for (String id : ids) {
                sb.append(',').append(f(r.share().getOrDefault(id, 0.0), 4));
            }
            if (cfg.workload.type.equals("mixed")) {
                sb.append(',').append(cfg.workload.mode).append(',').append(cfg.workload.seed);
                for (String t : Workload.TASKS) {
                    sb.append(',');
                    if (r.taskP95().containsKey(t)) sb.append(f(r.taskP95().get(t), 3));
                }
            }
            for (String key : columns) {
                sb.append(',');
                Number value = r.telemetry().get(key);
                if (value != null) sb.append(value);
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private Set<String> shareIds() {
        Set<String> ids = new TreeSet<>();
        results.forEach(r -> ids.addAll(r.share().keySet()));
        return ids;
    }

    private static String weightsCell(Map<String, Double> w) {
        if (w == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String k : WEIGHT_KEYS) {
            if (sb.length() > 0) {
                sb.append(';');
            }
            sb.append(round(w.getOrDefault(k, 0.0), 4));
        }
        return sb.toString();
    }

    /** Markdown summary: mean ± sd (sample sd) per algorithm and the warnings. */
    String markdown(String stamp) {
        Set<String> ids = shareIds();
        StringBuilder sb = new StringBuilder();
        sb.append("# Experiment ").append(cfg.scenario).append(" / ").append(cfg.label).append("\n\n");
        sb.append("- Started: ").append(stamp).append('\n');
        sb.append("- Target: ").append(cfg.url).append('\n');
        if (!cfg.workload.type.equals("url")) sb.append("- Task: ").append(cfg.workload.type)
                .append(", mode=").append(cfg.workload.mode).append(", seed=").append(cfg.workload.seed).append('\n');
        sb.append("- Load: concurrency ").append(cfg.concurrency).append(", ")
                .append(cfg.durationS > 0 ? cfg.durationS + " s per run" : cfg.requests + " requests per run").append(", warm-up ")
                .append(cfg.warmupSeconds > 0 ? cfg.warmupSeconds + " s" : cfg.warmupRequests + " requests")
                .append(", ").append(cfg.repeats).append(" repeat(s), pause ").append(cfg.pauseS).append(" s\n");
        if (cfg.weights != null || cfg.selection != null) {
            sb.append("- DWS settings: weights ").append(cfg.weights == null ? "unchanged" : String.format(Locale.ROOT, "%s,%s,%s,%s", cfg.weights[0],
                    cfg.weights[1], cfg.weights[2], cfg.weights[3])).append(", selection ").append(cfg.selection == null ? "unchanged" : cfg.selection)
                    .append('\n');
        }
        sb.append("\nMean ± sample standard deviation (n-1) over the repeats. A difference is meaningful only if larger than twice the larger sd.\n\n");
        sb.append("| Algorithm | Runs | Throughput (req/s) | p50 (ms) | p95 (ms) | p99 (ms) | Errors (total) | Share ").append(String.join(" / ", ids)).append(" |\n");
        sb.append("|---|---|---|---|---|---|---|---|\n");
        for (String alg : cfg.algorithms) {
            List<RunResult> rs = results.stream().filter(r -> r.algorithm().equals(alg)).toList();
            if (rs.isEmpty()) {
                continue;
            }
            sb.append("| ").append(alg).append(" | ").append(rs.size()).append(" | ")
                    .append(meanSd(rs.stream().mapToDouble(RunResult::throughput).toArray())).append(" | ")
                    .append(meanSd(rs.stream().mapToDouble(RunResult::p50).toArray())).append(" | ")
                    .append(meanSd(rs.stream().mapToDouble(RunResult::p95).toArray())).append(" | ")
                    .append(meanSd(rs.stream().mapToDouble(RunResult::p99).toArray())).append(" | ")
                    .append(rs.stream().mapToLong(RunResult::errors).sum()).append(" | ");
            List<String> sh = new ArrayList<>();
            for (String id : ids) {
                double m = ExperimentSummary.mean(rs.stream().mapToDouble(r -> r.share().getOrDefault(id, 0.0)).toArray());
                sh.add(String.format(Locale.ROOT, "%.1f%%", m * 100));
            }
            sb.append(String.join(" / ", sh)).append(" |\n");
        }
        sb.append("\n## Warnings\n\n");
        if (warnings.isEmpty()) {
            sb.append("None.\n");
        } else {
            synchronized (warnings) {
                warnings.forEach(w -> sb.append("- ").append(w).append('\n'));
            }
        }
        return sb.toString();
    }

    private static String meanSd(double[] v) {
        return String.format(Locale.ROOT, "%.1f ± %.1f", ExperimentSummary.mean(v), ExperimentSummary.sd(v));
    }

    // ------------------------------------------------------------------ small helpers

    private static JsonObject obj(String k, String v) {
        JsonObject o = new JsonObject();
        o.addProperty(k, v);
        return o;
    }

    private static JsonObject toJson(Map<String, Double> m) {
        JsonObject o = new JsonObject();
        m.forEach(o::addProperty);
        return o;
    }

    /** A JSON object of numbers as a map, or null when {@code e} is not such an object. */
    private static Map<String, Double> numberMap(JsonElement e) {
        if (e == null || !e.isJsonObject()) {
            return null;
        }
        Map<String, Double> m = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> en : e.getAsJsonObject().entrySet()) {
            JsonElement v = en.getValue();
            if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()) {
                m.put(en.getKey(), v.getAsDouble());
            }
        }
        return m.isEmpty() ? null : m;
    }

    private static double round(double v, int digits) {
        double f = Math.pow(10, digits);
        return Math.round(v * f) / f;
    }

    private static String f(double v, int digits) {
        return String.format(Locale.ROOT, "%." + digits + "f", v);
    }

    private static String cell(String s) {
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0) {
            return '"' + s.replace("\"", "\"\"") + '"';
        }
        return s;
    }
}
