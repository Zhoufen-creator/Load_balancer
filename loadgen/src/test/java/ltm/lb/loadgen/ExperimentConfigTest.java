package ltm.lb.loadgen;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ExperimentConfigTest {
    private static ExperimentRunner.Config parse(String extra) {
        return ExperimentRunner.Config.parse(("--url http://localhost --admin ws://localhost/ws/admin "
                + "--algorithms ROUND_ROBIN --duration-s 60 --concurrency 16 " + extra).split(" "));
    }

    @Test
    void timedWarmupReplacesDefaultRequestCount() {
        var cfg = parse("--warmup-s 15");
        assertEquals(15, cfg.warmupSeconds);
        assertEquals(0, cfg.warmupRequests);
        assertEquals(60, cfg.durationS);
        assertEquals(200, parse("").warmupRequests);
    }

    @Test
    void rejectsAmbiguousWarmup() {
        assertThrows(IllegalArgumentException.class, () -> parse("--warmup-s 5 --warmup-requests 100"));
        assertThrows(IllegalArgumentException.class, () -> parse("--warmup-s 0"));
    }
}
