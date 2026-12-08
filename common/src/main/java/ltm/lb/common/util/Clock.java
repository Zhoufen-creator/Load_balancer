package ltm.lb.common.util;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;

/** Time source; production uses {@link #SYSTEM}, tests use {@link FakeClock}. */
public interface Clock {
    long nanoTime();

    long currentTimeMillis();

    default OffsetDateTime now() {
        return OffsetDateTime.ofInstant(java.time.Instant.ofEpochMilli(currentTimeMillis()), java.time.ZoneId.systemDefault());
    }

    default String isoNow() {
        return iso(currentTimeMillis());
    }

    DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX");

    static String iso(long epochMillis) {
        return OffsetDateTime.ofInstant(java.time.Instant.ofEpochMilli(epochMillis), java.time.ZoneId.systemDefault()).format(ISO);
    }

    Clock SYSTEM = new Clock() {
        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

        @Override
        public long currentTimeMillis() {
            return System.currentTimeMillis();
        }
    };
}
