package io.liveklass.enrollment.enrollment.application;

import io.liveklass.enrollment.common.error.ErrorCode;
import io.liveklass.enrollment.common.error.ServiceException;
import io.liveklass.enrollment.common.pagination.CursorCodec;
import io.liveklass.enrollment.common.pagination.CursorPoint;
import io.liveklass.enrollment.common.time.TransactionTimeProvider;
import io.liveklass.enrollment.course.application.port.CourseRepository;
import io.liveklass.enrollment.course.domain.Course;
import io.liveklass.enrollment.enrollment.application.port.EnrollmentRepository;
import io.liveklass.enrollment.enrollment.domain.Enrollment;
import io.liveklass.enrollment.enrollment.domain.EnrollmentStatus;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EnrollmentQueryService {

    private final EnrollmentRepository enrollmentRepository;
    private final CourseRepository courseRepository;
    private final CursorCodec cursorCodec;
    private final TransactionTimeProvider timeProvider;

    public EnrollmentQueryService(
            EnrollmentRepository enrollmentRepository,
            CourseRepository courseRepository,
            CursorCodec cursorCodec,
            TransactionTimeProvider timeProvider
    ) {
        this.enrollmentRepository = enrollmentRepository;
        this.courseRepository = courseRepository;
        this.cursorCodec = cursorCodec;
        this.timeProvider = timeProvider;
    }

    @Transactional(readOnly = true)
    public ObservedEnrollment get(long enrollmentId, long userId) {
        Enrollment enrollment = enrollmentRepository.findByIdAndUser(enrollmentId, userId)
                .orElseThrow(this::notFound);
        return new ObservedEnrollment(enrollment, timeProvider.now());
    }

    @Transactional(readOnly = true)
    public ObservedSlice list(
            long userId,
            EnrollmentStatus status,
            String encodedCursor,
            int size
    ) {
        CursorPoint cursor = cursorCodec.decode(encodedCursor);
        List<Enrollment> fetched = enrollmentRepository.findByUser(
                userId,
                status,
                cursor,
                size + 1
        );
        return slice(fetched, size);
    }

    @Transactional(readOnly = true)
    public ObservedSlice listForCreator(
            long courseId,
            long creatorId,
            EnrollmentStatus status,
            String encodedCursor,
            int size
    ) {
        Course course = courseRepository.findById(courseId)
                .orElseThrow(() -> new ServiceException(
                        ErrorCode.CLASS_NOT_FOUND,
                        "The class does not exist"
                ));
        if (!course.isOwnedBy(creatorId)) {
            throw new ServiceException(
                    ErrorCode.NOT_CLASS_OWNER,
                    "Only the class creator can list its enrollments"
            );
        }

        CursorPoint cursor = cursorCodec.decode(encodedCursor);
        List<Enrollment> fetched = enrollmentRepository.findByCourse(
                courseId,
                status,
                cursor,
                size + 1
        );
        return slice(fetched, size);
    }

    private ObservedSlice slice(List<Enrollment> fetched, int size) {
        boolean hasNext = fetched.size() > size;
        List<Enrollment> items = hasNext
                ? new ArrayList<>(fetched.subList(0, size))
                : new ArrayList<>(fetched);
        String nextCursor = hasNext
                ? cursorCodec.encode(new CursorPoint(
                        items.getLast().createdAt(),
                        items.getLast().id()
                ))
                : null;
        return new ObservedSlice(items, nextCursor, timeProvider.now());
    }

    private ServiceException notFound() {
        return new ServiceException(
                ErrorCode.ENROLLMENT_NOT_FOUND,
                "The enrollment does not exist in the current user scope"
        );
    }

    public record ObservedEnrollment(Enrollment enrollment, Instant observedAt) {
    }

    public record ObservedSlice(
            List<Enrollment> items,
            String nextCursor,
            Instant observedAt
    ) {

        public ObservedSlice {
            items = List.copyOf(items);
        }

        public boolean hasNext() {
            return nextCursor != null;
        }
    }
}
