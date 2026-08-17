package io.liveklass.enrollment.enrollment.application;

import io.liveklass.enrollment.common.config.LiveklassProperties;
import io.liveklass.enrollment.common.error.ErrorCode;
import io.liveklass.enrollment.common.error.ServiceException;
import io.liveklass.enrollment.common.time.TransactionTimeProvider;
import io.liveklass.enrollment.course.application.port.CourseRepository;
import io.liveklass.enrollment.course.domain.Course;
import io.liveklass.enrollment.course.domain.CourseStatus;
import io.liveklass.enrollment.enrollment.application.EnrollmentCommandResult.Outcome;
import io.liveklass.enrollment.enrollment.application.port.EnrollmentRepository;
import io.liveklass.enrollment.enrollment.domain.CancellationReason;
import io.liveklass.enrollment.enrollment.domain.Enrollment;
import io.liveklass.enrollment.enrollment.domain.Enrollment.CancelTransition;
import io.liveklass.enrollment.enrollment.domain.Enrollment.ConfirmTransition;
import io.liveklass.enrollment.enrollment.domain.EnrollmentStatus;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EnrollmentCommandService {

    private static final int MAX_INLINE_EXPIRATIONS = 50;

    private final CourseRepository courseRepository;
    private final EnrollmentRepository enrollmentRepository;
    private final TransactionTimeProvider timeProvider;
    private final LiveklassProperties properties;

    public EnrollmentCommandService(
            CourseRepository courseRepository,
            EnrollmentRepository enrollmentRepository,
            TransactionTimeProvider timeProvider,
            LiveklassProperties properties
    ) {
        this.courseRepository = courseRepository;
        this.enrollmentRepository = enrollmentRepository;
        this.timeProvider = timeProvider;
        this.properties = properties;
    }

    @Transactional
    public EnrollmentCommandResult enroll(long courseId, long userId) {
        Course course = lockedCourse(courseId);
        normalizeExpiredSeats(course, timeProvider.now());

        Enrollment existing = enrollmentRepository
                .findByCourseAndUserForUpdate(courseId, userId)
                .orElse(null);
        Instant now = timeProvider.now();
        if (existing != null) {
            return existingEnrollment(course, existing, now);
        }

        if (course.status() != CourseStatus.OPEN) {
            throw new ServiceException(
                    ErrorCode.INVALID_STATE,
                    "Only an OPEN class accepts new enrollments"
            );
        }
        if (course.isSoldOut()) {
            throw new ServiceException(ErrorCode.SOLD_OUT, "The class has no remaining seats");
        }

        course.reserveSeat(now);
        Enrollment enrollment = course.price().isFree()
                ? Enrollment.confirmedFree(courseId, userId, now)
                : Enrollment.pending(
                        courseId,
                        userId,
                        now,
                        properties.getEnrollment().getHoldDuration()
                );
        Enrollment saved = enrollmentRepository.saveAndFlush(enrollment);
        return new EnrollmentCommandResult(saved, Outcome.CREATED, now);
    }

    @Transactional
    public EnrollmentCommandResult confirm(long courseId, long enrollmentId, long userId) {
        Course course = lockedCourse(courseId);
        Enrollment enrollment = lockedOwnedEnrollment(courseId, enrollmentId, userId);
        Instant now = timeProvider.now();

        ConfirmTransition transition = enrollment.confirm(now);
        return switch (transition) {
            case CONFIRMED_NOW, ALREADY_CONFIRMED ->
                    new EnrollmentCommandResult(enrollment, Outcome.SUCCESS, now);
            case EXPIRED_NOW -> {
                course.releaseSeat(now);
                yield new EnrollmentCommandResult(enrollment, Outcome.EXPIRED, now);
            }
            case ALREADY_EXPIRED ->
                    new EnrollmentCommandResult(enrollment, Outcome.EXPIRED, now);
            case INVALID_STATE -> throw new ServiceException(
                    ErrorCode.INVALID_STATE,
                    "A user-cancelled enrollment cannot be confirmed"
            );
        };
    }

    @Transactional
    public EnrollmentCommandResult cancel(long courseId, long enrollmentId, long userId) {
        Course course = lockedCourse(courseId);
        Enrollment enrollment = lockedOwnedEnrollment(courseId, enrollmentId, userId);
        Instant now = timeProvider.now();

        CancelTransition transition = enrollment.cancelByUser(
                now,
                properties.getEnrollment().getCancellationWindow()
        );
        if (transition == CancelTransition.WINDOW_CLOSED) {
            throw new ServiceException(
                    ErrorCode.CANCELLATION_WINDOW_CLOSED,
                    "The confirmed enrollment is outside the cancellation window",
                    Map.of("cancellableUntil", enrollment.confirmedAt().plus(
                            properties.getEnrollment().getCancellationWindow()))
            );
        }
        if (transition == CancelTransition.CANCELLED_NOW
                || transition == CancelTransition.EXPIRED_NOW) {
            course.releaseSeat(now);
        }
        return new EnrollmentCommandResult(enrollment, Outcome.SUCCESS, now);
    }

    private EnrollmentCommandResult existingEnrollment(
            Course course,
            Enrollment enrollment,
            Instant now
    ) {
        if (enrollment.status() == EnrollmentStatus.PENDING && enrollment.expire(now)) {
            course.releaseSeat(now);
            return new EnrollmentCommandResult(enrollment, Outcome.EXPIRED, now);
        }
        if (enrollment.status() == EnrollmentStatus.CANCELLED) {
            if (enrollment.cancellationReason() == CancellationReason.PAYMENT_TIMEOUT) {
                return new EnrollmentCommandResult(enrollment, Outcome.EXPIRED, now);
            }
            throw new ServiceException(
                    ErrorCode.RE_ENROLLMENT_NOT_SUPPORTED,
                    "A user-cancelled enrollment cannot be recreated"
            );
        }
        return new EnrollmentCommandResult(enrollment, Outcome.EXISTING, now);
    }

    private void normalizeExpiredSeats(Course course, Instant now) {
        int limit = Math.min(
                MAX_INLINE_EXPIRATIONS,
                properties.getExpiration().getBatchSize()
        );
        List<Enrollment> expired = enrollmentRepository.findExpiredByCourseForUpdate(
                course.id(),
                now,
                limit
        );
        for (Enrollment enrollment : expired) {
            if (enrollment.expire(now)) {
                course.releaseSeat(now);
            }
        }
    }

    private Course lockedCourse(long courseId) {
        return courseRepository.findByIdForUpdate(courseId)
                .orElseThrow(() -> new ServiceException(
                        ErrorCode.CLASS_NOT_FOUND,
                        "The class does not exist"
                ));
    }

    private Enrollment lockedOwnedEnrollment(long courseId, long enrollmentId, long userId) {
        Enrollment enrollment = enrollmentRepository
                .findByCourseAndIdForUpdate(courseId, enrollmentId)
                .orElseThrow(this::enrollmentNotFound);
        if (enrollment.userId() != userId) {
            throw enrollmentNotFound();
        }
        return enrollment;
    }

    private ServiceException enrollmentNotFound() {
        return new ServiceException(
                ErrorCode.ENROLLMENT_NOT_FOUND,
                "The enrollment does not exist in the current user scope"
        );
    }
}
