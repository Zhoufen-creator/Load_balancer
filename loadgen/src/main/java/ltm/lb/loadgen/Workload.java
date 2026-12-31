package ltm.lb.loadgen;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/** Immutable request schedule shared by all workers and replayed for each algorithm. */
final class Workload {
    static final List<String> TASKS = List.of("info", "prime", "resize", "sleep");
    record Target(String task, URI uri) {}
    final String type;
    final String mode;
    final long seed;
    private final Target[] schedule;

    Workload(URI base, String type, String mode, long seed) {
        this.type = type;
        this.mode = mode;
        this.seed = seed;
        if (!List.of("light", "medium", "heavy").contains(mode)) {
            throw new IllegalArgumentException("--mode must be light, medium or heavy");
        }
        if (type.equals("url")) {
            schedule = new Target[]{new Target(type, base)};
        } else if (type.equals("mixed")) {
            var block = new ArrayList<Target>();
            for (int i = 0; i < TASKS.size(); i++) {
                block.addAll(Collections.nCopies(4 - i, target(base, TASKS.get(i))));
            }
            // Every ten requests have the same proportions, even during timed runs.
            Random random = new Random(seed);
            schedule = new Target[10000];
            for (int i = 0; i < schedule.length; i += block.size()) {
                Collections.shuffle(block, random);
                for (int j = 0; j < block.size(); j++) schedule[i + j] = block.get(j);
            }
        } else if (TASKS.contains(type)) {
            schedule = new Target[]{target(base, type)};
        } else {
            throw new IllegalArgumentException("--task must be info, prime, resize, sleep or mixed");
        }
    }

    private Target target(URI base, String task) {
        String path = task.equals("resize") ? "image/resize" : task;
        return new Target(task, base.resolve("/api/" + path + (task.equals("info") ? "" : "?mode=" + mode)));
    }

    Target at(int index) {
        return schedule[Math.floorMod(index, schedule.length)];
    }
}
