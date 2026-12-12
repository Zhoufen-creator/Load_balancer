package ltm.lb.loadgen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

class ExperimentSummaryTest {

    @Test
    void percentilesOfKnownLatencies() {
        List<Double> hundred = new ArrayList<>(IntStream.rangeClosed(1, 100).asDoubleStream().boxed().toList());
        assertEquals(50.0, ExperimentSummary.percentile(hundred, 50));
        assertEquals(95.0, ExperimentSummary.percentile(hundred, 95));
        assertEquals(99.0, ExperimentSummary.percentile(hundred, 99));

        List<Double> ten = IntStream.rangeClosed(1, 10).asDoubleStream().boxed().toList();
        assertEquals(5.0, ExperimentSummary.percentile(ten, 50));
        assertEquals(10.0, ExperimentSummary.percentile(ten, 95));
        assertEquals(10.0, ExperimentSummary.percentile(ten, 99));

        assertEquals(7.5, ExperimentSummary.percentile(List.of(7.5), 99));
        assertEquals(0.0, ExperimentSummary.percentile(List.of(), 50));
    }

    @Test
    void percentileMatchesHttpModeStats() {
        List<Double> l = IntStream.rangeClosed(1, 37).asDoubleStream().boxed().toList();
        for (double p : new double[] {50, 95, 99}) {
            assertEquals(LoadGen.Stats.pct(l, p), ExperimentSummary.percentile(l, p));
        }
    }

    @Test
    void meanAndSampleSdOfThreeRuns() {
        double[] p95 = {10, 12, 14};
        assertEquals(12.0, ExperimentSummary.mean(p95), 1e-12);
        // sample sd (n-1) = 2; the population sd would be 1.633
        assertEquals(2.0, ExperimentSummary.sd(p95), 1e-12);

        double[] other = {1, 2, 4};
        assertEquals(7.0 / 3, ExperimentSummary.mean(other), 1e-12);
        assertEquals(Math.sqrt(7.0 / 3), ExperimentSummary.sd(other), 1e-12);
    }

    @Test
    void sdOfFewValuesIsZero() {
        assertEquals(0.0, ExperimentSummary.sd(new double[] {5}));
        assertEquals(0.0, ExperimentSummary.sd(new double[] {}));
        assertEquals(0.0, ExperimentSummary.mean(new double[] {}));
    }

    @Test
    void rotationGivesTheThreeOrdersOfExperimentsSection4() {
        List<String> algs = List.of("RR", "LAR", "DWS");
        assertEquals(List.of("RR", "LAR", "DWS"), ExperimentSummary.rotate(algs, 0));
        assertEquals(List.of("LAR", "DWS", "RR"), ExperimentSummary.rotate(algs, 1));
        assertEquals(List.of("DWS", "RR", "LAR"), ExperimentSummary.rotate(algs, 2));
        assertEquals(List.of("RR", "LAR", "DWS"), ExperimentSummary.rotate(algs, 3));
        assertEquals(List.of(), ExperimentSummary.rotate(List.of(), 4));
    }

    // ---- exit codes that need no server

    private static int exit(String... args) {
        PrintStream sink = new PrintStream(new ByteArrayOutputStream());
        return ExperimentRunner.run(args, sink, sink);
    }

    private static final String[] BASE = {"--url", "http://127.0.0.1:8080/api/info", "--admin", "ws://127.0.0.1:1/ws/admin", "--algorithms",
            "ROUND_ROBIN", "--requests", "10", "--concurrency", "2"};

    private static String[] without(String opt) {
        List<String> l = new ArrayList<>(List.of(BASE));
        int i = l.indexOf(opt);
        l.remove(i);
        l.remove(i);
        return l.toArray(new String[0]);
    }

    private static String[] with(String... extra) {
        List<String> l = new ArrayList<>(List.of(BASE));
        l.addAll(List.of(extra));
        return l.toArray(new String[0]);
    }

    @Test
    void badArgumentsExitWith2() {
        assertEquals(2, exit(without("--algorithms")));
        assertEquals(2, exit(without("--concurrency")));
        assertEquals(2, exit(without("--requests")), "neither --requests nor --duration-s");
        assertEquals(2, exit(with("--duration-s", "5")), "both --requests and --duration-s");
        assertEquals(2, exit(with("--weights", "1,2,3")));
        assertEquals(2, exit(with("--selection", "NOPE")));
        assertEquals(2, exit(with("--midrun", "10")));
        assertEquals(2, exit(with("--bogus", "1")));
    }

    @Test
    void unreachableAdminExitsWith3() {
        assertEquals(3, exit(BASE));
        assertEquals(3, exit(with("--timeout-ms", "500")));
    }
}
