package io.liveklass.enrollment.course.application.port;

import io.liveklass.enrollment.common.pagination.CursorPoint;
import io.liveklass.enrollment.course.domain.Course;
import io.liveklass.enrollment.course.domain.CourseStatus;
import java.util.List;
import java.util.Optional;

public interface CourseRepository {

    Course saveAndFlush(Course course);

    Optional<Course> findById(long courseId);

    Optional<Course> findByIdForUpdate(long courseId);

    List<Course> findPublic(CourseStatus status, CursorPoint cursor, int limit);

    List<Course> findDraftsByCreator(long creatorId, CursorPoint cursor, int limit);

    List<Course> findByCreator(long creatorId, CursorPoint cursor, int limit);
}
