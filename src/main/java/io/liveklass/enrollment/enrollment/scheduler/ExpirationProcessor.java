package io.liveklass.enrollment.enrollment.scheduler;

import io.liveklass.enrollment.common.time.TransactionTimeProvider;
import io.liveklass.enrollment.course.application.port.CourseRepository;
import io.liveklass.enrollment.course.domain.Course;
import io.liveklass.enrollment.enrollment.application.port.EnrollmentRepository;
import io.liveklass.enrollment.enrollment.application.port.ExpirationWorkRepository;
import io.liveklass.enrollment.enrollment.application.port.ExpirationWorkRepository.ExpirationCandidate;
import io.liveklass.enrollment.enrollment.domain.Enrollment;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ExpirationProcessor {

    private final CourseRepository courseRepository;
    private final EnrollmentRepository enrollmentRepository;
    private final ExpirationWorkRepository workRepository;
    private final TransactionTimeProvider timeProvider;

    public ExpirationProcessor(
            CourseRepository courseRepository,
            EnrollmentRepository enrollmentRepository,
            ExpirationWorkRepository workRepository,
            TransactionTimeProvider timeProvider
    ) {
        this.courseRepository = courseRepository;
        this.enrollmentRepository = enrollmentRepository;
        this.workRepository = workRepository;
        this.timeProvider = timeProvider;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ProcessResult process(ExpirationCandidate candidate) {
        if (!workRepository.lockClaimForProcessing(candidate)) {
            return ProcessResult.LOST_CLAIM;
        }
        Course course = courseRepository.findByIdForUpdate(candidate.courseId()).orElse(null);
        if (course == null) {
            acknowledgeOwnedClaim(candidate);
            return ProcessResult.NO_CHANGE;
        }
        Enrollment enrollment = enrollmentRepository.findByCourseAndIdForUpdate(
                candidate.courseId(),
                candidate.enrollmentId()
        ).orElse(null);
        if (enrollment == null) {
            acknowledgeOwnedClaim(candidate);
            return ProcessResult.NO_CHANGE;
        }
        Instant now = timeProvider.now();
        ProcessResult result = ProcessResult.NO_CHANGE;
        if (enrollment.expire(now)) {
            course.releaseSeat(now);
            result = ProcessResult.EXPIRED;
        }
        acknowledgeOwnedClaim(candidate);
        return result;
    }

    private void acknowledgeOwnedClaim(ExpirationCandidate candidate) {
        if (!workRepository.acknowledge(candidate)) {
            throw new IllegalStateException("The locked expiration claim could not be acknowledged");
        }
    }

    public enum ProcessResult {
        EXPIRED,
        NO_CHANGE,
        LOST_CLAIM
    }
}
