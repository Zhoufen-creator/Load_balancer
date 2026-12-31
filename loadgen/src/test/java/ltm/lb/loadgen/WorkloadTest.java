package ltm.lb.loadgen;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WorkloadTest {
    private static final URI BASE = URI.create("http://localhost:18880/api/info");

    @Test
    void seededReplayAndProportions() {
        var plan = new Workload(BASE, "mixed", "heavy", 42);
        var replay = new Workload(BASE, "mixed", "heavy", 42);
        var other = new Workload(BASE, "mixed", "heavy", 43);
        var counts = new HashMap<String,Integer>();
        int different = 0;
        for (int i = 0; i < 10100; i++) {
            var request = plan.at(i);
            assertEquals(request, replay.at(i));
            if (!request.equals(other.at(i))) different++;
            counts.merge(request.task(), 1, Integer::sum);
            if (!request.task().equals("info")) assertEquals("mode=heavy", request.uri().getQuery());
        }
        assertTrue(different > 0);
        assertEquals(Map.of("info", 4040, "prime", 3030, "resize", 2020, "sleep", 1010), counts);
    }

    @Test
    void directUrlAndExplicitTasks() {
        assertEquals(BASE, new Workload(BASE, "url", "light", 1).at(0).uri());
        assertEquals("/api/image/resize", new Workload(BASE, "resize", "medium", 1).at(0).uri().getPath());
        assertThrows(IllegalArgumentException.class, () -> new Workload(BASE, "mixed", "bad", 1));
    }
}
