package ltm.lb.loadgen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RecommenderTest {

    static final String RR = "ROUND_ROBIN";
    static final String LAR = "LEAST_ACTIVE_REQUESTS";
    static final String DWS = "DYNAMIC_WEIGHTED_SCORING";

    @TempDir
    Path dir;

    private final ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

    private int recommend(String... args) {
        PrintStream out = new PrintStream(outBuf, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(errBuf, true, StandardCharsets.UTF_8);
        return Recommender.run(args, out, err);
    }

    private int recommendIn() {
        return recommend("recommend", "--in", dir.toString());
    }

    private String console() {
        return outBuf.toString(StandardCharsets.UTF_8);
    }

    private String lastLine() {
        String s = console().strip();
        return s.substring(s.lastIndexOf('\n') + 1).strip();
    }

    private String md() throws IOException {
        return Files.readString(dir.resolve("recommendation.md"), StandardCharsets.UTF_8);
    }

    /** One CSV row per p95 value, same header as ExperimentRunner. */
    private static void rows(StringBuilder sb, String scenario, String label, String alg, double[] p95, int errorsInFirstRun) {
        for (int i = 0; i < p95.length; i++) {
            sb.append(scenario).append(',').append(label).append(',').append(alg).append(',').append(i).append(",,,0,16,30.000,500.000,10.000,")
                    .append(p95[i]).append(",20.000,").append(i == 0 ? errorsInFirstRun : 0).append(",0.3333,0.3333,0.3333\n");
        }
    }

    private static final String HEADER = "scenario,label,algorithm,repeat,selection,weights,requests,concurrency,durationS,throughput,p50,p95,p99,errors,"
            + "share_A,share_B,share_C\n";

    private void write(String name, StringBuilder body) throws IOException {
        Files.writeString(dir.resolve(name), HEADER + body, StandardCharsets.UTF_8);
    }

    /** Values around {@code m} with sample sd 1: m-1, m, m+1. */
    private static double[] around(double m) {
        return new double[] {m - 1, m, m + 1};
    }

    private void scenario(String name, String file, double rr, double lar, double dws) throws IOException {
        StringBuilder sb = new StringBuilder();
        rows(sb, name, "main", RR, around(rr), 0);
        rows(sb, name, "main", LAR, around(lar), 0);
        rows(sb, name, "main", DWS, around(dws), 0);
        write(file, sb);
    }

    @Test
    void dwsClearlyBestInS2AndS3IsRecommended() throws IOException {
        scenario("S1", "a_S1_main.csv", 20, 20, 21);
        scenario("S2", "b_S2_main.csv", 100, 80, 50);
        scenario("S3", "c_S3_main.csv", 120, 90, 60);
        assertEquals(0, recommendIn());
        assertEquals("RECOMMENDED: " + DWS, lastLine());
        String md = md();
        assertTrue(md.contains("**" + DWS + "**"));
        // the table has mean +/- sd for all three scenarios
        assertTrue(md.contains("50.00 ± 1.00"));
        assertTrue(md.contains("21.00 ± 1.00"));
        assertTrue(md.contains("60.00 ± 1.00"));
        assertTrue(md.contains("fail"));
        assertTrue(md.contains("pass"));
    }

    @Test
    void notMeaningfullyDifferentCandidatesGiveTheSimplerOne() throws IOException {
        scenario("S1", "S1.csv", 20, 20, 20);
        scenario("S2", "S2.csv", 100, 50, 50.5);
        scenario("S3", "S3.csv", 100, 51, 50);
        assertEquals(0, recommendIn());
        assertEquals("RECOMMENDED: " + LAR, lastLine());
        assertTrue(md().contains("simplest"));
    }

    @Test
    void errorsDisqualifyAnAlgorithmAndTheReasonIsWritten() throws IOException {
        scenario("S1", "S1.csv", 20, 20, 20);
        scenario("S2", "S2.csv", 100, 80, 50);
        StringBuilder s3 = new StringBuilder();
        rows(s3, "S3", "main", RR, around(120), 0);
        rows(s3, "S3", "main", LAR, around(90), 0);
        rows(s3, "S3", "main", DWS, around(60), 3);
        write("S3.csv", s3);
        assertEquals(0, recommendIn());
        assertEquals("RECOMMENDED: " + LAR, lastLine());
        String md = md();
        assertTrue(md.contains("Disqualified"));
        assertTrue(md.contains("- " + DWS + ": S3: 3 error(s)"), md);
    }

    @Test
    void s1FlagWhenWinnerIsMeaningfullyWorseThanRoundRobin() throws IOException {
        scenario("S1", "S1.csv", 10, 11, 30);
        scenario("S2", "S2.csv", 100, 80, 50);
        scenario("S3", "S3.csv", 120, 90, 60);
        assertEquals(0, recommendIn());
        // the choice stands
        assertEquals("RECOMMENDED: " + DWS, lastLine());
        String md = md();
        assertTrue(md.contains("S1 FLAG"));
        assertTrue(md.contains("The recommendation stands"));
    }

    @Test
    void noS1FlagWhenWinnerIsNotWorseThanRoundRobin() throws IOException {
        scenario("S1", "S1.csv", 20, 20, 21);
        scenario("S2", "S2.csv", 100, 80, 50);
        scenario("S3", "S3.csv", 120, 90, 60);
        assertEquals(0, recommendIn());
        assertFalse(md().contains("S1 FLAG"));
    }

    @Test
    void missingS3ExitsWith4() throws IOException {
        scenario("S1", "S1.csv", 20, 20, 20);
        scenario("S2", "S2.csv", 100, 80, 50);
        assertEquals(4, recommendIn());
        assertFalse(Files.exists(dir.resolve("recommendation.md")));
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("S3"));
    }

    @Test
    void missingS2ExitsWith4() throws IOException {
        scenario("S3", "S3.csv", 100, 80, 50);
        assertEquals(4, recommendIn());
    }

    @Test
    void anAlgorithmWithFewerThanTwoRepeatsExitsWith4() throws IOException {
        scenario("S1", "S1.csv", 20, 20, 20);
        scenario("S2", "S2.csv", 100, 80, 50);
        StringBuilder s3 = new StringBuilder();
        rows(s3, "S3", "main", RR, around(120), 0);
        rows(s3, "S3", "main", LAR, around(90), 0);
        rows(s3, "S3", "main", DWS, new double[] {60}, 0);
        write("S3.csv", s3);
        assertEquals(4, recommendIn());
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains(DWS));
    }

    @Test
    void emptyFolderExitsWith4() {
        assertEquals(4, recommendIn());
    }

    @Test
    void missingOrBadArgumentsExitWith2() {
        assertEquals(2, recommend("recommend"));
        assertEquals(2, recommend());
        assertEquals(2, recommend("recommend", "--in"));
        assertEquals(2, recommend("recommend", "--in", dir.toString(), "--bogus", "x"));
        assertEquals(2, recommend("recommend", "--in", dir.resolve("nope").toString()));
        assertEquals(2, recommend("recommend", "--in", dir.toString(), "--label", " "));
    }

    @Test
    void noPassOnBothScenariosFallsBackToLowestRankSum() throws IOException {
        scenario("S1", "S1.csv", 20, 20, 20);
        // S2: RR best, DWS and LAR meaningfully worse; S3: DWS best, LAR and RR meaningfully worse
        scenario("S2", "S2.csv", 50, 90, 60);
        scenario("S3", "S3.csv", 90, 60, 50);
        assertEquals(0, recommendIn());
        // rank sums: RR 1+3 = 4, LAR 3+2 = 5, DWS 2+1 = 3
        assertEquals("RECOMMENDED: " + DWS, lastLine());
        String md = md();
        assertTrue(md.contains("No algorithm passed both S2 and S3"));
        assertTrue(md.contains(RR + "=4"));
        assertTrue(md.contains(LAR + "=5"));
        assertTrue(md.contains(DWS + "=3"));
    }

    @Test
    void rowsWithAnotherLabelOrScenarioAreIgnored() throws IOException {
        scenario("S1", "S1.csv", 20, 20, 21);
        scenario("S2", "S2.csv", 100, 80, 50);
        scenario("S3", "S3.csv", 120, 90, 60);
        // an S4-style file and a variant label that would change the outcome if they were read
        StringBuilder other = new StringBuilder();
        for (String s : List.of("S1", "S2", "S3")) {
            rows(other, s, "V1-best", RR, around(1), 0);
            rows(other, s, "V1-best", LAR, around(500), 9);
        }
        rows(other, "S4", "main", RR, around(1), 0);
        write("S4_V1.csv", other);
        assertEquals(0, recommendIn());
        assertEquals("RECOMMENDED: " + DWS, lastLine());
        assertTrue(md().contains("S1-S3)\n\nNone."));

        // the same folder with --label V1-best only has RR/LAR rows and no S2/S3 rows for DWS
        outBuf.reset();
        assertEquals(0, recommend("--in", dir.toString(), "--label", "V1-best"));
        assertEquals("RECOMMENDED: " + RR, lastLine());
    }

    @Test
    void noFileOtherThanRecommendationMdIsCreated() throws IOException {
        scenario("S1", "S1.csv", 20, 20, 21);
        scenario("S2", "S2.csv", 100, 80, 50);
        scenario("S3", "S3.csv", 120, 90, 60);
        assertEquals(0, recommendIn());
        try (Stream<Path> s = Files.list(dir)) {
            assertEquals(List.of("S1.csv", "S2.csv", "S3.csv", "recommendation.md"),
                    s.map(p -> p.getFileName().toString()).sorted(Comparator.comparing((String n) -> n.endsWith(".md")).thenComparing(n -> n)).toList());
        }
    }

    @Test
    void quotedCsvCellsAreParsed() {
        assertEquals(List.of("a", "b,c", "d\"e", ""), Recommender.splitCsv("a,\"b,c\",\"d\"\"e\","));
    }
}
