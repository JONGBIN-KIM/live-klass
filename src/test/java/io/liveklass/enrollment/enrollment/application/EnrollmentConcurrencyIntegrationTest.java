package io.liveklass.enrollment.enrollment.application;

import static org.assertj.core.api.Assertions.assertThat;

import io.liveklass.enrollment.common.error.ErrorCode;
import io.liveklass.enrollment.common.error.ServiceException;
import io.liveklass.enrollment.course.application.CourseCommandService;
import io.liveklass.enrollment.course.domain.Course;
import io.liveklass.enrollment.course.domain.Money;
import io.liveklass.enrollment.enrollment.application.EnrollmentCommandResult.Outcome;
import io.liveklass.enrollment.support.ControlledTimeIntegrationTest;
import io.liveklass.enrollment.support.ControlledTimeIntegrationTest.MutableTimeProvider;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

class EnrollmentConcurrencyIntegrationTest extends ControlledTimeIntegrationTest {

    private static final AtomicLong USERS = new AtomicLong(100_000L);

    @Autowired
    private CourseCommandService courseCommandService;

    @Autowired
    private EnrollmentCommandService enrollmentCommandService;

    @Autowired
    private MutableTimeProvider timeProvider;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void resetTime() {
        timeProvider.set(Instant.now().truncatedTo(ChronoUnit.MICROS));
    }

    @Test
    void capacityOneAllowsExactlyOneOfOneHundredUsers() throws Exception {
        Course course = openCourse(1, "10.00");
        long firstUser = USERS.getAndAdd(100);
        List<Attempt> attempts = race(100, index -> () ->
                enrollAttempt(course.id(), firstUser + index));

        assertThat(attempts).filteredOn(Attempt::created).hasSize(1);
        assertThat(attempts).filteredOn(attempt -> attempt.error() == ErrorCode.SOLD_OUT)
                .hasSize(99);
        assertInvariant(course.id(), 1);
    }

    @Test
    void sameUserHundredRetriesCreateOneEnrollment() throws Exception {
        Course course = openCourse(10, "10.00");
        long userId = USERS.incrementAndGet();
        List<Attempt> attempts = race(100, index -> () -> enrollAttempt(course.id(), userId));

        assertThat(attempts).filteredOn(Attempt::created).hasSize(1);
        assertThat(attempts).filteredOn(attempt -> attempt.outcome() == Outcome.EXISTING)
                .hasSize(99);
        Set<Long> enrollmentIds = new HashSet<>();
        attempts.forEach(attempt -> enrollmentIds.add(attempt.enrollmentId()));
        assertThat(enrollmentIds).hasSize(1);
        assertInvariant(course.id(), 1);
    }

    @Test
    void capacityTenNeverOversells() throws Exception {
        Course course = openCourse(10, "10.00");
        long firstUser = USERS.getAndAdd(40);
        List<Attempt> attempts = race(40, index -> () ->
                enrollAttempt(course.id(), firstUser + index));

        assertThat(attempts).filteredOn(Attempt::created).hasSize(10);
        assertThat(attempts).filteredOn(attempt -> attempt.error() == ErrorCode.SOLD_OUT)
                .hasSize(30);
        assertInvariant(course.id(), 10);
    }

    @Test
    void concurrentClassCreationUsesOneDurableIdempotencyRecord() throws Exception {
        long creatorId = USERS.incrementAndGet();
        String key = "course-" + UUID.randomUUID();
        Instant now = timeProvider.now();
        CourseCommandService.CreateCommand command = new CourseCommandService.CreateCommand(
                "Concurrent idempotency",
                "Every retry must resolve to the same Course",
                Money.of("10.00", "USD"),
                1,
                now.plusSeconds(3600),
                now.plusSeconds(7200)
        );

        List<CourseCommandService.CreateResult> results = raceCallables(
                java.util.stream.IntStream.range(0, 20)
                        .mapToObj(index -> (Callable<CourseCommandService.CreateResult>) () ->
                                courseCommandService.create(creatorId, key, command))
                        .toList()
        );

        assertThat(results).filteredOn(CourseCommandService.CreateResult::created).hasSize(1);
        assertThat(results).extracting(result -> result.course().id())
                .containsOnly(results.getFirst().course().id());
        Integer guardCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM course_creation_request
                 WHERE creator_id = ? AND idempotency_key = ?
                """, Integer.class, creatorId, key);
        assertThat(guardCount).isEqualTo(1);
    }

    @Test
    void confirmAndCancelRaceRemainsLinearizable() throws Exception {
        Course course = openCourse(1, "10.00");
        long userId = USERS.incrementAndGet();
        EnrollmentCommandResult created = enrollmentCommandService.enroll(course.id(), userId);

        List<Attempt> attempts = raceCallables(List.of(
                () -> commandAttempt(() -> enrollmentCommandService.confirm(
                        course.id(), created.enrollment().id(), userId)),
                () -> commandAttempt(() -> enrollmentCommandService.cancel(
                        course.id(), created.enrollment().id(), userId))
        ));

        assertThat(attempts).anyMatch(attempt -> attempt.error() == null);
        String state = jdbcTemplate.queryForObject(
                "SELECT CONCAT(status, ':', cancellation_reason) FROM enrollment WHERE id = ?",
                String.class,
                created.enrollment().id()
        );
        assertThat(state).isEqualTo("CANCELLED:USER_REQUEST");
        assertInvariant(course.id(), 0);
    }

    @Test
    void enrollAndCloseRaceMatchesOneOfTheTwoSerialOrders() throws Exception {
        Course course = openCourse(1, "10.00");
        long userId = USERS.incrementAndGet();

        List<Attempt> attempts = raceCallables(List.of(
                () -> enrollAttempt(course.id(), userId),
                () -> commandAttempt(() -> {
                    courseCommandService.close(course.id(), course.creatorId());
                    return null;
                })
        ));

        String status = jdbcTemplate.queryForObject(
                "SELECT status FROM course WHERE id = ?",
                String.class,
                course.id()
        );
        Integer occupied = jdbcTemplate.queryForObject(
                "SELECT occupied_count FROM course WHERE id = ?",
                Integer.class,
                course.id()
        );
        assertThat(status).isEqualTo("CLOSED");
        assertThat(occupied).isIn(0, 1);
        assertThat(attempts).anyMatch(attempt -> attempt.error() == null);
        assertInvariant(course.id(), occupied);
    }

    private Attempt enrollAttempt(long courseId, long userId) {
        return commandAttempt(() -> enrollmentCommandService.enroll(courseId, userId));
    }

    private Attempt commandAttempt(Callable<EnrollmentCommandResult> command) {
        try {
            EnrollmentCommandResult result = command.call();
            if (result == null) {
                return new Attempt(null, null, null);
            }
            return new Attempt(result.outcome(), result.enrollment().id(), null);
        } catch (ServiceException exception) {
            return new Attempt(null, null, exception.code());
        } catch (Exception exception) {
            throw new RuntimeException(exception);
        }
    }

    private Course openCourse(int capacity, String amount) {
        long creatorId = USERS.incrementAndGet();
        Instant now = timeProvider.now();
        Course course = courseCommandService.create(
                creatorId,
                "course-" + UUID.randomUUID(),
                new CourseCommandService.CreateCommand(
                        "Concurrent class " + UUID.randomUUID(),
                        "A MySQL row-lock integration test",
                        Money.of(amount, "USD"),
                        capacity,
                        now.plusSeconds(3600),
                        now.plusSeconds(7200)
                )
        ).course();
        return courseCommandService.open(course.id(), creatorId);
    }

    private void assertInvariant(long courseId, int expectedOccupied) {
        Integer stored = jdbcTemplate.queryForObject(
                "SELECT occupied_count FROM course WHERE id = ?",
                Integer.class,
                courseId
        );
        Integer active = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM enrollment
                 WHERE course_id = ? AND status IN ('PENDING', 'CONFIRMED')
                """, Integer.class, courseId);
        assertThat(stored).isEqualTo(expectedOccupied);
        assertThat(active).isEqualTo(expectedOccupied);
    }

    private List<Attempt> race(int count, TaskFactory factory) throws Exception {
        List<Callable<Attempt>> tasks = java.util.stream.IntStream.range(0, count)
                .mapToObj(index -> factory.create(index))
                .toList();
        return raceCallables(tasks);
    }

    private <T> List<T> raceCallables(List<Callable<T>> tasks) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch ready = new CountDownLatch(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Concurrency start gate timed out");
                    }
                    return task.call();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @FunctionalInterface
    private interface TaskFactory {
        Callable<Attempt> create(int index);
    }

    private record Attempt(Outcome outcome, Long enrollmentId, ErrorCode error) {

        boolean created() {
            return outcome == Outcome.CREATED;
        }
    }
}
