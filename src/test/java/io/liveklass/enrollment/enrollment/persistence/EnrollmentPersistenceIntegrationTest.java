package io.liveklass.enrollment.enrollment.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.liveklass.enrollment.course.application.CourseCommandService;
import io.liveklass.enrollment.course.domain.Course;
import io.liveklass.enrollment.course.domain.Money;
import io.liveklass.enrollment.enrollment.application.EnrollmentCommandService;
import io.liveklass.enrollment.support.ControlledTimeIntegrationTest;
import io.liveklass.enrollment.support.ControlledTimeIntegrationTest.MutableTimeProvider;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

class EnrollmentPersistenceIntegrationTest extends ControlledTimeIntegrationTest {

    @Autowired
    private CourseCommandService courseCommandService;

    @Autowired
    private EnrollmentCommandService enrollmentCommandService;

    @Autowired
    private MutableTimeProvider timeProvider;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private MockMvc mockMvc;

    @Test
    void lockTimeoutReturnsRetryable503WithoutPartialState() throws Exception {
        Course course = openCourse(1);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> holder = executor.submit(() -> transactionTemplate.executeWithoutResult(status -> {
            jdbcTemplate.queryForObject(
                    "SELECT id FROM course WHERE id = ? FOR UPDATE",
                    Long.class,
                    course.id()
            );
            locked.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Lock holder release timed out");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Lock holder interrupted", exception);
            }
        }));

        try {
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            for (int attempt = 0; attempt < 3; attempt++) {
                mockMvc.perform(post("/api/v1/classes/{classId}/enrollments", course.id())
                                .header("X-User-Id", 410_002L + attempt))
                        .andExpect(status().isServiceUnavailable())
                        .andExpect(header().string("Retry-After", "1"))
                        .andExpect(jsonPath("$.code").value("CONCURRENCY_RETRY_REQUIRED"));
            }
        } finally {
            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }

        mockMvc.perform(post("/api/v1/classes/{classId}/enrollments", course.id())
                        .header("X-User-Id", 410_010L))
                .andExpect(status().isCreated());

        Integer occupied = jdbcTemplate.queryForObject(
                "SELECT occupied_count FROM course WHERE id = ?",
                Integer.class,
                course.id()
        );
        Integer enrollmentCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM enrollment WHERE course_id = ?",
                Integer.class,
                course.id()
        );
        assertThat(occupied).isOne();
        assertThat(enrollmentCount).isOne();
    }

    @Test
    void rollsBackCounterWhenEnrollmentInsertFails() {
        Course course = openCourse(2);
        long userId = 420_002L;
        enrollmentCommandService.enroll(course.id(), userId);

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            jdbcTemplate.queryForObject(
                    "SELECT id FROM course WHERE id = ? FOR UPDATE",
                    Long.class,
                    course.id()
            );
            jdbcTemplate.update(
                    "UPDATE course SET occupied_count = occupied_count + 1 WHERE id = ?",
                    course.id()
            );
            jdbcTemplate.update("""
                    INSERT INTO enrollment (
                        course_id,
                        user_id,
                        status,
                        cancellation_reason,
                        hold_expires_at,
                        confirmed_at,
                        cancelled_at,
                        created_at,
                        updated_at,
                        version
                    ) VALUES (?, ?, 'PENDING', NULL, DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 10 MINUTE),
                              NULL, NULL, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)
                    """, course.id(), userId);
        })).isInstanceOf(DataAccessException.class);

        Integer occupied = jdbcTemplate.queryForObject(
                "SELECT occupied_count FROM course WHERE id = ?",
                Integer.class,
                course.id()
        );
        Integer enrollmentCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM enrollment WHERE course_id = ?",
                Integer.class,
                course.id()
        );
        assertThat(occupied).isOne();
        assertThat(enrollmentCount).isOne();
    }

    private Course openCourse(int capacity) {
        timeProvider.set(Instant.now());
        long creatorId = 410_001L;
        Instant now = timeProvider.now();
        Course course = courseCommandService.create(
                creatorId,
                "course-" + UUID.randomUUID(),
                new CourseCommandService.CreateCommand(
                        "Lock timeout class",
                        "A transaction rollback verification",
                        Money.of("10.00", "USD"),
                        capacity,
                        now.plusSeconds(3600),
                        now.plusSeconds(7200)
                )
        ).course();
        return courseCommandService.open(course.id(), creatorId);
    }
}
