package ltm.lb.loadgen;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class TelemetryTest {
    @Test
    void remembersGuardAndAveragesPerBackend() {
        var window = new Telemetry();
        for (boolean enabled : new boolean[]{true, false}) {
            window.sample(JsonParser.parseString("""
                    {"lb":{"memUsedBytes":0},"totals":{},"scoring":{"memoryGuardEnabled":%s},
                     "backends":[{"id":"C","metrics":{"cpu":%s,"mem":0.25}}]}
                    """.formatted(enabled, enabled ? "0.25" : "0.75")).getAsJsonObject());
        }
        var values = window.columns();
        assertEquals(1, values.get("memoryGuardEnabled"));
        assertEquals(0.5, values.get("cpuAvg_C"));
        assertEquals(0.25, values.get("memAvg_C"));
    }

    @Test
    void skipsWarmupAndCounterResetAtRestart() {
        var window = new Telemetry();
        for (int[] values : new int[][] {{1, 90, 7}, {1, 94, 8}, {2, 12, 8}, {2, 15, 9}}) {
            window.sample(JsonParser.parseString("""
                    {"lb":{"cpu":0.2,"memUsedBytes":1048576},"totals":{"retries":%d},
                     "backends":[{"id":"A","metrics":{"jvmStartMs":%d,"gcCount":%d}}]}
                    """.formatted(values[2], values[0], values[1])).getAsJsonObject());
        }
        var result = window.columns();
        assertEquals(7L, result.get("gcCount"));
        assertEquals(2L, result.get("retries"));
        assertEquals(1.0, result.get("lbHeapAvgMiB"));
    }
}
