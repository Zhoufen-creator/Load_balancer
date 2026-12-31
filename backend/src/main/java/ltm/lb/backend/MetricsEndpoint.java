package ltm.lb.backend;

import java.lang.management.ManagementFactory;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

import ltm.lb.common.server.MiniHttpServer.Request;
import ltm.lb.common.server.MiniHttpServer.Response;
import ltm.lb.common.util.Clock;

/**
 * {@code GET /metrics}. No delay, no permit, no CPU work: it only reads counters.
 * <p>
 * {@code getProcessCpuLoad()} is slow on Windows (≈ 15–20 ms per call, ≈ 0.5 s for the first one), which would
 * break the "&lt; 5 ms" response target, so a background sampler calls it every {@link #CPU_SAMPLE_MS} ms and the
 * endpoint returns the latest sample ({@code null} until the first sample is available).
 */
public final class MetricsEndpoint {
    static final long CPU_SAMPLE_MS = 1000;

    private final String id;
    private final long startNanos;
    private final int maxConcurrent;
    private final LongSupplier inFlight;
    private final LongSupplier requestCount;

    private final java.lang.management.OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
    private final java.util.List<java.lang.management.GarbageCollectorMXBean> collectors = ManagementFactory.getGarbageCollectorMXBeans();
    private volatile Double cpu;
    private volatile Thread sampler;

    public MetricsEndpoint(String id, long startNanos, int maxConcurrent, LongSupplier inFlight, LongSupplier requestCount) {
        this.id = id;
        this.startNanos = startNanos;
        this.maxConcurrent = maxConcurrent;
        this.inFlight = inFlight;
        this.requestCount = requestCount;
    }

    /** Starts the background CPU sampler (daemon thread). */
    public synchronized void start() {
        if (sampler != null) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    cpu = processCpu();
                    Thread.sleep(CPU_SAMPLE_MS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "metrics-cpu-" + id);
        t.setDaemon(true);
        sampler = t;
        t.start();
    }

    public synchronized void stop() {
        if (sampler != null) {
            sampler.interrupt();
            sampler = null;
        }
    }

    public Response handle(Request r) {
        return Response.json(200, snapshot()).header("Cache-Control", "no-store");
    }

    /** Build the backend metrics response. */
    public Map<String, Object> snapshot() {
        Runtime rt = Runtime.getRuntime();
        long max = rt.maxMemory();
        long used = rt.totalMemory() - rt.freeMemory();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("ts", Clock.SYSTEM.isoNow());
        m.put("cpu", cpu);
        m.put("cpuCores", rt.availableProcessors());
        m.put("memUsedBytes", used);
        m.put("memMaxBytes", max);
        m.put("mem", max > 0 ? Math.min(1.0, Math.max(0.0, (double) used / max)) : 0.0);
        m.put("inFlight", inFlight.getAsLong());
        m.put("capacity", maxConcurrent > 0 ? Integer.valueOf(maxConcurrent) : null);
        m.put("requestCount", requestCount.getAsLong());
        m.put("uptimeSec", (System.nanoTime() - startNanos) / 1_000_000_000L);
        long count = 0, time = 0;
        for (var gc : collectors) {
            count += Math.max(0, gc.getCollectionCount());
            time += Math.max(0, gc.getCollectionTime());
        }
        m.put("gcCount", count);
        m.put("gcTimeMs", time);
        m.put("imageMaxConcurrent", Workloads.IMAGE_SLOTS);
        m.put("jvmStartMs", ManagementFactory.getRuntimeMXBean().getStartTime());
        return m;
    }

    /** Process CPU load as a fraction of the whole machine, or {@code null} if unavailable (negative). */
    private Double processCpu() {
        if (os instanceof com.sun.management.OperatingSystemMXBean sun) {
            double v = sun.getProcessCpuLoad();
            if (v < 0 || Double.isNaN(v)) {
                return null;
            }
            return Math.min(1.0, v);
        }
        return null;
    }
}
