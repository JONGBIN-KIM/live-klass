package io.liveklass.enrollment.enrollment.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

@Entity
@Table(name = "enrollment")
public class Enrollment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "course_id", nullable = false)
    private long courseId;

    @Column(name = "user_id", nullable = false)
    private long userId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private EnrollmentStatus status;

    @Enumerated(EnumType.STRING)
    @Column(name = "cancellation_reason", length = 32)
    private CancellationReason cancellationReason;

    @Column(name = "hold_expires_at", columnDefinition = "datetime(6)")
    private Instant holdExpiresAt;

    @Column(name = "confirmed_at", columnDefinition = "datetime(6)")
    private Instant confirmedAt;

    @Column(name = "cancelled_at", columnDefinition = "datetime(6)")
    private Instant cancelledAt;

    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant updatedAt;

    @Version
    @Column(nullable = false)
    private long version;

    protected Enrollment() {
    }

    private Enrollment(
            long courseId,
            long userId,
            EnrollmentStatus status,
            Instant holdExpiresAt,
            Instant confirmedAt,
            Instant now
    ) {
        this.courseId = courseId;
        this.userId = userId;
        this.status = status;
        this.holdExpiresAt = holdExpiresAt;
        this.confirmedAt = confirmedAt;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public static Enrollment pending(
            long courseId,
            long userId,
            Instant now,
            Duration holdDuration
    ) {
        validateIds(courseId, userId);
        Instant normalizedNow = microsecond(now, "now");
        Objects.requireNonNull(holdDuration, "holdDuration must not be null");
        if (holdDuration.isZero() || holdDuration.isNegative()) {
            throw new IllegalArgumentException("holdDuration must be positive");
        }
        Instant expiresAt = microsecond(normalizedNow.plus(holdDuration), "holdExpiresAt");
        return new Enrollment(
                courseId,
                userId,
                EnrollmentStatus.PENDING,
                expiresAt,
                null,
                normalizedNow
        );
    }

    public static Enrollment confirmedFree(long courseId, long userId, Instant now) {
        validateIds(courseId, userId);
        Instant normalizedNow = microsecond(now, "now");
        return new Enrollment(
                courseId,
                userId,
                EnrollmentStatus.CONFIRMED,
                null,
                normalizedNow,
                normalizedNow
        );
    }

    public ConfirmTransition confirm(Instant now) {
        Instant normalizedNow = microsecond(now, "now");
        if (status == EnrollmentStatus.CONFIRMED) {
            return ConfirmTransition.ALREADY_CONFIRMED;
        }
        if (status == EnrollmentStatus.CANCELLED) {
            return cancellationReason == CancellationReason.PAYMENT_TIMEOUT
                    ? ConfirmTransition.ALREADY_EXPIRED
                    : ConfirmTransition.INVALID_STATE;
        }
        if (isPastDeadline(normalizedNow)) {
            cancel(CancellationReason.PAYMENT_TIMEOUT, normalizedNow);
            return ConfirmTransition.EXPIRED_NOW;
        }
        status = EnrollmentStatus.CONFIRMED;
        confirmedAt = normalizedNow;
        updatedAt = normalizedNow;
        return ConfirmTransition.CONFIRMED_NOW;
    }

    public CancelTransition cancelByUser(Instant now, Duration cancellationWindow) {
        Instant normalizedNow = microsecond(now, "now");
        Objects.requireNonNull(cancellationWindow, "cancellationWindow must not be null");
        if (cancellationWindow.isZero() || cancellationWindow.isNegative()) {
            throw new IllegalArgumentException("cancellationWindow must be positive");
        }
        if (status == EnrollmentStatus.CANCELLED) {
            return CancelTransition.ALREADY_CANCELLED;
        }
        if (status == EnrollmentStatus.PENDING && isPastDeadline(normalizedNow)) {
            cancel(CancellationReason.PAYMENT_TIMEOUT, normalizedNow);
            return CancelTransition.EXPIRED_NOW;
        }
        if (status == EnrollmentStatus.CONFIRMED
                && !normalizedNow.isBefore(confirmedAt.plus(cancellationWindow))) {
            return CancelTransition.WINDOW_CLOSED;
        }
        cancel(CancellationReason.USER_REQUEST, normalizedNow);
        return CancelTransition.CANCELLED_NOW;
    }

    public boolean expire(Instant now) {
        Instant normalizedNow = microsecond(now, "now");
        if (status != EnrollmentStatus.PENDING || !isPastDeadline(normalizedNow)) {
            return false;
        }
        cancel(CancellationReason.PAYMENT_TIMEOUT, normalizedNow);
        return true;
    }

    public boolean isPastDeadline(Instant now) {
        return status == EnrollmentStatus.PENDING
                && !microsecond(now, "now").isBefore(holdExpiresAt);
    }

    public boolean isActive() {
        return status == EnrollmentStatus.PENDING || status == EnrollmentStatus.CONFIRMED;
    }

    private void cancel(CancellationReason reason, Instant now) {
        status = EnrollmentStatus.CANCELLED;
        cancellationReason = reason;
        cancelledAt = now;
        updatedAt = now;
    }

    public Long id() {
        return id;
    }

    public long courseId() {
        return courseId;
    }

    public long userId() {
        return userId;
    }

    public EnrollmentStatus status() {
        return status;
    }

    public CancellationReason cancellationReason() {
        return cancellationReason;
    }

    public Instant holdExpiresAt() {
        return holdExpiresAt;
    }

    public Instant confirmedAt() {
        return confirmedAt;
    }

    public Instant cancelledAt() {
        return cancelledAt;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public Instant updatedAt() {
        return updatedAt;
    }

    private static void validateIds(long courseId, long userId) {
        if (courseId <= 0 || userId <= 0) {
            throw new IllegalArgumentException("courseId and userId must be positive");
        }
    }

    private static Instant microsecond(Instant value, String field) {
        return Objects.requireNonNull(value, field + " must not be null")
                .truncatedTo(ChronoUnit.MICROS);
    }

    public enum ConfirmTransition {
        CONFIRMED_NOW,
        ALREADY_CONFIRMED,
        EXPIRED_NOW,
        ALREADY_EXPIRED,
        INVALID_STATE
    }

    public enum CancelTransition {
        CANCELLED_NOW,
        EXPIRED_NOW,
        ALREADY_CANCELLED,
        WINDOW_CLOSED
    }
}
