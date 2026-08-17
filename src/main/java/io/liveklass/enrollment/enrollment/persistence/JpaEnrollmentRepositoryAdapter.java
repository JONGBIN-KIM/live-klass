package io.liveklass.enrollment.enrollment.persistence;

import io.liveklass.enrollment.common.pagination.CursorPoint;
import io.liveklass.enrollment.enrollment.application.port.EnrollmentRepository;
import io.liveklass.enrollment.enrollment.domain.Enrollment;
import io.liveklass.enrollment.enrollment.domain.EnrollmentStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Repository;

@Repository
public class JpaEnrollmentRepositoryAdapter implements EnrollmentRepository {

    private final EnrollmentJpaRepository repository;

    public JpaEnrollmentRepositoryAdapter(EnrollmentJpaRepository repository) {
        this.repository = repository;
    }

    @Override
    public Enrollment saveAndFlush(Enrollment enrollment) {
        return repository.saveAndFlush(enrollment);
    }

    @Override
    public Optional<Enrollment> findByCourseAndUserForUpdate(long courseId, long userId) {
        return repository.findByCourseAndUserForUpdate(courseId, userId);
    }

    @Override
    public Optional<Enrollment> findByCourseAndIdForUpdate(long courseId, long enrollmentId) {
        return repository.findByCourseAndIdForUpdate(courseId, enrollmentId);
    }

    @Override
    public List<Enrollment> findExpiredByCourseForUpdate(long courseId, Instant now, int limit) {
        return repository.findExpiredByCourseForUpdate(
                courseId,
                now,
                PageRequest.of(0, limit)
        );
    }

    @Override
    public Optional<Enrollment> findByIdAndUser(long enrollmentId, long userId) {
        return repository.findByIdAndUserId(enrollmentId, userId);
    }

    @Override
    public List<Enrollment> findByUser(
            long userId,
            EnrollmentStatus status,
            CursorPoint cursor,
            int limit
    ) {
        PageRequest page = PageRequest.of(0, limit);
        if (cursor == null && status == null) {
            return repository.findByUserIdOrderByCreatedAtDescIdDesc(userId, page);
        }
        if (cursor == null) {
            return repository.findByUserIdAndStatusOrderByCreatedAtDescIdDesc(userId, status, page);
        }
        if (status == null) {
            return repository.findUserAfter(userId, cursor.createdAt(), cursor.id(), page);
        }
        return repository.findUserByStatusAfter(
                userId,
                status,
                cursor.createdAt(),
                cursor.id(),
                page
        );
    }

    @Override
    public List<Enrollment> findByCourse(
            long courseId,
            EnrollmentStatus status,
            CursorPoint cursor,
            int limit
    ) {
        PageRequest page = PageRequest.of(0, limit);
        if (cursor == null && status == null) {
            return repository.findByCourseIdOrderByCreatedAtDescIdDesc(courseId, page);
        }
        if (cursor == null) {
            return repository.findByCourseIdAndStatusOrderByCreatedAtDescIdDesc(
                    courseId,
                    status,
                    page
            );
        }
        if (status == null) {
            return repository.findCourseAfter(courseId, cursor.createdAt(), cursor.id(), page);
        }
        return repository.findCourseByStatusAfter(
                courseId,
                status,
                cursor.createdAt(),
                cursor.id(),
                page
        );
    }
}
