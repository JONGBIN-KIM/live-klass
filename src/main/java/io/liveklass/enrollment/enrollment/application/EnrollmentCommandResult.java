package io.liveklass.enrollment.enrollment.application;

import io.liveklass.enrollment.enrollment.domain.Enrollment;
import java.time.Instant;

public record EnrollmentCommandResult(
        Enrollment enrollment,
        Outcome outcome,
        Instant observedAt
) {

    public enum Outcome {
        CREATED,
        EXISTING,
        SUCCESS,
        EXPIRED
    }
}
