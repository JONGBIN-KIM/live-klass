package io.liveklass.enrollment.course.persistence;

import io.liveklass.enrollment.common.pagination.CursorPoint;
import io.liveklass.enrollment.course.application.port.CourseRepository;
import io.liveklass.enrollment.course.domain.Course;
import io.liveklass.enrollment.course.domain.CourseStatus;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Repository;

@Repository
public class JpaCourseRepositoryAdapter implements CourseRepository {

    private final CourseJpaRepository repository;

    public JpaCourseRepositoryAdapter(CourseJpaRepository repository) {
        this.repository = repository;
    }

    @Override
    public Course saveAndFlush(Course course) {
        return repository.saveAndFlush(course);
    }

    @Override
    public Optional<Course> findById(long courseId) {
        return repository.findById(courseId);
    }

    @Override
    public Optional<Course> findByIdForUpdate(long courseId) {
        return repository.findByIdForUpdate(courseId);
    }

    @Override
    public List<Course> findPublic(CourseStatus status, CursorPoint cursor, int limit) {
        PageRequest page = PageRequest.of(0, limit);
        if (cursor == null) {
            return repository.findByStatusOrderByCreatedAtDescIdDesc(status, page);
        }
        return repository.findPublicAfter(status, cursor.createdAt(), cursor.id(), page);
    }

    @Override
    public List<Course> findDraftsByCreator(long creatorId, CursorPoint cursor, int limit) {
        PageRequest page = PageRequest.of(0, limit);
        if (cursor == null) {
            return repository.findByCreatorIdAndStatusOrderByCreatedAtDescIdDesc(
                    creatorId,
                    CourseStatus.DRAFT,
                    page
            );
        }
        return repository.findDraftsAfter(creatorId, cursor.createdAt(), cursor.id(), page);
    }

    @Override
    public List<Course> findByCreator(long creatorId, CursorPoint cursor, int limit) {
        PageRequest page = PageRequest.of(0, limit);
        if (cursor == null) {
            return repository.findByCreatorIdOrderByCreatedAtDescIdDesc(creatorId, page);
        }
        return repository.findOwnedAfter(creatorId, cursor.createdAt(), cursor.id(), page);
    }
}
