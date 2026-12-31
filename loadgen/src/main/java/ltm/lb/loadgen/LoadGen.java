package ltm.lb.loadgen;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Load generator CLI. Independent of the {@code common} module on purpose: uses the JDK HttpClient (forced
 * to HTTP/1.1) and the JDK WebSocket client.
 */
public final class LoadGen {

    private LoadGen() {
    }

    // ------------------------------------------------------------------ CLI

    static final class Args {
        final Map<String, String> values = new HashMap<>();

        String get(String k, String def) {
            return values.getOrDefault(k, def);
        }

        int getInt(String k, int def) {
            String v = values.get(k);
            return v == null ? def : Integer.parseInt(v);
        }

        static Args parse(String[] a, int from) {
            Args r = new Args();
            for (int i = from; i < a.length; i++) {
                if (!a[i].startsWith("--")) {
                    throw new IllegalArgumentException("unexpected argument " + a[i]);
                }
                String k = a[i].substring(2);
                if (i + 1 >= a.length) {
                    throw new IllegalArgumentException("--" + k + " needs a value");
                }
                r.values.put(k, a[++i]);
            }
            return r;
        }
    }

    public static void main(String[] argv) {
        if (argv.length == 0) {
            usage();
            System.exit(2);
        }
        if ("experiment".equals(argv[0])) {
            System.exit(ExperimentRunner.run(argv));
        }
        if ("recommend".equals(argv[0])) {
            System.exit(Recommender.run(argv));
        }
        try {
            Args a = Args.parse(argv, 1);
            switch (argv[0]) {
                case "http", "mixed" -> {
                    if ("mixed".equals(argv[0])) a.values.put("task", "mixed");
                    http(a);
                }
                case "ws" -> ws(a);
                case "flood" -> flood(a);
                default -> {
                    usage();
                    System.exit(2);
                }
            }
        } catch (IllegalArgumentException e) {
            System.err.println("error: " + e.getMessage());
            usage();
            System.exit(2);
        }
        System.exit(0);
    }

    private static void usage() {
        System.err.println("""
                usage:
                  HTTPS/WSS: use --ca-cert .tls/server.pem for the local demo (http, mixed, ws, flood, experiment).
                  loadgen mixed --url http://127.0.0.1:18880 --requests 1000 --concurrency 8 [--mode medium] [--seed 42]
                  http and experiment also accept --task info|prime|resize|sleep|mixed --mode light|medium|heavy --seed 42
                  loadgen http  --url http://127.0.0.1:8080/api/info --requests 1000 --concurrency 50 [--duration-s N] [--timeout-ms 10000]
                  loadgen ws    --url ws://127.0.0.1:8080/ws/live --clients 30 [--duration-s 0]
                  loadgen flood --url http://127.0.0.1:8080/api/info --rps 50 --duration-s 10
                  loadgen experiment --url http://127.0.0.1:8080/api/info --admin ws://127.0.0.1:8081/ws/admin [--admin-token T]
                                     --algorithms ROUND_ROBIN,LEAST_ACTIVE_REQUESTS (--requests N | --duration-s T) --concurrency C
                                     [--repeats 3] [--warmup-requests 200 | --warmup-s 15] [--pause-s 5] [--scenario S2] [--label main]
                                     [--weights cpu,mem,load,latency] [--selection P2C|BEST] [--midrun SECONDS:URL]
                                     [--after-run URL]... [--out reports/experiments] [--timeout-ms 10000]
                  loadgen recommend --in reports/experiments/<run folder> [--label main]""");
    }

    static HttpClient httpClient(int timeoutMs, ExecutorService exec, String certificate) {
        var builder = HttpClient.newBuilder();
        if (certificate != null) {
            try (var in = java.nio.file.Files.newInputStream(java.nio.file.Path.of(certificate))) {
                var cert = (java.security.cert.X509Certificate) java.security.cert.CertificateFactory
                        .getInstance("X.509").generateCertificate(in);
                cert.checkValidity();
                var trusted = java.security.KeyStore.getInstance("PKCS12");
                trusted.load(null, null);
                trusted.setCertificateEntry("demo", cert);
                var managers = javax.net.ssl.TrustManagerFactory.getInstance(
                        javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
                managers.init(trusted);
                var context = javax.net.ssl.SSLContext.getInstance("TLS");
                context.init(null, managers.getTrustManagers(), null);
                builder.sslContext(context);
            } catch (java.io.IOException | java.security.GeneralSecurityException e) {
                throw new IllegalArgumentException("Cannot load --ca-cert: " + e.getMessage(), e);
            }
        }
        return builder
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .executor(exec)
                .build();
    }

    // ------------------------------------------------------------------ http

    static void http(Args a) {
        String url = required(a, "url");
        int requests = a.getInt("requests", 1000);
        int concurrency = a.getInt("concurrency", 50);
        int durationS = a.getInt("duration-s", 0);
        int timeoutMs = a.getInt("timeout-ms", 10000);
        if (concurrency < 1 || requests < 1 || durationS < 0 || timeoutMs < 1) {
            throw new IllegalArgumentException("numbers must be positive");
        }
        Workload workload = new Workload(URI.create(url), a.get("task", "url"), a.get("mode", "medium"), Long.parseLong(a.get("seed", "42")));
        if (!workload.type.equals("url")) System.out.printf("Task=%s mode=%s seed=%d%n", workload.type, workload.mode, workload.seed);
        ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
        HttpClient client = httpClient(timeoutMs, exec, a.get("ca-cert", null));
        if (durationS > 0) {
            System.out.printf("Running %d s with concurrency %d against %s%n", durationS, concurrency, url);
        } else {
            System.out.printf("Sending %d requests with concurrency %d to %s%n", requests, concurrency, url);
        }
        Phase phase = runLoad(client, exec, workload, requests, durationS, concurrency, timeoutMs, durationS > 0);
        phase.stats().printReport(phase.secs());
        exec.shutdownNow();
    }

    /** Result of one load phase: the statistics and the wall time in seconds. */
    record Phase(Stats stats, double secs) {
    }

    /**
     * The load engine shared by the {@code http} and {@code experiment} modes: {@code concurrency} workers send GET
     * requests until {@code requests} have been started, or until {@code durationS} seconds have passed when
     * {@code durationS > 0}. The caller owns (and shuts down) the executor.
     */
    static Phase runLoad(HttpClient client, ExecutorService exec, Workload workload, int requests, int durationS, int concurrency, int timeoutMs,
            boolean progressLines) {
        Stats stats = new Stats();
        AtomicInteger next = new AtomicInteger();
        long start = System.nanoTime();
        long endAt = durationS > 0 ? start + durationS * 1_000_000_000L : Long.MAX_VALUE;
        CountDownLatch done = new CountDownLatch(concurrency);
        Thread progress = null;
        if (progressLines) {
            progress = Thread.ofVirtual().start(() -> {
                long last = 0;
                try {
                    while (true) {
                        Thread.sleep(1000);
                        long t = (System.nanoTime() - start) / 1_000_000_000L;
                        long n = stats.total();
                        System.out.printf("t=%ds requests=%d (+%d) failed=%d %s%n", t, n, n - last, stats.failed.sum(), stats.servedByShort());
                        last = n;
                    }
                } catch (InterruptedException ignored) {
                    // done
                }
            });
        }
        for (int w = 0; w < concurrency; w++) {
            exec.submit(() -> {
                try {
                    while (true) {
                        int index = next.getAndIncrement();
                        if (durationS > 0 ? System.nanoTime() >= endAt : index >= requests) {
                            break;
                        }
                        var target = workload.at(index);
                        Stats part = workload.type.equals("mixed") ? stats.byTask.computeIfAbsent(target.task(), k -> new Stats()) : null;
                        HttpRequest req = HttpRequest.newBuilder(target.uri()).timeout(Duration.ofMillis(timeoutMs)).GET().build();
                        long t0 = System.nanoTime();
                        try {
                            HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
                            double ms = (System.nanoTime() - t0) / 1e6;
                            String by = resp.headers().firstValue("X-Served-By").orElse("?");
                            stats.record(resp.statusCode(), by, ms);
                            if (part != null) part.record(resp.statusCode(), by, ms);
                            if (!workload.type.equals("url")) {
                                resp.headers().firstValue("X-Processing-Time-Ms").ifPresent((part == null ? stats : part)::processing);
                            }
                        } catch (Exception e) {
                            stats.error(e);
                            if (part != null) part.error(e);
                        }
                    }
                } finally {
                    done.countDown();
                }
            });
        }
        try {
            done.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (progress != null) {
            progress.interrupt();
        }
        double secs = (System.nanoTime() - start) / 1e9;
        return new Phase(stats, secs);
    }

    /** Thread-safe request statistics. */
    static final class Stats {
        final Map<String, Stats> byTask = new ConcurrentHashMap<>();
        final LongAdder ok = new LongAdder();
        final LongAdder failed = new LongAdder();
        final Map<Integer, LongAdder> status = new ConcurrentHashMap<>();
        final Map<String, LongAdder> servedBy = new ConcurrentHashMap<>();
        final Map<String, LongAdder> errors = new ConcurrentHashMap<>();
        final List<Double> latencies = new ArrayList<>();
        final List<Double> processingMs = new ArrayList<>();

        synchronized void processing(String value) {
            try {
                double ms = Double.parseDouble(value);
                if (Double.isFinite(ms) && ms >= 0) processingMs.add(ms);
            } catch (NumberFormatException ignored) {
                // Optional server timing must never turn a completed request into a second result.
            }
        }

        void printProcessing(String task) {
            if (processingMs.isEmpty()) return;
            processingMs.sort(Double::compare);
            System.out.printf(java.util.Locale.ROOT, "Processing %s ms: p50=%.3f p95=%.3f n=%d%n",
                    task, pct(processingMs, 50), pct(processingMs, 95), processingMs.size());
        }

        void record(int code, String by, double ms) {
            status.computeIfAbsent(code, k -> new LongAdder()).increment();
            if (code >= 400) {
                failed.increment();
            } else {
                ok.increment();
            }
            if (code < 400) {
                servedBy.computeIfAbsent(by, k -> new LongAdder()).increment();
            }
            synchronized (latencies) {
                latencies.add(ms);
            }
        }

        void error(Exception e) {
            failed.increment();
            String k = e.getClass().getSimpleName();
            errors.computeIfAbsent(k, x -> new LongAdder()).increment();
        }

        long total() {
            return ok.sum() + failed.sum();
        }

        String servedByShort() {
            StringBuilder sb = new StringBuilder();
            new TreeMap<>(servedBy).forEach((k, v) -> sb.append(k).append('=').append(v.sum()).append(' '));
            return sb.toString().trim();
        }

        void printReport(double secs) {
            printProcessing("server");
            new TreeMap<>(byTask).forEach((task, part) -> part.printProcessing(task));
            new TreeMap<>(byTask).forEach((task, part) -> System.out.printf(
                    "%s requests=%d failed=%d p95=%.2f ms%n", task, part.total(), part.failed.sum(), pct(part.sortedLatencies(), 95)));
            long total = total();
            System.out.printf("Requests: %d  ok: %d  failed: %d  duration: %.2f s  throughput: %.1f req/s%n", total, ok.sum(), failed.sum(), secs,
                    total / Math.max(secs, 1e-9));
            StringBuilder st = new StringBuilder("Status:    ");
            new TreeMap<>(status).forEach((k, v) -> st.append(' ').append(k).append('=').append(v.sum()));
            System.out.println(st);
            long servedTotal = servedBy.values().stream().mapToLong(LongAdder::sum).sum();
            StringBuilder sb = new StringBuilder("Served by: ");
            new TreeMap<>(servedBy).forEach((k, v) -> sb.append(String.format(" %s=%d (%.1f%%)", k, v.sum(), 100.0 * v.sum() / Math.max(1, servedTotal))));
            System.out.println(sb);
            if (!errors.isEmpty()) {
                StringBuilder eb = new StringBuilder("Errors:    ");
                errors.forEach((k, v) -> eb.append(' ').append(k).append('=').append(v.sum()));
                System.out.println(eb);
            }
            List<Double> l;
            synchronized (latencies) {
                l = new ArrayList<>(latencies);
            }
            if (!l.isEmpty()) {
                l.sort(Double::compare);
                System.out.printf("Latency ms: p50=%.1f  p95=%.1f  p99=%.1f  max=%.1f%n", pct(l, 50), pct(l, 95), pct(l, 99), l.get(l.size() - 1));
            }
        }

        static double pct(List<Double> sorted, double p) {
            return ExperimentSummary.percentile(sorted, p);
        }

        /** A sorted copy of every recorded latency (ms). */
        List<Double> sortedLatencies() {
            List<Double> l;
            synchronized (latencies) {
                l = new ArrayList<>(latencies);
            }
            l.sort(Double::compare);
            return l;
        }
    }

    // ------------------------------------------------------------------ ws

    static void ws(Args a) {
        String url = required(a, "url");
        int clients = a.getInt("clients", 30);
        int durationS = a.getInt("duration-s", 0);
        if (clients < 1 || durationS < 0) {
            throw new IllegalArgumentException("numbers must be positive");
        }
        URI uri = URI.create(url);
        ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
        HttpClient client = httpClient(5000, exec, a.get("ca-cert", null));
        Map<Integer, String> serverOf = new ConcurrentHashMap<>();
        AtomicLong reconnects = new AtomicLong();
        AtomicLong failures = new AtomicLong();
        long start = System.nanoTime();
        System.out.printf("Opening %d WebSocket clients to %s%s%n", clients, url, durationS == 0 ? " (Ctrl+C to stop)" : "");
        for (int i = 0; i < clients; i++) {
            int idx = i;
            exec.submit(() -> wsClientLoop(client, uri, idx, serverOf, reconnects, failures));
        }
        long endAt = durationS > 0 ? start + durationS * 1_000_000_000L : Long.MAX_VALUE;
        try {
            while (System.nanoTime() < endAt) {
                Thread.sleep(1000);
                long t = (System.nanoTime() - start) / 1_000_000_000L;
                Map<String, Integer> per = new TreeMap<>();
                serverOf.values().forEach(s -> per.merge(s, 1, Integer::sum));
                StringBuilder sb = new StringBuilder();
                per.forEach((k, v) -> sb.append(' ').append(k).append('=').append(v));
                System.out.printf("t=%ds connected=%d%s reconnects=%d%s%n", t, serverOf.size(), sb, reconnects.get(),
                        failures.get() > 0 ? " connectFailures=" + failures.get() : "");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        exec.shutdownNow();
    }

    private static void wsClientLoop(HttpClient client, URI uri, int idx, Map<Integer, String> serverOf, AtomicLong reconnects, AtomicLong failures) {
        int attempt = 0;
        boolean everConnected = false;
        while (!Thread.currentThread().isInterrupted()) {
            CompletableFuture<Integer> closed = new CompletableFuture<>();
            WebSocket.Listener listener = new WebSocket.Listener() {
                final StringBuilder buf = new StringBuilder();

                @Override
                public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                    buf.append(data);
                    if (last) {
                        String msg = buf.toString();
                        buf.setLength(0);
                        try {
                            JsonObject o = JsonParser.parseString(msg).getAsJsonObject();
                            if (o.has("type") && "welcome".equals(o.get("type").getAsString())) {
                                serverOf.put(idx, o.get("server").getAsString());
                            }
                        } catch (RuntimeException ignored) {
                            // ignore
                        }
                    }
                    ws.request(1);
                    return null;
                }

                @Override
                public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
                    closed.complete(statusCode);
                    return null;
                }

                @Override
                public void onError(WebSocket ws, Throwable error) {
                    closed.complete(1006);
                }
            };
            try {
                WebSocket ws = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5)).buildAsync(uri, listener).get(10, TimeUnit.SECONDS);
                if (everConnected) {
                    reconnects.incrementAndGet();
                }
                everConnected = true;
                attempt = 0;
                closed.get();
                ws.abort();
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                failures.incrementAndGet();
            }
            serverOf.remove(idx);
            // full-jitter exponential backoff, same as live.js
            long delay = (long) (ThreadLocalRandom.current().nextDouble() * Math.min(8000, 500 * Math.pow(2, attempt)));
            attempt++;
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    // ------------------------------------------------------------------ flood

    static void flood(Args a) {
        String url = required(a, "url");
        int rps = a.getInt("rps", 50);
        int durationS = a.getInt("duration-s", 10);
        if (rps < 1 || durationS < 1) {
            throw new IllegalArgumentException("--rps and --duration-s must be positive");
        }
        URI uri = URI.create(url);
        ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
        HttpClient client = httpClient(5000, exec, a.get("ca-cert", null));
        LongAdder sent = new LongAdder();
        LongAdder ok = new LongAdder();
        LongAdder limited = new LongAdder();
        LongAdder other = new LongAdder();
        LongAdder tSent = new LongAdder();
        LongAdder tOk = new LongAdder();
        LongAdder tLimited = new LongAdder();
        LongAdder tOther = new LongAdder();
        System.out.printf("Flooding %s at %d req/s for %d s%n", url, rps, durationS);
        long start = System.nanoTime();
        long intervalNanos = 1_000_000_000L / rps;
        long total = (long) rps * durationS;
        Thread reporter = Thread.ofVirtual().start(() -> {
            int t = 0;
            try {
                while (true) {
                    Thread.sleep(1000);
                    t++;
                    System.out.printf("t=%ds sent=%d 2xx=%d 429=%d other=%d%n", t, sent.sumThenReset(), ok.sumThenReset(), limited.sumThenReset(),
                            other.sumThenReset());
                }
            } catch (InterruptedException ignored) {
                // done
            }
        });
        List<CompletableFuture<?>> inflight = new ArrayList<>();
        for (long i = 0; i < total; i++) {
            long due = start + i * intervalNanos;
            long wait = due - System.nanoTime();
            if (wait > 0) {
                try {
                    TimeUnit.NANOSECONDS.sleep(wait);
                } catch (InterruptedException e) {
                    break;
                }
            }
            sent.increment();
            tSent.increment();
            HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET().build();
            inflight.add(client.sendAsync(req, HttpResponse.BodyHandlers.discarding()).handle((resp, err) -> {
                if (err != null) {
                    other.increment();
                    tOther.increment();
                } else if (resp.statusCode() == 429) {
                    limited.increment();
                    tLimited.increment();
                } else if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    ok.increment();
                    tOk.increment();
                } else {
                    other.increment();
                    tOther.increment();
                }
                return null;
            }));
        }
        CompletableFuture.allOf(inflight.toArray(new CompletableFuture[0])).orTimeout(10, TimeUnit.SECONDS).exceptionally(e -> null).join();
        try {
            Thread.sleep(1000 - ((System.nanoTime() - start) / 1_000_000L) % 1000);
        } catch (InterruptedException ignored) {
            // ignore
        }
        reporter.interrupt();
        System.out.printf("Total: sent=%d 2xx=%d 429=%d other=%d%n", tSent.sum(), tOk.sum(), tLimited.sum(), tOther.sum());
        exec.shutdownNow();
    }

    private static String required(Args a, String k) {
        String v = a.values.get(k);
        if (v == null) {
            throw new IllegalArgumentException("--" + k + " is required");
        }
        return v;
    }
}
