package ltm.lb.loadgen;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * {@code loadgen recommend} (API.md §6.3, EXPERIMENTS §7.1, D-031): offline step that reads the CSV files written by
 * the experiment mode and picks the default algorithm. It talks to no server and never edits any config file.
 *
 * <p>{@link #run(String[], PrintStream, PrintStream)} returns the exit code: 0 recommendation made, 2 bad arguments,
 * 4 not enough data (S2 or S3 missing, an algorithm with fewer than 2 repeats, or no algorithm left after
 * disqualification).
 */
public final class Recommender {

    static final List<String> SCENARIOS = List.of("S1", "S2", "S3");
    /** Simplest first (EXPERIMENTS §7.1 step 4). */
    static final List<String> SIMPLICITY = List.of("ROUND_ROBIN", "LEAST_ACTIVE_REQUESTS", "DYNAMIC_WEIGHTED_SCORING");
    static final int MIN_REPEATS = 2;

    private Recommender() {
    }

    /** Mean, sample sd, number of repeats and total errors of one scenario x algorithm cell. */
    record Cell(double mean, double sd, int n, long errors) {
        String fmt() {
            return String.format(Locale.ROOT, "%.2f ± %.2f", mean, sd);
        }
    }

    /** Run with the process console. */
    public static int run(String[] args) {
        return run(args, System.out, System.err);
    }

    /** Run; {@code args} are the CLI options, with or without a leading {@code recommend}. */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        String in = null;
        String label = "main";
        try {
            int i = 0;
            if (args.length > 0 && "recommend".equals(args[0])) {
                i = 1;
            }
            for (; i < args.length; i++) {
                String a = args[i];
                if (!a.startsWith("--")) {
                    throw new IllegalArgumentException("unexpected argument " + a);
                }
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException(a + " needs a value");
                }
                String v = args[++i];
                switch (a) {
                    case "--in" -> in = v;
                    case "--label" -> label = v;
                    default -> throw new IllegalArgumentException("unknown option " + a);
                }
            }
            if (in == null) {
                throw new IllegalArgumentException("--in is required");
            }
            if (label.isBlank()) {
                throw new IllegalArgumentException("--label must not be blank");
            }
            if (!Files.isDirectory(Path.of(in))) {
                throw new IllegalArgumentException("--in is not a directory: " + in);
            }
        } catch (IllegalArgumentException e) {
            err.println("error: " + e.getMessage());
            err.println("usage: loadgen recommend --in <run folder> [--label main]");
            return 2;
        }
        Path dir = Path.of(in);

        // scenario -> algorithm -> p95 values / error count
        Map<String, Map<String, List<Double>>> p95 = new HashMap<>();
        Map<String, Map<String, Long>> errs = new HashMap<>();
        try {
            readAll(dir, label, p95, errs);
        } catch (IOException | IllegalArgumentException e) {
            err.println("error: " + e.getMessage());
            return 4;
        }

        for (String s : List.of("S2", "S3")) {
            if (p95.getOrDefault(s, Map.of()).isEmpty()) {
                err.println("error: no rows for scenario " + s + " with label " + label + " in " + dir + " (not enough data)");
                return 4;
            }
        }
        // statistics per scenario x algorithm
        Map<String, Map<String, Cell>> cells = new HashMap<>();
        TreeSet<String> names = new TreeSet<>();
        for (String s : SCENARIOS) {
            Map<String, Cell> m = new HashMap<>();
            for (var e : p95.getOrDefault(s, Map.of()).entrySet()) {
                double[] v = e.getValue().stream().mapToDouble(Double::doubleValue).toArray();
                m.put(e.getKey(), new Cell(ExperimentSummary.mean(v), ExperimentSummary.sd(v), v.length, errs.get(s).getOrDefault(e.getKey(), 0L)));
                names.add(e.getKey());
            }
            cells.put(s, m);
        }
        List<String> algs = new ArrayList<>(names);
        algs.sort(Comparator.comparingInt(Recommender::simplicityIndex).thenComparing(Comparator.naturalOrder()));
        for (String a : algs) {
            for (String s : SCENARIOS) {
                Cell c = cells.get(s).get(a);
                if (c != null && c.n() < MIN_REPEATS) {
                    err.println("error: " + a + " has only " + c.n() + " repeat(s) in " + s + " (need at least " + MIN_REPEATS + "; not enough data)");
                    return 4;
                }
            }
            for (String s : List.of("S2", "S3")) {
                if (!cells.get(s).containsKey(a)) {
                    err.println("error: " + a + " has no rows in " + s + " (not enough data)");
                    return 4;
                }
            }
        }

        // §7.1 step 1: disqualify algorithms with errors in S1-S3
        Map<String, String> disqualified = new LinkedHashMap<>();
        List<String> qualified = new ArrayList<>();
        for (String a : algs) {
            List<String> where = new ArrayList<>();
            for (String s : SCENARIOS) {
                Cell c = cells.get(s).get(a);
                if (c != null && c.errors() > 0) {
                    where.add(s + ": " + c.errors() + " error(s)");
                }
            }
            if (where.isEmpty()) {
                qualified.add(a);
            } else {
                disqualified.put(a, String.join(", ", where));
            }
        }
        if (qualified.isEmpty()) {
            err.println("error: every algorithm was disqualified by errors, no recommendation possible: " + disqualified);
            return 4;
        }

        // step 2: pass/fail in S2 and S3 against the best qualified mean p95
        Map<String, Map<String, Boolean>> pass = new HashMap<>();
        Map<String, Map<String, Double>> diffs = new HashMap<>();
        Map<String, Double> bestMean = new HashMap<>();
        for (String s : List.of("S2", "S3")) {
            String best = qualified.stream().min(Comparator.comparingDouble(a -> cells.get(s).get(a).mean())).orElseThrow();
            bestMean.put(s, cells.get(s).get(best).mean());
            Map<String, Boolean> ps = new HashMap<>();
            Map<String, Double> ds = new HashMap<>();
            for (String a : qualified) {
                double d = cells.get(s).get(a).mean() - cells.get(s).get(best).mean();
                ds.put(a, d);
                ps.put(a, a.equals(best) || !meaningfullyWorse(cells.get(s).get(a), cells.get(s).get(best)));
            }
            pass.put(s, ps);
            diffs.put(s, ds);
        }

        // step 3: candidates
        List<String> candidates = new ArrayList<>();
        for (String a : qualified) {
            if (pass.get("S2").get(a) && pass.get("S3").get(a)) {
                candidates.add(a);
            }
        }
        boolean byRank = candidates.isEmpty();
        Map<String, Integer> rankSum = new LinkedHashMap<>();
        if (byRank) {
            for (String a : qualified) {
                int sum = 0;
                for (String s : List.of("S2", "S3")) {
                    final String sc = s;
                    long better = qualified.stream().filter(o -> cells.get(sc).get(o).mean() < cells.get(sc).get(a).mean()).count();
                    sum += (int) better + 1;
                }
                rankSum.put(a, sum);
            }
            int min = rankSum.values().stream().mapToInt(Integer::intValue).min().orElseThrow();
            for (String a : qualified) {
                if (rankSum.get(a) == min) {
                    candidates.add(a);
                }
            }
        }

        // step 4: choose
        boolean allSimilar = true;
        for (int x = 0; x < candidates.size() && allSimilar; x++) {
            for (int y = x + 1; y < candidates.size() && allSimilar; y++) {
                for (String s : List.of("S2", "S3")) {
                    if (meaningfullyDifferent(cells.get(s).get(candidates.get(x)), cells.get(s).get(candidates.get(y)))) {
                        allSimilar = false;
                        break;
                    }
                }
            }
        }
        String chosen;
        String why;
        if (candidates.size() == 1) {
            chosen = candidates.get(0);
            why = "the only candidate";
        } else if (allSimilar) {
            chosen = candidates.stream().min(Comparator.comparingInt(Recommender::simplicityIndex).thenComparing(Comparator.naturalOrder())).orElseThrow();
            why = "candidates " + candidates + " are not meaningfully different from each other, so the simplest one (RR, LAR, DWS) is chosen";
        } else {
            chosen = candidates.stream().min(Comparator.comparingDouble((String a) -> avgS23(cells, a))
                    .thenComparingInt(Recommender::simplicityIndex)).orElseThrow();
            why = "lowest mean p95 averaged over S2 and S3 among " + candidates;
        }

        // step 5: S1 check against RR
        String s1Flag = null;
        Cell c1 = cells.get("S1").get(chosen);
        Cell rr1 = cells.get("S1").get("ROUND_ROBIN");
        if (!"ROUND_ROBIN".equals(chosen) && c1 != null && rr1 != null && meaningfullyWorse(c1, rr1)) {
            s1Flag = String.format(Locale.ROOT, "S1 FLAG: %s is meaningfully worse than ROUND_ROBIN in S1 (mean p95 %s vs %s ms, difference %.2f ms > 2 x max sd = %.2f ms). "
                    + "The recommendation stands; explain the S1 result in the report.", chosen, c1.fmt(), rr1.fmt(), c1.mean() - rr1.mean(),
                    2 * Math.max(c1.sd(), rr1.sd()));
        }

        // report
        StringBuilder md = new StringBuilder();
        md.append("# Recommendation\n\n");
        md.append("Recommended default algorithm: **").append(chosen).append("**\n\n");
        md.append("- Run folder: ").append(dir).append('\n');
        md.append("- Label: ").append(label).append('\n');
        md.append("- Reason: ").append(why).append('\n');
        if (byRank) {
            md.append("- No algorithm passed both S2 and S3; candidates are those with the lowest sum of p95 ranks over S2 and S3.\n");
        }
        md.append("\n## p95 latency (ms), mean ± sd over repeats\n\n");
        md.append("| Algorithm | S1 | S2 | S3 | Errors (S1/S2/S3) |\n|---|---|---|---|---|\n");
        for (String a : algs) {
            md.append("| ").append(a);
            StringBuilder er = new StringBuilder();
            for (String s : SCENARIOS) {
                Cell c = cells.get(s).get(a);
                md.append(" | ").append(c == null ? "-" : c.fmt() + " (n=" + c.n() + ")");
                if (er.length() > 0) {
                    er.append('/');
                }
                er.append(c == null ? "-" : String.valueOf(c.errors()));
            }
            md.append(" | ").append(er).append(" |\n");
        }
        md.append("\n## Disqualified (errors > 0 in S1-S3)\n\n");
        if (disqualified.isEmpty()) {
            md.append("None.\n");
        } else {
            disqualified.forEach((a, r) -> md.append("- ").append(a).append(": ").append(r).append('\n'));
        }
        md.append("\n## S2 / S3 pass (mean p95 within 2 x the larger sd of the best)\n\n");
        md.append(String.format(Locale.ROOT, "Best mean p95: S2 %.2f ms, S3 %.2f ms.%n%n", bestMean.get("S2"), bestMean.get("S3")));
        md.append("| Algorithm | S2 | S3 | Candidate |\n|---|---|---|---|\n");
        for (String a : qualified) {
            md.append("| ").append(a);
            for (String s : List.of("S2", "S3")) {
                md.append(String.format(Locale.ROOT, " | %s (+%.2f ms)", pass.get(s).get(a) ? "pass" : "fail", diffs.get(s).get(a)));
            }
            md.append(" | ").append(candidates.contains(a) ? "yes" : "no").append(" |\n");
        }
        if (byRank) {
            md.append("\nSum of p95 ranks over S2 and S3: ");
            StringBuilder rs = new StringBuilder();
            rankSum.forEach((a, r) -> rs.append(rs.length() > 0 ? ", " : "").append(a).append('=').append(r));
            md.append(rs).append(".\n");
        }
        md.append("\n## S1 check\n\n");
        if (s1Flag != null) {
            md.append(s1Flag).append('\n');
        } else if (c1 == null || rr1 == null) {
            md.append("Not checked: S1 data for the chosen algorithm or ROUND_ROBIN is missing.\n");
        } else {
            md.append("No flag: ").append(chosen).append(" is not meaningfully worse than ROUND_ROBIN in S1.\n");
        }
        md.append("\nRule of thumb (EXPERIMENTS §7): a difference is meaningful only if larger than twice the larger standard deviation of the two groups; ");
        md.append("with 3 repeats this is not a formal significance test. This tool does not edit any config file.\n");
        String text = md.toString();

        try {
            Files.writeString(dir.resolve("recommendation.md"), text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            err.println("error: cannot write recommendation.md: " + e.getMessage());
            return 4;
        }
        // the console may not be able to show the plus-minus sign (e.g. a legacy Windows code page)
        String console = out.charset().newEncoder().canEncode('±') ? text : text.replace("±", "+/-");
        out.println(console);
        out.println("Wrote " + dir.resolve("recommendation.md"));
        out.println("RECOMMENDED: " + chosen);
        out.flush();
        return 0;
    }

    private static double avgS23(Map<String, Map<String, Cell>> cells, String a) {
        return (cells.get("S2").get(a).mean() + cells.get("S3").get(a).mean()) / 2;
    }

    private static int simplicityIndex(String a) {
        int i = SIMPLICITY.indexOf(a);
        return i < 0 ? SIMPLICITY.size() : i;
    }

    /** {@code a} is worse than {@code b} by more than twice the larger sd. */
    static boolean meaningfullyWorse(Cell a, Cell b) {
        return a.mean() - b.mean() > 2 * Math.max(a.sd(), b.sd());
    }

    static boolean meaningfullyDifferent(Cell a, Cell b) {
        return Math.abs(a.mean() - b.mean()) > 2 * Math.max(a.sd(), b.sd());
    }

    // ------------------------------------------------------------------ CSV reading

    private static void readAll(Path dir, String label, Map<String, Map<String, List<Double>>> p95, Map<String, Map<String, Long>> errs)
            throws IOException {
        for (String s : SCENARIOS) {
            p95.put(s, new TreeMap<>());
            errs.put(s, new TreeMap<>());
        }
        List<Path> files;
        try (Stream<Path> st = Files.list(dir)) {
            files = st.filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv")).sorted().toList();
        }
        for (Path f : files) {
            List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
            if (lines.isEmpty()) {
                continue;
            }
            List<String> header = splitCsv(lines.get(0));
            int iScenario = header.indexOf("scenario");
            int iLabel = header.indexOf("label");
            int iAlg = header.indexOf("algorithm");
            int iP95 = header.indexOf("p95");
            int iErr = header.indexOf("errors");
            if (iScenario < 0 || iLabel < 0 || iAlg < 0 || iP95 < 0 || iErr < 0) {
                continue; // not an experiment CSV
            }
            for (int n = 1; n < lines.size(); n++) {
                if (lines.get(n).isBlank()) {
                    continue;
                }
                List<String> c = splitCsv(lines.get(n));
                int need = Math.max(Math.max(iScenario, iLabel), Math.max(Math.max(iAlg, iP95), iErr));
                if (c.size() <= need) {
                    throw new IllegalArgumentException(f.getFileName() + " line " + (n + 1) + ": too few columns");
                }
                String scenario = c.get(iScenario).trim();
                if (!c.get(iLabel).trim().equals(label) || !SCENARIOS.contains(scenario)) {
                    continue;
                }
                String alg = c.get(iAlg).trim();
                try {
                    p95.get(scenario).computeIfAbsent(alg, k -> new ArrayList<>()).add(Double.parseDouble(c.get(iP95).trim()));
                    errs.get(scenario).merge(alg, Long.parseLong(c.get(iErr).trim()), Long::sum);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException(f.getFileName() + " line " + (n + 1) + ": bad number (" + e.getMessage() + ")");
                }
            }
        }
    }

    /** Minimal CSV split with double-quote support. */
    static List<String> splitCsv(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (quoted) {
                if (ch == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        sb.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    sb.append(ch);
                }
            } else if (ch == '"') {
                quoted = true;
            } else if (ch == ',') {
                out.add(sb.toString());
                sb.setLength(0);
            } else {
                sb.append(ch);
            }
        }
        out.add(sb.toString());
        return out;
    }
}
