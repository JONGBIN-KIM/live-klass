package io.liveklass.enrollment.course.application.port;

import java.time.Instant;

public interface CourseCreationGuard {

    Claim claim(long creatorId, String idempotencyKey, String requestHash, Instant now);

    void complete(long creatorId, String idempotencyKey, long courseId, Instant now);

    record Claim(String requestHash, Long courseId) {
    }
}
