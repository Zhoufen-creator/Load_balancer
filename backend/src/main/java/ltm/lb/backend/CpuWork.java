package ltm.lb.backend;

/**
 * Simulated CPU work (ARCHITECTURE §16, D-026): busy-loops for N ms of wall-clock time by repeatedly hashing a
 * small buffer until {@link System#nanoTime()} passes the deadline. The hash result is stored in {@link #sink} so
 * the JIT cannot treat the loop as dead code.
 */
public final class CpuWork {
    public static final int MAX_MS = 1000;

    private volatile int ms;
    /** Result of the last busy loop; written so the loop has an observable side effect. */
    private volatile long sink;

    public CpuWork(int ms) {
        this.ms = check(ms);
    }

    static int check(int ms) {
        if (ms < 0 || ms > MAX_MS) {
            throw new IllegalArgumentException("cpu work ms must be 0.." + MAX_MS + ", got " + ms);
        }
        return ms;
    }

    public int ms() {
        return ms;
    }

    public void ms(int value) {
        this.ms = check(value);
    }

    /** Busy-loops for the currently configured number of milliseconds. */
    public void run() {
        run(ms);
    }

    /** Busy-loops for {@code millis} ms of wall-clock time (no-op when ≤ 0). */
    public void run(int millis) {
        if (millis <= 0) {
            return;
        }
        long deadline = System.nanoTime() + millis * 1_000_000L;
        byte[] buf = new byte[64];
        long h = 0xcbf29ce484222325L ^ sink;
        do {
            for (int i = 0; i < buf.length; i++) {
                h ^= buf[i];
                h *= 0x100000001b3L; // FNV-1a 64-bit prime
                buf[i] = (byte) (h >>> 29);
            }
        } while (System.nanoTime() < deadline);
        sink = h;
    }

    /** Last loop result (exposed only so the field is read somewhere; useful in tests). */
    long sink() {
        return sink;
    }
}
