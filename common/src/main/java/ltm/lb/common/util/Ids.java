package ltm.lb.common.util;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/** Request id generation: 8 hex chars from a counter mixed with random bits. */
public final class Ids {
    private static final Pattern VALID = Pattern.compile("[A-Za-z0-9-]{1,64}");
    private final AtomicInteger counter = new AtomicInteger(ThreadLocalRandom.current().nextInt());

    public String next() {
        int c = counter.getAndIncrement();
        int r = ThreadLocalRandom.current().nextInt(256);
        int v = (c << 8) ^ r ^ (c >>> 24);
        return String.format("%08x", v);
    }

    public static boolean isValid(String id) {
        return id != null && VALID.matcher(id).matches();
    }
}
