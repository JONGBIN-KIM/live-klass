package io.liveklass.enrollment.common.time;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * Canonical UTC instant policy for MySQL {@code DATETIME(6)} columns.
 */
public final class MySqlDateTime6 {

    /*
     * MySQL accepts DATETIME values from year 1000, but JDBC Timestamp/Calendar
     * conversion before the Gregorian cutover is driver-dependent. Keep the
     * public persistence boundary inside the unambiguous proleptic UTC range.
     */
    public static final Instant MIN = Instant.parse("1582-10-15T00:00:00Z");
    public static final Instant MAX = Instant.parse("9999-12-31T23:59:59.999999Z");

    private MySqlDateTime6() {
    }

    public static Instant normalize(Instant value, String field) {
        if (value == null) {
            throw new IllegalArgumentException(field + " must not be null");
        }

        Instant normalized = value.truncatedTo(ChronoUnit.MICROS);
        if (!isWithinRange(normalized)) {
            throw new IllegalArgumentException(
                    field + " must be within the MySQL DATETIME(6) UTC range");
        }
        return normalized;
    }

    public static boolean isRepresentable(Instant value) {
        return value != null && isWithinRange(value.truncatedTo(ChronoUnit.MICROS));
    }

    public static boolean isCanonical(Instant value) {
        return value != null
                && value.getNano() % 1_000 == 0
                && isWithinRange(value);
    }

    private static boolean isWithinRange(Instant value) {
        return !value.isBefore(MIN) && !value.isAfter(MAX);
    }
}
