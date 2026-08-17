package io.liveklass.enrollment.course.application;

import io.liveklass.enrollment.common.error.ErrorCode;
import io.liveklass.enrollment.common.error.ServiceException;
import io.liveklass.enrollment.common.pagination.CursorCodec;
import io.liveklass.enrollment.common.pagination.CursorPoint;
import io.liveklass.enrollment.common.pagination.CursorSlice;
import io.liveklass.enrollment.course.application.port.CourseRepository;
import io.liveklass.enrollment.course.domain.Course;
import io.liveklass.enrollment.course.domain.CourseStatus;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CourseQueryService {

    private final CourseRepository courseRepository;
    private final CursorCodec cursorCodec;

    public CourseQueryService(CourseRepository courseRepository, CursorCodec cursorCodec) {
        this.courseRepository = courseRepository;
        this.cursorCodec = cursorCodec;
    }

    @Transactional(readOnly = true)
    public Course getVisible(long courseId, Long viewerId) {
        Course course = courseRepository.findById(courseId)
                .orElseThrow(this::notFound);
        if (course.status() == CourseStatus.DRAFT
                && (viewerId == null || !course.isOwnedBy(viewerId))) {
            throw notFound();
        }
        return course;
    }

    @Transactional(readOnly = true)
    public Course getOwned(long courseId, long ownerId) {
        Course course = courseRepository.findById(courseId)
                .orElseThrow(this::notFound);
        if (!course.isOwnedBy(ownerId)) {
            throw new ServiceException(
                    ErrorCode.NOT_CLASS_OWNER,
                    "Only the class creator can manage its waiting room"
            );
        }
        return course;
    }

    @Transactional(readOnly = true)
    public CursorSlice<Course> listOwned(long ownerId, String encodedCursor, int size) {
        CursorPoint cursor = cursorCodec.decode(encodedCursor);
        return slice(courseRepository.findByCreator(ownerId, cursor, size + 1), size);
    }

    @Transactional(readOnly = true)
    public CursorSlice<Course> list(
            CourseStatus requestedStatus,
            Long viewerId,
            String encodedCursor,
            int size
    ) {
        CourseStatus status = requestedStatus == null ? CourseStatus.OPEN : requestedStatus;
        CursorPoint cursor = cursorCodec.decode(encodedCursor);
        List<Course> fetched;
        if (status == CourseStatus.DRAFT) {
            if (viewerId == null) {
                throw new ServiceException(
                        ErrorCode.AUTHENTICATION_REQUIRED,
                        "Authentication is required to list draft classes"
                );
            }
            fetched = courseRepository.findDraftsByCreator(viewerId, cursor, size + 1);
        } else {
            fetched = courseRepository.findPublic(status, cursor, size + 1);
        }
        return slice(fetched, size);
    }

    private CursorSlice<Course> slice(List<Course> fetched, int size) {
        boolean hasNext = fetched.size() > size;
        List<Course> items = hasNext
                ? new ArrayList<>(fetched.subList(0, size))
                : new ArrayList<>(fetched);
        String nextCursor = hasNext
                ? cursorCodec.encode(new CursorPoint(
                        items.getLast().createdAt(),
                        items.getLast().id()
                ))
                : null;
        return new CursorSlice<>(items, nextCursor);
    }

    private ServiceException notFound() {
        return new ServiceException(ErrorCode.CLASS_NOT_FOUND, "The class does not exist");
    }
}
