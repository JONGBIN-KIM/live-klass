package io.liveklass.enrollment.enrollment.application.port;

import io.liveklass.enrollment.common.pagination.CursorPoint;
import io.liveklass.enrollment.enrollment.domain.Enrollment;
import io.liveklass.enrollment.enrollment.domain.EnrollmentStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface EnrollmentRepository {

    Enrollment saveAndFlush(Enrollment enrollment);

    Optional<Enrollment> findByCourseAndUserForUpdate(long courseId, long userId);

    Optional<Enrollment> findByCourseAndIdForUpdate(long courseId, long enrollmentId);

    List<Enrollment> findExpiredByCourseForUpdate(long courseId, Instant now, int limit);

    Optional<Enrollment> findByIdAndUser(long enrollmentId, long userId);

    List<Enrollment> findByUser(
            long userId,
            EnrollmentStatus status,
            CursorPoint cursor,
            int limit
    );

    List<Enrollment> findByCourse(
            long courseId,
            EnrollmentStatus status,
            CursorPoint cursor,
            int limit
    );
}
