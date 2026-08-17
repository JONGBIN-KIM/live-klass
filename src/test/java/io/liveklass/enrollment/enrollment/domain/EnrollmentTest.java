package io.liveklass.enrollment.enrollment.domain;

import static org.assertj.core.api.Assertions.assertThat;

import io.liveklass.enrollment.enrollment.domain.Enrollment.CancelTransition;
import io.liveklass.enrollment.enrollment.domain.Enrollment.ConfirmTransition;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class EnrollmentTest {

    private static final Instant NOW = Instant.parse("2026-08-14T00:00:00Z");
    private static final Duration CANCELLATION_WINDOW = Duration.ofDays(7);

    @Test
    void confirmsStrictlyBeforeTheDeadline() {
        Enrollment enrollment = pending();

        ConfirmTransition transition = enrollment.confirm(
                NOW.plus(Duration.ofMinutes(10)).minusNanos(1_000)
        );

        assertThat(transition).isEqualTo(ConfirmTransition.CONFIRMED_NOW);
        assertThat(enrollment.status()).isEqualTo(EnrollmentStatus.CONFIRMED);
        assertThat(enrollment.confirm(NOW.plusSeconds(700)))
                .isEqualTo(ConfirmTransition.ALREADY_CONFIRMED);
    }

    @Test
    void expiresAtTheExactDeadline() {
        Enrollment enrollment = pending();

        ConfirmTransition transition = enrollment.confirm(NOW.plus(Duration.ofMinutes(10)));

        assertThat(transition).isEqualTo(ConfirmTransition.EXPIRED_NOW);
        assertThat(enrollment.status()).isEqualTo(EnrollmentStatus.CANCELLED);
        assertThat(enrollment.cancellationReason()).isEqualTo(CancellationReason.PAYMENT_TIMEOUT);
    }

    @Test
    void recordsTheReasonFromTheLinearizationTime() {
        Enrollment beforeDeadline = pending();
        Enrollment atDeadline = pending();

        assertThat(beforeDeadline.cancelByUser(NOW.plusSeconds(599), CANCELLATION_WINDOW))
                .isEqualTo(CancelTransition.CANCELLED_NOW);
        assertThat(beforeDeadline.cancellationReason()).isEqualTo(CancellationReason.USER_REQUEST);

        assertThat(atDeadline.cancelByUser(NOW.plusSeconds(600), CANCELLATION_WINDOW))
                .isEqualTo(CancelTransition.EXPIRED_NOW);
        assertThat(atDeadline.cancellationReason()).isEqualTo(CancellationReason.PAYMENT_TIMEOUT);
    }

    @Test
    void freeEnrollmentStartsConfirmedAndCanBeCancelledOnce() {
        Enrollment enrollment = Enrollment.confirmedFree(1L, 2L, NOW);

        assertThat(enrollment.status()).isEqualTo(EnrollmentStatus.CONFIRMED);
        assertThat(enrollment.holdExpiresAt()).isNull();
        assertThat(enrollment.cancelByUser(NOW.plusSeconds(1), CANCELLATION_WINDOW))
                .isEqualTo(CancelTransition.CANCELLED_NOW);
        assertThat(enrollment.cancelByUser(NOW.plusSeconds(2), CANCELLATION_WINDOW))
                .isEqualTo(CancelTransition.ALREADY_CANCELLED);
    }

    @Test
    void closesConfirmedCancellationAtTheExactConfiguredDeadline() {
        Enrollment beforeBoundary = Enrollment.confirmedFree(1L, 2L, NOW);
        Enrollment atBoundary = Enrollment.confirmedFree(1L, 3L, NOW);

        assertThat(beforeBoundary.cancelByUser(
                NOW.plus(CANCELLATION_WINDOW).minusNanos(1_000),
                CANCELLATION_WINDOW
        )).isEqualTo(CancelTransition.CANCELLED_NOW);
        assertThat(atBoundary.cancelByUser(
                NOW.plus(CANCELLATION_WINDOW),
                CANCELLATION_WINDOW
        )).isEqualTo(CancelTransition.WINDOW_CLOSED);
        assertThat(atBoundary.status()).isEqualTo(EnrollmentStatus.CONFIRMED);
    }

    private Enrollment pending() {
        return Enrollment.pending(1L, 2L, NOW, Duration.ofMinutes(10));
    }
}
