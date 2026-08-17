package io.liveklass.enrollment.course.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.liveklass.enrollment.common.time.MySqlDateTime6;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class CourseTest {

    private static final Instant NOW = Instant.parse("2026-08-14T00:00:00Z");

    @Test
    void followsTheOnlyAllowedRecruitmentStatePath() {
        Course course = course(2);

        assertThat(course.status()).isEqualTo(CourseStatus.DRAFT);
        assertThat(course.open(NOW.plusSeconds(1))).isTrue();
        assertThat(course.open(NOW.plusSeconds(2))).isFalse();
        assertThat(course.close(NOW.plusSeconds(3))).isTrue();
        assertThat(course.close(NOW.plusSeconds(4))).isFalse();
        assertThatThrownBy(() -> course.open(NOW.plusSeconds(5)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsClosingADraft() {
        assertThatThrownBy(() -> course(1).close(NOW.plusSeconds(1)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void guardsSeatBoundsInsideTheAggregate() {
        Course course = course(1);
        course.open(NOW.plusSeconds(1));

        course.reserveSeat(NOW.plusSeconds(2));
        assertThat(course.occupiedCount()).isEqualTo(1);
        assertThat(course.remainingCount()).isZero();
        assertThatThrownBy(() -> course.reserveSeat(NOW.plusSeconds(3)))
                .isInstanceOf(IllegalStateException.class);

        course.releaseSeat(NOW.plusSeconds(4));
        assertThat(course.occupiedCount()).isZero();
        assertThatThrownBy(() -> course.releaseSeat(NOW.plusSeconds(5)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void enforcesMySqlDateTimeRangeAndMicrosecondPeriodSemantics() {
        Instant start = Instant.parse("2026-09-01T00:00:00.000000100Z");
        Instant end = Instant.parse("2026-09-01T00:00:00.000001900Z");
        Course normalized = course(start, end);

        assertThat(normalized.startsAt()).isEqualTo(Instant.parse("2026-09-01T00:00:00Z"));
        assertThat(normalized.endsAt()).isEqualTo(Instant.parse("2026-09-01T00:00:00.000001Z"));

        Course boundary = course(MySqlDateTime6.MIN, MySqlDateTime6.MAX);
        assertThat(boundary.startsAt()).isEqualTo(MySqlDateTime6.MIN);
        assertThat(boundary.endsAt()).isEqualTo(MySqlDateTime6.MAX);

        assertThatThrownBy(() -> course(
                start,
                Instant.parse("2026-09-01T00:00:00.000000900Z")
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> course(
                MySqlDateTime6.MIN.minusNanos(1),
                MySqlDateTime6.MIN.plusNanos(1_000)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> course(
                MySqlDateTime6.MAX.minusNanos(1_000),
                MySqlDateTime6.MAX.plusNanos(1_000)
        )).isInstanceOf(IllegalArgumentException.class);
    }

    private Course course(int capacity) {
        return Course.create(
                10L,
                "Reliable concurrency",
                "A class with explicit invariants",
                Money.of("10.00", "USD"),
                capacity,
                NOW.plusSeconds(3600),
                NOW.plusSeconds(7200),
                NOW
        );
    }

    private Course course(Instant startsAt, Instant endsAt) {
        return Course.create(
                10L,
                "Reliable persistence",
                "A class with explicit time invariants",
                Money.of("10.00", "USD"),
                2,
                startsAt,
                endsAt,
                NOW
        );
    }
}
