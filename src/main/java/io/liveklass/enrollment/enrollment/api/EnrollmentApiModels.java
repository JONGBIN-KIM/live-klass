package io.liveklass.enrollment.enrollment.api;

import io.liveklass.enrollment.enrollment.domain.CancellationReason;
import io.liveklass.enrollment.enrollment.domain.Enrollment;
import io.liveklass.enrollment.enrollment.domain.EnrollmentStatus;
import java.time.Instant;
import java.util.List;

public final class EnrollmentApiModels {

    private EnrollmentApiModels() {
    }

    public record EnrollmentResponse(
            long id,
            long classId,
            long userId,
            EnrollmentStatus status,
            CancellationReason cancellationReason,
            Instant holdExpiresAt,
            boolean holdExpired,
            Instant confirmedAt,
            Instant cancelledAt,
            Instant createdAt,
            Instant updatedAt
    ) {

        public static EnrollmentResponse from(Enrollment enrollment, Instant observedAt) {
            return new EnrollmentResponse(
                    enrollment.id(),
                    enrollment.courseId(),
                    enrollment.userId(),
                    enrollment.status(),
                    enrollment.cancellationReason(),
                    enrollment.holdExpiresAt(),
                    enrollment.isPastDeadline(observedAt),
                    enrollment.confirmedAt(),
                    enrollment.cancelledAt(),
                    enrollment.createdAt(),
                    enrollment.updatedAt()
            );
        }
    }

    public record EnrollmentListResponse(
            List<EnrollmentResponse> items,
            String nextCursor,
            boolean hasNext
    ) {
    }
}
