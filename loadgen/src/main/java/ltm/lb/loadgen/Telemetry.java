package ltm.lb.loadgen;

import com.google.gson.JsonObject;
import java.util.DoubleSummaryStatistics;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Per-phase samples from /ws/admin. Durations are backend-ms, summed over the pool. */
final class Telemetry {
    static final List<String> GLOBAL = List.of("retries", "retrySuccesses", "retryFailures", "connectTimeouts", "readTimeouts");
    static final List<String> NODE = List.of("staleTransitions", "staleDurationMs", "downTransitions", "downDurationMs",
            "healthTimeouts", "metricsTimeouts", "memoryGuardExclusions", "gcCount", "gcTimeMs");
    private final DoubleSummaryStatistics cpu = new DoubleSummaryStatistics();
    private final DoubleSummaryStatistics heap = new DoubleSummaryStatistics();
    private final Map<String, Long> totals = new LinkedHashMap<>();
    private final Map<String, DoubleSummaryStatistics> resources = new java.util.TreeMap<>();
    private boolean guardEnabled;
    private final Map<String, JsonObject> previous = new HashMap<>();

    Telemetry() {
        GLOBAL.forEach(k -> totals.put(k, 0L));
        NODE.forEach(k -> totals.put(k, 0L));
    }

    private void update(String id, JsonObject current, List<String> fields) {
        JsonObject last = previous.put(id, current);
        if (last == null) return;
        for (String key : fields) {
            if (!current.has(key) || !last.has(key)) continue;
            if (key.startsWith("gc") && !java.util.Objects.equals(current.get("jvmStartMs"), last.get("jvmStartMs"))) continue;
            long delta = current.get(key).getAsLong() - last.get(key).getAsLong();
            if (delta > 0) totals.merge(key, delta, Long::sum);
        }
    }

    void sample(JsonObject snapshot) {
        if (!snapshot.has("lb")) return;
        JsonObject lb = snapshot.getAsJsonObject("lb");
        if (lb.has("cpu") && !lb.get("cpu").isJsonNull()) cpu.accept(lb.get("cpu").getAsDouble());
        heap.accept(lb.get("memUsedBytes").getAsDouble() / 1048576);
        update("", snapshot.getAsJsonObject("totals"), GLOBAL);
        if (snapshot.has("scoring") && snapshot.getAsJsonObject("scoring").has("memoryGuardEnabled")) {
            guardEnabled |= snapshot.getAsJsonObject("scoring").get("memoryGuardEnabled").getAsBoolean();
        }
        for (var value : snapshot.getAsJsonArray("backends")) {
            JsonObject b = value.getAsJsonObject();
            String id = b.get("id").getAsString();
            JsonObject m = b.getAsJsonObject("metrics");
            update(id, m, NODE);
            for (String key : List.of("cpu", "mem")) {
                if (m.has(key) && m.get(key).isJsonPrimitive()) {
                    resources.computeIfAbsent(key + "Avg_" + id, k -> new DoubleSummaryStatistics()).accept(m.get(key).getAsDouble());
                }
            }
        }
    }

    Map<String, Number> columns() {
        Map<String, Number> values = new LinkedHashMap<>(totals);
        values.put("lbCpuSamples", cpu.getCount());
        values.put("lbCpuAvg", cpu.getCount() == 0 ? null : cpu.getAverage());
        values.put("lbCpuMax", cpu.getCount() == 0 ? null : cpu.getMax());
        values.put("lbHeapAvgMiB", heap.getCount() == 0 ? null : heap.getAverage());
        values.put("lbHeapMaxMiB", heap.getCount() == 0 ? null : heap.getMax());
        values.put("memoryGuardEnabled", guardEnabled ? 1 : 0);
        resources.forEach((k, stats) -> values.put(k, stats.getAverage()));
        return values;
    }
}
