package io.liveklass.enrollment.course.persistence;

import io.liveklass.enrollment.course.application.port.CourseCreationGuard;
import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Transactional(propagation = Propagation.MANDATORY)
public class JdbcCourseCreationGuard implements CourseCreationGuard {

    private final JdbcTemplate jdbcTemplate;

    public JdbcCourseCreationGuard(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public Claim claim(long creatorId, String idempotencyKey, String requestHash, Instant now) {
        jdbcTemplate.update("""
                INSERT INTO course_creation_request (
                    creator_id, idempotency_key, request_hash, course_id, created_at, updated_at
                ) VALUES (?, ?, ?, NULL, ?, ?)
                ON DUPLICATE KEY UPDATE updated_at = updated_at
                """,
                creatorId,
                idempotencyKey,
                requestHash,
                Timestamp.from(now),
                Timestamp.from(now)
        );

        return jdbcTemplate.queryForObject("""
                SELECT request_hash, course_id
                  FROM course_creation_request
                 WHERE creator_id = ? AND idempotency_key = ?
                   FOR UPDATE
                """,
                (resultSet, rowNumber) -> new Claim(
                        resultSet.getString("request_hash"),
                        resultSet.getObject("course_id", Long.class)
                ),
                creatorId,
                idempotencyKey
        );
    }

    @Override
    public void complete(long creatorId, String idempotencyKey, long courseId, Instant now) {
        int updated = jdbcTemplate.update("""
                UPDATE course_creation_request
                   SET course_id = ?, updated_at = ?
                 WHERE creator_id = ?
                   AND idempotency_key = ?
                   AND course_id IS NULL
                """,
                courseId,
                Timestamp.from(now),
                creatorId,
                idempotencyKey
        );
        if (updated != 1) {
            throw new IllegalStateException("Course creation guard could not be completed");
        }
    }
}
