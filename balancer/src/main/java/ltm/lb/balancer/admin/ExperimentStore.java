package ltm.lb.balancer.admin;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * In-memory copy of the last experiment results sent by {@code loadgen experiment} (FR-47, D-027; ARCHITECTURE §3).
 * Newest last, at most {@link #MAX_RESULTS} entries (oldest dropped). Thread-safe; listeners are told after every
 * change (outside the lock) so the dashboard hub can push the full list. Lost on restart by design.
 */
public final class ExperimentStore {
    private static final Logger LOG = Logger.getLogger(ExperimentStore.class.getName());
    public static final int MAX_RESULTS = 200;

    private final int capacity;
    private final Deque<Map<String, Object>> results = new ArrayDeque<>();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private long version;

    public ExperimentStore() {
        this(MAX_RESULTS);
    }

    public ExperimentStore(int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be >= 1");
        }
        this.capacity = capacity;
    }

    /** Called (on the changing thread, outside the lock) after every {@link #add} and {@link #clear}. */
    public void addListener(Runnable listener) {
        listeners.add(listener);
    }

    /** Appends one result (an unmodifiable copy is kept); drops the oldest beyond capacity. Returns the new size. */
    public int add(Map<String, Object> result) {
        Map<String, Object> copy = Collections.unmodifiableMap(new LinkedHashMap<>(result));
        int size;
        synchronized (results) {
            results.addLast(copy);
            while (results.size() > capacity) {
                results.removeFirst();
            }
            version++;
            size = results.size();
        }
        fireChanged();
        return size;
    }

    /** Removes every result; returns how many were removed. Listeners are notified even when it was already empty. */
    public int clear() {
        int removed;
        synchronized (results) {
            removed = results.size();
            results.clear();
            version++;
        }
        fireChanged();
        return removed;
    }

    /** Snapshot of the stored results, oldest first (newest last). */
    public List<Map<String, Object>> list() {
        synchronized (results) {
            return new ArrayList<>(results);
        }
    }

    public int size() {
        synchronized (results) {
            return results.size();
        }
    }

    public int capacity() {
        return capacity;
    }

    /** Increases on every change; lets callers detect a change between two reads. */
    public long version() {
        synchronized (results) {
            return version;
        }
    }

    private void fireChanged() {
        for (Runnable l : listeners) {
            try {
                l.run();
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "experiment store listener failed", e);
            }
        }
    }
}
