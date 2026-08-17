package io.liveklass.enrollment.enrollment.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.liveklass.enrollment.course.application.CourseCommandService;
import io.liveklass.enrollment.course.domain.Course;
import io.liveklass.enrollment.course.domain.Money;
import io.liveklass.enrollment.enrollment.application.EnrollmentCommandResult;
import io.liveklass.enrollment.enrollment.application.EnrollmentCommandService;
import io.liveklass.enrollment.enrollment.application.port.ExpirationWorkRepository;
import io.liveklass.enrollment.enrollment.application.port.ExpirationWorkRepository.ExpirationCandidate;
import io.liveklass.enrollment.enrollment.scheduler.ExpirationProcessor.ProcessResult;
import io.liveklass.enrollment.support.ControlledTimeIntegrationTest;
import io.liveklass.enrollment.support.ControlledTimeIntegrationTest.MutableTimeProvider;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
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
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

class ExpirationSchedulerIntegrationTest extends ControlledTimeIntegrationTest {

    private static final AtomicLong USERS = new AtomicLong(300_000L);

    @Autowired
    private CourseCommandService courseCommandService;

    @Autowired
    private EnrollmentCommandService enrollmentCommandService;

    @Autowired
    private ExpirationWorkRepository workRepository;

    @Autowired
    private ExpirationProcessor processor;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private MutableTimeProvider timeProvider;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void resetTime() {
        timeProvider.set(Instant.now().truncatedTo(ChronoUnit.MICROS));
        resetDiscoveryCursor();
        resetClaimSource();
    }

    @Test
    void enrollmentPathReclaimsAnExpiredSeatWithoutSchedulerHelp() {
        Course course = openCourse(1);
        long firstUser = USERS.incrementAndGet();
        long secondUser = USERS.incrementAndGet();
        EnrollmentCommandResult first = enrollmentCommandService.enroll(course.id(), firstUser);

        timeProvider.advance(Duration.ofMinutes(10));
        EnrollmentCommandResult second = enrollmentCommandService.enroll(course.id(), secondUser);

        assertThat(second.outcome()).isEqualTo(EnrollmentCommandResult.Outcome.CREATED);
        String firstState = jdbcTemplate.queryForObject(
                "SELECT CONCAT(status, ':', cancellation_reason) FROM enrollment WHERE id = ?",
                String.class,
                first.enrollment().id()
        );
        assertThat(firstState).isEqualTo("CANCELLED:PAYMENT_TIMEOUT");
        assertInvariant(course.id(), 1);
    }

    @Test
    void confirmAndExpirationProcessorRaceReleasesTheSeatExactlyOnce() throws Exception {
        timeProvider.set(Instant.now()
                .minus(Duration.ofHours(1))
                .truncatedTo(ChronoUnit.MICROS));
        Course course = openCourse(1);
        long userId = USERS.incrementAndGet();
        EnrollmentCommandResult enrollment = enrollmentCommandService.enroll(course.id(), userId);
        timeProvider.advance(Duration.ofMinutes(11));
        ExpirationCandidate candidate = claimOne().getFirst();

        EnrollmentCommandResult confirmed = raceWithProcessor(
                candidate,
                () -> enrollmentCommandService.confirm(
                        course.id(),
                        enrollment.enrollment().id(),
                        userId
                )
        );

        assertThat(confirmed.outcome()).isEqualTo(EnrollmentCommandResult.Outcome.EXPIRED);
        assertTimedOut(enrollment.enrollment().id());
        assertInvariant(course.id(), 0);
    }

    @Test
    void cancelAndExpirationProcessorRaceKeepsTheTimeoutReasonAndReleasesOnce()
            throws Exception {
        timeProvider.set(Instant.now()
                .minus(Duration.ofHours(1))
                .truncatedTo(ChronoUnit.MICROS));
        Course course = openCourse(1);
        long userId = USERS.incrementAndGet();
        EnrollmentCommandResult enrollment = enrollmentCommandService.enroll(course.id(), userId);
        timeProvider.advance(Duration.ofMinutes(11));
        ExpirationCandidate candidate = claimOne().getFirst();

        EnrollmentCommandResult cancelled = raceWithProcessor(
                candidate,
                () -> enrollmentCommandService.cancel(
                        course.id(),
                        enrollment.enrollment().id(),
                        userId
                )
        );

        assertThat(cancelled.outcome()).isEqualTo(EnrollmentCommandResult.Outcome.SUCCESS);
        assertTimedOut(enrollment.enrollment().id());
        assertInvariant(course.id(), 0);
    }

    @Test
    void leaseLetsOtherCandidatesProgressAndRecoversAfterAWorkerCrash() {
        Instant creationTime = Instant.now()
                .minus(Duration.ofHours(1))
                .truncatedTo(ChronoUnit.MICROS);
        timeProvider.set(creationTime);
        Course course = openCourse(2);
        EnrollmentCommandResult first = enrollmentCommandService.enroll(
                course.id(),
                USERS.incrementAndGet()
        );
        EnrollmentCommandResult second = enrollmentCommandService.enroll(
                course.id(),
                USERS.incrementAndGet()
        );
        timeProvider.advance(Duration.ofMinutes(11));

        List<ExpirationCandidate> firstClaim = claimOne();
        List<ExpirationCandidate> secondClaim = claimOne();

        assertThat(firstClaim).singleElement()
                .extracting(ExpirationCandidate::enrollmentId)
                .isEqualTo(first.enrollment().id());
        assertThat(secondClaim).singleElement()
                .extracting(ExpirationCandidate::enrollmentId)
                .isEqualTo(second.enrollment().id());

        assertThat(processor.process(secondClaim.getFirst())).isEqualTo(ProcessResult.EXPIRED);
        assertThat(claimOne()).isEmpty();

        jdbcTemplate.update("""
                UPDATE expiration_work_claim
                   SET lease_until = created_at,
                       next_attempt_at = created_at
                 WHERE enrollment_id = ?
                """, first.enrollment().id());

        List<ExpirationCandidate> recoveredClaim = claimOne();
        assertThat(recoveredClaim).singleElement()
                .extracting(ExpirationCandidate::enrollmentId)
                .isEqualTo(first.enrollment().id());
        assertThat(recoveredClaim.getFirst().attemptCount()).isEqualTo(2);
        assertThat(processor.process(recoveredClaim.getFirst())).isEqualTo(ProcessResult.EXPIRED);

        assertInvariant(course.id(), 0);
        Integer timedOut = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM enrollment
                 WHERE course_id = ?
                   AND status = 'CANCELLED'
                   AND cancellation_reason = 'PAYMENT_TIMEOUT'
                """, Integer.class, course.id());
        assertThat(timedOut).isEqualTo(2);
    }

    @Test
    void concurrentClaimersDistributeDistinctNewCandidates() throws Exception {
        Instant creationTime = Instant.now()
                .minus(Duration.ofHours(1))
                .truncatedTo(ChronoUnit.MICROS);
        timeProvider.set(creationTime);
        Course course = openCourse(2);
        EnrollmentCommandResult first = enrollmentCommandService.enroll(
                course.id(),
                USERS.incrementAndGet()
        );
        EnrollmentCommandResult second = enrollmentCommandService.enroll(
                course.id(),
                USERS.incrementAndGet()
        );
        timeProvider.advance(Duration.ofMinutes(11));

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        List<ExpirationCandidate> allClaims = new java.util.ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<List<ExpirationCandidate>>> futures = new java.util.ArrayList<>();
            for (int worker = 0; worker < 2; worker++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    List<ExpirationCandidate> result = transactionTemplate.execute(status ->
                            workRepository.claimNextBatch(1, Duration.ofSeconds(30))
                    );
                    return result == null ? List.of() : result;
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<List<ExpirationCandidate>> future : futures) {
                allClaims.addAll(future.get(10, TimeUnit.SECONDS));
            }
        }

        assertThat(allClaims)
                .hasSize(2)
                .extracting(ExpirationCandidate::enrollmentId)
                .containsExactlyInAnyOrder(
                        first.enrollment().id(),
                        second.enrollment().id()
                );
        for (ExpirationCandidate candidate : allClaims) {
            assertThat(processor.process(candidate)).isEqualTo(ProcessResult.EXPIRED);
        }
        assertInvariant(course.id(), 0);
    }

    @Test
    void locksTheCheckpointBeforeReclaimingAnExpiredLease() throws Exception {
        timeProvider.set(Instant.now()
                .minus(Duration.ofHours(1))
                .truncatedTo(ChronoUnit.MICROS));
        Course course = openCourse(1);
        EnrollmentCommandResult enrollment = enrollmentCommandService.enroll(
                course.id(),
                USERS.incrementAndGet()
        );
        timeProvider.advance(Duration.ofMinutes(11));
        ExpirationCandidate originalClaim = claimOne().getFirst();
        jdbcTemplate.update("""
                UPDATE expiration_work_claim
                   SET lease_until = created_at,
                       next_attempt_at = created_at
                 WHERE enrollment_id = ?
                """, originalClaim.enrollmentId());
        CountDownLatch checkpointLocked = new CountDownLatch(1);
        CountDownLatch releaseCheckpoint = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> lockHolder = executor.submit(() -> transactionTemplate.executeWithoutResult(status -> {
                jdbcTemplate.queryForObject("""
                        SELECT job_name
                          FROM expiration_job_checkpoint
                         WHERE job_name = 'pending-expiration'
                           FOR UPDATE
                        """, String.class);
                checkpointLocked.countDown();
                awaitLatch(releaseCheckpoint, "checkpoint release");
            }));
            assertThat(checkpointLocked.await(5, TimeUnit.SECONDS)).isTrue();

            Future<List<ExpirationCandidate>> blockedClaim = executor.submit(() ->
                    transactionTemplate.execute(status ->
                        workRepository.claimNextBatch(1, Duration.ofSeconds(30))
                    )
            );
            awaitCheckpointLockWait();
            transactionTemplate.executeWithoutResult(status -> jdbcTemplate.queryForObject(
                    """
                    SELECT enrollment_id
                      FROM expiration_work_claim
                     WHERE enrollment_id = ?
                       FOR UPDATE NOWAIT
                    """,
                    Long.class,
                    originalClaim.enrollmentId()
            ));

            releaseCheckpoint.countDown();
            lockHolder.get(5, TimeUnit.SECONDS);
            List<ExpirationCandidate> claimed = blockedClaim.get(5, TimeUnit.SECONDS);
            assertThat(claimed).isNotNull().hasSize(1);
            ExpirationCandidate candidate = claimed.getFirst();
            assertThat(candidate.enrollmentId()).isEqualTo(enrollment.enrollment().id());
            assertThat(candidate.attemptCount()).isEqualTo(2);
            assertThat(processor.process(candidate)).isEqualTo(ProcessResult.EXPIRED);
        } finally {
            releaseCheckpoint.countDown();
        }
        assertInvariant(course.id(), 0);
    }

    @Test
    void newCandidateClaimSkipsALockedCourseBeforeTouchingItsEnrollment() throws Exception {
        timeProvider.set(Instant.now()
                .minus(Duration.ofHours(1))
                .truncatedTo(ChronoUnit.MICROS));
        Course course = openCourse(1);
        EnrollmentCommandResult enrollment = enrollmentCommandService.enroll(
                course.id(),
                USERS.incrementAndGet()
        );
        timeProvider.advance(Duration.ofMinutes(11));
        CountDownLatch courseLocked = new CountDownLatch(1);
        CountDownLatch checkEnrollment = new CountDownLatch(1);
        CountDownLatch enrollmentLocked = new CountDownLatch(1);
        CountDownLatch releaseAggregate = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> commandOrderHolder = executor.submit(() ->
                    transactionTemplate.executeWithoutResult(status -> {
                        jdbcTemplate.queryForObject(
                                "SELECT id FROM course WHERE id = ? FOR UPDATE",
                                Long.class,
                                course.id()
                        );
                        courseLocked.countDown();
                        awaitLatch(checkEnrollment, "enrollment lock check");
                        jdbcTemplate.queryForObject(
                                "SELECT id FROM enrollment WHERE id = ? FOR UPDATE",
                                Long.class,
                                enrollment.enrollment().id()
                        );
                        enrollmentLocked.countDown();
                        awaitLatch(releaseAggregate, "aggregate release");
                    })
            );
            assertThat(courseLocked.await(5, TimeUnit.SECONDS)).isTrue();

            Future<List<ExpirationCandidate>> skippedClaim = executor.submit(() ->
                    transactionTemplate.execute(status ->
                            workRepository.claimNextBatch(1, Duration.ofSeconds(30))
                    )
            );
            List<ExpirationCandidate> skipped = skippedClaim.get(2, TimeUnit.SECONDS);
            assertThat(skipped).isNotNull().isEmpty();
            assertThat(discoveryCursor()).isEqualTo(enrollment.enrollment().id());

            checkEnrollment.countDown();
            assertThat(enrollmentLocked.await(5, TimeUnit.SECONDS)).isTrue();
            releaseAggregate.countDown();
            commandOrderHolder.get(5, TimeUnit.SECONDS);

            ExpirationCandidate candidate = claimOne().getFirst();
            assertThat(candidate.enrollmentId()).isEqualTo(enrollment.enrollment().id());
            assertThat(processor.process(candidate)).isEqualTo(ProcessResult.EXPIRED);
        } finally {
            checkEnrollment.countDown();
            releaseAggregate.countDown();
        }
        assertInvariant(course.id(), 0);
    }

    @Test
    void reclaimDoesNotTouchEnrollmentOrWaitForNewWorkOnALockedCourse() throws Exception {
        timeProvider.set(Instant.now()
                .minus(Duration.ofHours(1))
                .truncatedTo(ChronoUnit.MICROS));
        Course course = openCourse(2);
        EnrollmentCommandResult reclaimedEnrollment = enrollmentCommandService.enroll(
                course.id(),
                USERS.incrementAndGet()
        );
        EnrollmentCommandResult newEnrollment = enrollmentCommandService.enroll(
                course.id(),
                USERS.incrementAndGet()
        );
        timeProvider.advance(Duration.ofMinutes(11));
        ExpirationCandidate firstClaim = claimOne().getFirst();
        assertThat(firstClaim.enrollmentId()).isEqualTo(reclaimedEnrollment.enrollment().id());
        jdbcTemplate.update("""
                UPDATE expiration_work_claim
                   SET lease_until = created_at,
                       next_attempt_at = created_at
                 WHERE enrollment_id = ?
                """, firstClaim.enrollmentId());

        CountDownLatch courseLocked = new CountDownLatch(1);
        CountDownLatch checkEnrollment = new CountDownLatch(1);
        CountDownLatch enrollmentLocked = new CountDownLatch(1);
        CountDownLatch releaseAggregate = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> commandOrderHolder = executor.submit(() ->
                    transactionTemplate.executeWithoutResult(status -> {
                        jdbcTemplate.queryForObject(
                                "SELECT id FROM course WHERE id = ? FOR UPDATE",
                                Long.class,
                                course.id()
                        );
                        courseLocked.countDown();
                        awaitLatch(checkEnrollment, "mixed reclaim enrollment lock check");
                        jdbcTemplate.queryForObject(
                                "SELECT id FROM enrollment WHERE id = ? FOR UPDATE",
                                Long.class,
                                reclaimedEnrollment.enrollment().id()
                        );
                        enrollmentLocked.countDown();
                        awaitLatch(releaseAggregate, "mixed reclaim aggregate release");
                    })
            );
            assertThat(courseLocked.await(5, TimeUnit.SECONDS)).isTrue();

            Future<List<ExpirationCandidate>> mixedClaim = executor.submit(() ->
                    transactionTemplate.execute(status ->
                            workRepository.claimNextBatch(2, Duration.ofSeconds(30))
                    )
            );
            List<ExpirationCandidate> reclaimed = mixedClaim.get(2, TimeUnit.SECONDS);
            assertThat(reclaimed).isNotNull().singleElement()
                    .extracting(ExpirationCandidate::enrollmentId)
                    .isEqualTo(reclaimedEnrollment.enrollment().id());

            checkEnrollment.countDown();
            assertThat(enrollmentLocked.await(5, TimeUnit.SECONDS)).isTrue();
            releaseAggregate.countDown();
            commandOrderHolder.get(5, TimeUnit.SECONDS);

            List<ExpirationCandidate> newlyClaimed = transactionTemplate.execute(status ->
                    workRepository.claimNextBatch(2, Duration.ofSeconds(30))
            );
            assertThat(newlyClaimed).isNotNull().singleElement()
                    .extracting(ExpirationCandidate::enrollmentId)
                    .isEqualTo(newEnrollment.enrollment().id());

            List<ExpirationCandidate> claimed = new java.util.ArrayList<>(reclaimed);
            claimed.addAll(newlyClaimed);
            for (ExpirationCandidate candidate : claimed) {
                assertThat(processor.process(candidate)).isEqualTo(ProcessResult.EXPIRED);
            }
        } finally {
            checkEnrollment.countDown();
            releaseAggregate.countDown();
        }
        assertInvariant(course.id(), 0);
    }

    @Test
    void hotCourseCannotBlockAnotherCourseAcrossBoundedDiscoveryPages() throws Exception {
        timeProvider.set(Instant.now()
                .minus(Duration.ofHours(1))
                .truncatedTo(ChronoUnit.MICROS));
        Course hotCourse = openCourse(2);
        EnrollmentCommandResult firstHotEnrollment = enrollmentCommandService.enroll(
                hotCourse.id(),
                USERS.incrementAndGet()
        );
        EnrollmentCommandResult secondHotEnrollment = enrollmentCommandService.enroll(
                hotCourse.id(),
                USERS.incrementAndGet()
        );
        timeProvider.advance(Duration.ofSeconds(1));
        Course availableCourse = openCourse(1);
        EnrollmentCommandResult availableEnrollment = enrollmentCommandService.enroll(
                availableCourse.id(),
                USERS.incrementAndGet()
        );
        timeProvider.advance(Duration.ofMinutes(11));
        CountDownLatch courseLocked = new CountDownLatch(1);
        CountDownLatch releaseCourse = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> lockHolder = executor.submit(() ->
                    transactionTemplate.executeWithoutResult(status -> {
                        jdbcTemplate.queryForObject(
                                "SELECT id FROM course WHERE id = ? FOR UPDATE",
                                Long.class,
                                hotCourse.id()
                        );
                        courseLocked.countDown();
                        awaitLatch(releaseCourse, "hot Course release");
                    })
            );
            assertThat(courseLocked.await(5, TimeUnit.SECONDS)).isTrue();

            Future<List<ExpirationCandidate>> skippedHotCourse = executor.submit(() ->
                    transactionTemplate.execute(status ->
                            workRepository.claimNextBatch(2, Duration.ofSeconds(30))
                    )
            );
            assertThat(skippedHotCourse.get(2, TimeUnit.SECONDS)).isEmpty();
            assertThat(discoveryCursor()).isEqualTo(secondHotEnrollment.enrollment().id());

            Future<List<ExpirationCandidate>> availableClaim = executor.submit(() ->
                    transactionTemplate.execute(status ->
                            workRepository.claimNextBatch(2, Duration.ofSeconds(30))
                    )
            );
            List<ExpirationCandidate> availableCandidates = availableClaim.get(
                    2,
                    TimeUnit.SECONDS
            );
            assertThat(availableCandidates).isNotNull().hasSize(1);
            ExpirationCandidate available = availableCandidates.getFirst();
            assertThat(available.enrollmentId())
                    .isEqualTo(availableEnrollment.enrollment().id());
            assertThat(processor.process(available)).isEqualTo(ProcessResult.EXPIRED);

            releaseCourse.countDown();
            lockHolder.get(5, TimeUnit.SECONDS);
        } finally {
            releaseCourse.countDown();
        }

        List<ExpirationCandidate> hotCandidates = transactionTemplate.execute(status ->
                workRepository.claimNextBatch(2, Duration.ofSeconds(30))
        );
        assertThat(hotCandidates).isNotNull().hasSize(2);
        assertThat(hotCandidates)
                .extracting(ExpirationCandidate::enrollmentId)
                .containsExactly(
                        firstHotEnrollment.enrollment().id(),
                        secondHotEnrollment.enrollment().id()
                );
        for (ExpirationCandidate hot : hotCandidates) {
            assertThat(processor.process(hot)).isEqualTo(ProcessResult.EXPIRED);
        }
        assertInvariant(hotCourse.id(), 0);
        assertInvariant(availableCourse.id(), 0);
    }

    @Test
    void saturatesMaximumAttemptWithoutPoisoningTheBatch() {
        timeProvider.set(Instant.now()
                .minus(Duration.ofHours(1))
                .truncatedTo(ChronoUnit.MICROS));
        Course course = openCourse(2);
        EnrollmentCommandResult saturatedEnrollment = enrollmentCommandService.enroll(
                course.id(),
                USERS.incrementAndGet()
        );
        EnrollmentCommandResult newEnrollment = enrollmentCommandService.enroll(
                course.id(),
                USERS.incrementAndGet()
        );
        timeProvider.advance(Duration.ofMinutes(11));
        ExpirationCandidate original = claimOne().getFirst();
        assertThat(original.enrollmentId()).isEqualTo(saturatedEnrollment.enrollment().id());
        jdbcTemplate.update("""
                UPDATE expiration_work_claim
                   SET attempt_count = 1000000,
                       lease_until = created_at,
                       next_attempt_at = created_at
                 WHERE enrollment_id = ?
                """, original.enrollmentId());

        List<ExpirationCandidate> claimed = transactionTemplate.execute(status ->
                workRepository.claimNextBatch(2, Duration.ofSeconds(30))
        );

        assertThat(claimed).isNotNull().hasSize(2);
        ExpirationCandidate saturated = claimed.stream()
                .filter(candidate -> candidate.enrollmentId() == saturatedEnrollment.enrollment().id())
                .findFirst()
                .orElseThrow();
        assertThat(saturated.attemptCount()).isEqualTo(1_000_000);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT attempt_count FROM expiration_work_claim WHERE enrollment_id = ?",
                Integer.class,
                saturated.enrollmentId()
        )).isEqualTo(1_000_000);
        assertThat(claimed)
                .extracting(ExpirationCandidate::enrollmentId)
                .containsExactlyInAnyOrder(
                        saturatedEnrollment.enrollment().id(),
                        newEnrollment.enrollment().id()
                );
        for (ExpirationCandidate candidate : claimed) {
            assertThat(processor.process(candidate)).isEqualTo(ProcessResult.EXPIRED);
        }
        assertInvariant(course.id(), 0);
    }

    @Test
    void persistentSourceTurnLetsFreshWorkProgressBehindAFullRetryBatch() {
        timeProvider.set(Instant.now()
                .minus(Duration.ofHours(1))
                .truncatedTo(ChronoUnit.MICROS));
        Course course = openCourse(2);
        EnrollmentCommandResult retryEnrollment = enrollmentCommandService.enroll(
                course.id(),
                USERS.incrementAndGet()
        );
        EnrollmentCommandResult freshEnrollment = enrollmentCommandService.enroll(
                course.id(),
                USERS.incrementAndGet()
        );
        timeProvider.advance(Duration.ofMinutes(11));
        ExpirationCandidate original = claimOne().getFirst();
        assertThat(original.enrollmentId()).isEqualTo(retryEnrollment.enrollment().id());
        jdbcTemplate.update("""
                UPDATE expiration_work_claim
                   SET lease_until = created_at,
                       next_attempt_at = created_at
                 WHERE enrollment_id = ?
                """, original.enrollmentId());
        resetClaimSource();

        ExpirationCandidate retry = claimOne().getFirst();
        assertThat(retry.enrollmentId()).isEqualTo(retryEnrollment.enrollment().id());
        assertThat(claimSource()).isEqualTo("FRESH");

        ExpirationCandidate fresh = claimOne().getFirst();
        assertThat(fresh.enrollmentId()).isEqualTo(freshEnrollment.enrollment().id());
        assertThat(claimSource()).isEqualTo("RETRY");

        for (ExpirationCandidate candidate : List.of(retry, fresh)) {
            assertThat(processor.process(candidate)).isEqualTo(ProcessResult.EXPIRED);
        }
        assertInvariant(course.id(), 0);
    }

    @Test
    void discoveryCursorStopsAtTheLastConsideredRowWhenRetryLeavesPartialCapacity() {
        timeProvider.set(Instant.now()
                .minus(Duration.ofHours(1))
                .truncatedTo(ChronoUnit.MICROS));
        Course course = openCourse(3);
        EnrollmentCommandResult retryEnrollment = enrollmentCommandService.enroll(
                course.id(),
                USERS.incrementAndGet()
        );
        EnrollmentCommandResult firstFreshEnrollment = enrollmentCommandService.enroll(
                course.id(),
                USERS.incrementAndGet()
        );
        EnrollmentCommandResult secondFreshEnrollment = enrollmentCommandService.enroll(
                course.id(),
                USERS.incrementAndGet()
        );
        timeProvider.advance(Duration.ofMinutes(11));
        ExpirationCandidate original = claimOne().getFirst();
        assertThat(original.enrollmentId()).isEqualTo(retryEnrollment.enrollment().id());
        jdbcTemplate.update("""
                UPDATE expiration_work_claim
                   SET lease_until = created_at,
                       next_attempt_at = created_at
                 WHERE enrollment_id = ?
                """, original.enrollmentId());
        resetClaimSource();

        List<ExpirationCandidate> partialBatch = transactionTemplate.execute(status ->
                workRepository.claimNextBatch(2, Duration.ofSeconds(30))
        );
        assertThat(partialBatch).isNotNull().hasSize(2);
        assertThat(partialBatch)
                .extracting(ExpirationCandidate::enrollmentId)
                .containsExactly(
                        retryEnrollment.enrollment().id(),
                        firstFreshEnrollment.enrollment().id()
                );
        assertThat(discoveryCursor()).isEqualTo(firstFreshEnrollment.enrollment().id());

        ExpirationCandidate naturallyRevisited = claimOne().getFirst();
        assertThat(naturallyRevisited.enrollmentId())
                .isEqualTo(secondFreshEnrollment.enrollment().id());
        assertThat(discoveryCursor()).isEqualTo(secondFreshEnrollment.enrollment().id());

        List<ExpirationCandidate> allClaims = new java.util.ArrayList<>(partialBatch);
        allClaims.add(naturallyRevisited);
        for (ExpirationCandidate candidate : allClaims) {
            assertThat(processor.process(candidate)).isEqualTo(ProcessResult.EXPIRED);
        }
        assertInvariant(course.id(), 0);
    }

    @Test
    void readyIndexDoesNotWalkTheFutureLeasePrefixToFindDueWork() {
        removeAllExpirationClaims();
        resetCleanupCursor();
        int futureLeaseCount = 64;
        Course course = openCourse(1);
        for (int index = 0; index < futureLeaseCount; index++) {
            long userId = USERS.incrementAndGet();
            EnrollmentCommandResult futureLease = enrollmentCommandService.enroll(
                    course.id(),
                    userId
            );
            enrollmentCommandService.cancel(
                    course.id(),
                    futureLease.enrollment().id(),
                    userId
            );
            insertExpirationClaim(futureLease);
        }
        jdbcTemplate.update("""
                UPDATE expiration_work_claim
                   SET lease_until = TIMESTAMPADD(DAY, 1, UTC_TIMESTAMP(6)),
                       next_attempt_at = UTC_TIMESTAMP(6)
                """);
        EnrollmentCommandResult dueEnrollment = enrollmentCommandService.enroll(
                course.id(),
                USERS.incrementAndGet()
        );
        insertExpirationClaim(dueEnrollment);
        jdbcTemplate.update("""
                UPDATE expiration_work_claim
                   SET lease_until = created_at,
                       next_attempt_at = created_at
                 WHERE enrollment_id = ?
                """, dueEnrollment.enrollment().id());

        try {
            Long traversedRows = transactionTemplate.execute(status -> {
                long before = sessionHandlerReadNext();
                List<ExpirationCandidate> due = workRepository.claimNextBatch(
                        1,
                        Duration.ofSeconds(30)
                );
                long after = sessionHandlerReadNext();
                assertThat(due).singleElement()
                        .extracting(ExpirationCandidate::enrollmentId)
                        .isEqualTo(dueEnrollment.enrollment().id());
                return after - before;
            });

            assertThat(traversedRows).isNotNull().isBetween(0L, 2L);
            assertThat(traversedRows).isLessThan(futureLeaseCount);
        } finally {
            removeAllExpirationClaims();
        }
        assertInvariant(course.id(), 1);
    }

    @Test
    void cleansOnlyOneBoundedBatchAndStillClaimsNewWorkWhileCleanupIsBacklogged() {
        removeAllExpirationClaims();
        resetCleanupCursor();
        int batchSize = 2;
        Course terminalCourse = openCourse(1);
        for (int index = 0; index < batchSize + 1; index++) {
            long userId = USERS.incrementAndGet();
            EnrollmentCommandResult terminal = enrollmentCommandService.enroll(
                    terminalCourse.id(),
                    userId
            );
            enrollmentCommandService.cancel(
                    terminalCourse.id(),
                    terminal.enrollment().id(),
                    userId
            );
            insertExpirationClaim(terminal);
        }
        assertThat(completedClaimCount(terminalCourse.id())).isEqualTo(batchSize + 1);

        timeProvider.set(Instant.now()
                .minus(Duration.ofHours(1))
                .truncatedTo(ChronoUnit.MICROS));
        Course newWorkCourse = openCourse(1);
        EnrollmentCommandResult newWork = enrollmentCommandService.enroll(
                newWorkCourse.id(),
                USERS.incrementAndGet()
        );
        timeProvider.advance(Duration.ofMinutes(11));

        List<ExpirationCandidate> firstPass = transactionTemplate.execute(status ->
                workRepository.claimNextBatch(batchSize, Duration.ofSeconds(30))
        );
        assertThat(firstPass).isNotNull();
        assertThat(firstPass)
                .extracting(ExpirationCandidate::enrollmentId)
                .containsExactly(newWork.enrollment().id());
        assertThat(completedClaimCount(terminalCourse.id())).isOne();

        List<ExpirationCandidate> secondPass = transactionTemplate.execute(status ->
                workRepository.claimNextBatch(batchSize, Duration.ofSeconds(30))
        );
        assertThat(secondPass).isNotNull().isEmpty();
        assertThat(completedClaimCount(terminalCourse.id())).isZero();

        ExpirationCandidate claimedNewWork = firstPass.getFirst();
        assertThat(processor.process(claimedNewWork)).isEqualTo(ProcessResult.EXPIRED);
        assertInvariant(newWorkCourse.id(), 0);
    }

    @Test
    void advancesTheCleanupCursorAcrossANonTerminalBoundedChunk() {
        removeAllExpirationClaims();
        resetCleanupCursor();
        int batchSize = 2;
        Course course = openCourse(4);
        List<EnrollmentCommandResult> terminal = new java.util.ArrayList<>();
        for (int index = 0; index < batchSize; index++) {
            long userId = USERS.incrementAndGet();
            EnrollmentCommandResult enrollment = enrollmentCommandService.enroll(course.id(), userId);
            enrollmentCommandService.cancel(course.id(), enrollment.enrollment().id(), userId);
            terminal.add(enrollment);
            insertExpirationClaim(enrollment);
        }
        List<EnrollmentCommandResult> active = new java.util.ArrayList<>();
        for (int index = 0; index < batchSize; index++) {
            EnrollmentCommandResult enrollment = enrollmentCommandService.enroll(
                    course.id(),
                    USERS.incrementAndGet()
            );
            active.add(enrollment);
            insertExpirationClaim(enrollment);
        }

        List<ExpirationCandidate> firstPass = transactionTemplate.execute(status ->
                workRepository.claimNextBatch(batchSize, Duration.ofSeconds(30))
        );
        assertThat(firstPass).isNotNull().isEmpty();
        assertThat(completedClaimCount(course.id())).isEqualTo(batchSize);
        assertThat(cleanupCursor()).isEqualTo(active.getFirst().enrollment().id());

        List<ExpirationCandidate> secondPass = transactionTemplate.execute(status ->
                workRepository.claimNextBatch(batchSize, Duration.ofSeconds(30))
        );
        assertThat(secondPass).isNotNull().isEmpty();
        assertThat(completedClaimCount(course.id())).isZero();
        assertThat(cleanupCursor()).isEqualTo(terminal.getFirst().enrollment().id());

        for (EnrollmentCommandResult enrollment : active) {
            jdbcTemplate.update(
                    "DELETE FROM expiration_work_claim WHERE enrollment_id = ?",
                    enrollment.enrollment().id()
            );
        }
        assertInvariant(course.id(), batchSize);
    }

    @Test
    void cleanupDoesNotStarveALateLowerIdClaimBehindAContinuouslyGrowingTail() {
        removeAllExpirationClaims();
        resetCleanupCursor();
        Course course = openCourse(10);

        long terminalUserId = USERS.incrementAndGet();
        EnrollmentCommandResult lateTerminal = enrollmentCommandService.enroll(
                course.id(),
                terminalUserId
        );
        enrollmentCommandService.cancel(
                course.id(),
                lateTerminal.enrollment().id(),
                terminalUserId
        );
        List<EnrollmentCommandResult> padding = new java.util.ArrayList<>();
        for (int index = 0; index < 3; index++) {
            EnrollmentCommandResult enrollment = enrollmentCommandService.enroll(
                    course.id(),
                    USERS.incrementAndGet()
            );
            padding.add(enrollment);
            insertExpirationClaim(enrollment);
        }
        setCleanupCursor(padding.getLast().enrollment().id());

        insertExpirationClaim(lateTerminal);
        for (int cycle = 0; cycle < 3; cycle++) {
            EnrollmentCommandResult higherTail = enrollmentCommandService.enroll(
                    course.id(),
                    USERS.incrementAndGet()
            );
            insertExpirationClaim(higherTail);
            List<ExpirationCandidate> claimed = transactionTemplate.execute(status ->
                    workRepository.claimNextBatch(1, Duration.ofSeconds(30))
            );
            assertThat(claimed).isNotNull().isEmpty();
            assertThat(expirationClaimExists(lateTerminal.enrollment().id()))
                    .isEqualTo(cycle < 2);
        }

        assertThat(expirationClaimExists(lateTerminal.enrollment().id())).isFalse();
        removeAllExpirationClaims();
        assertInvariant(course.id(), 6);
    }

    @Test
    void newCandidateClaimFailsFastWithoutAnExistingTransaction() {
        assertThatThrownBy(() -> workRepository.claimNextBatch(1, Duration.ofSeconds(30)))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void staleLeaseTokenCannotRenewAcknowledgeOrReleaseAnotherWorkersClaim() {
        Instant creationTime = Instant.now()
                .minus(Duration.ofHours(1))
                .truncatedTo(ChronoUnit.MICROS);
        timeProvider.set(creationTime);
        Course course = openCourse(1);
        enrollmentCommandService.enroll(course.id(), USERS.incrementAndGet());
        timeProvider.advance(Duration.ofMinutes(11));
        ExpirationCandidate original = claimOne().getFirst();
        String replacementToken = UUID.randomUUID().toString();
        jdbcTemplate.update(
                "UPDATE expiration_work_claim SET claim_token = ? WHERE enrollment_id = ?",
                replacementToken,
                original.enrollmentId()
        );

        transactionTemplate.executeWithoutResult(status -> {
            assertThat(workRepository.renewLease(original, Duration.ofSeconds(30))).isFalse();
            assertThat(workRepository.acknowledge(original)).isFalse();
            assertThat(workRepository.releaseForRetry(original, Duration.ofSeconds(1))).isFalse();
        });
        assertThat(processor.process(original)).isEqualTo(ProcessResult.LOST_CLAIM);
        assertInvariant(course.id(), 1);

        jdbcTemplate.update(
                "UPDATE expiration_work_claim SET claim_token = ? WHERE enrollment_id = ?",
                original.claimToken(),
                original.enrollmentId()
        );
        assertThat(processor.process(original)).isEqualTo(ProcessResult.EXPIRED);
        assertInvariant(course.id(), 0);
    }

    @Test
    void anExpiredLeaseCannotBeRenewedOrProcessTheEnrollment() {
        Instant creationTime = Instant.now()
                .minus(Duration.ofHours(1))
                .truncatedTo(ChronoUnit.MICROS);
        timeProvider.set(creationTime);
        Course course = openCourse(1);
        enrollmentCommandService.enroll(course.id(), USERS.incrementAndGet());
        timeProvider.advance(Duration.ofMinutes(11));
        ExpirationCandidate candidate = claimOne().getFirst();
        jdbcTemplate.update("""
                UPDATE expiration_work_claim
                   SET lease_until = created_at,
                       next_attempt_at = created_at
                 WHERE enrollment_id = ?
                """, candidate.enrollmentId());

        transactionTemplate.executeWithoutResult(status -> {
            assertThat(workRepository.renewLease(candidate, Duration.ofSeconds(30))).isFalse();
            assertThat(workRepository.acknowledge(candidate)).isFalse();
            assertThat(workRepository.releaseForRetry(candidate, Duration.ofSeconds(1))).isFalse();
        });
        assertThat(processor.process(candidate)).isEqualTo(ProcessResult.LOST_CLAIM);
        assertInvariant(course.id(), 1);

        ExpirationCandidate recovered = claimOne().getFirst();
        assertThat(recovered.enrollmentId()).isEqualTo(candidate.enrollmentId());
        assertThat(processor.process(recovered)).isEqualTo(ProcessResult.EXPIRED);
        assertInvariant(course.id(), 0);
    }

    private List<ExpirationCandidate> claimOne() {
        List<ExpirationCandidate> claimed = transactionTemplate.execute(
                status -> workRepository.claimNextBatch(1, Duration.ofSeconds(30))
        );
        return claimed == null ? List.of() : claimed;
    }

    private <T> T raceWithProcessor(ExpirationCandidate candidate, java.util.concurrent.Callable<T> command)
            throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<ProcessResult> processorFuture = executor.submit(() -> {
                awaitRaceStart(ready, start);
                return processor.process(candidate);
            });
            Future<T> commandFuture = executor.submit(() -> {
                awaitRaceStart(ready, start);
                return command.call();
            });

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            processorFuture.get(10, TimeUnit.SECONDS);
            return commandFuture.get(10, TimeUnit.SECONDS);
        }
    }

    private void awaitRaceStart(CountDownLatch ready, CountDownLatch start)
            throws InterruptedException {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Expiration race start gate timed out");
        }
    }

    private void awaitLatch(CountDownLatch latch, String name) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException(name + " timed out");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(name + " was interrupted", exception);
        }
    }

    private void awaitCheckpointLockWait() throws InterruptedException {
        awaitActiveStatement(
                "Expiration claimer did not reach the checkpoint lock wait",
                "SELECT cursor_enrollment_id",
                "FROM expiration_job_checkpoint",
                "FOR UPDATE"
        );
    }

    private void awaitActiveStatement(String timeoutMessage, String... fragments)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            List<String> activeStatements = jdbcTemplate.query(
                    "SHOW FULL PROCESSLIST",
                    (resultSet, rowNumber) -> resultSet.getString("Info")
            );
            boolean observed = activeStatements.stream()
                    .filter(java.util.Objects::nonNull)
                    .anyMatch(statement -> java.util.Arrays.stream(fragments)
                            .allMatch(statement::contains));
            if (observed) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError(timeoutMessage);
    }

    private long sessionHandlerReadNext() {
        String value = jdbcTemplate.queryForObject(
                "SHOW SESSION STATUS LIKE 'Handler_read_next'",
                (resultSet, rowNumber) -> resultSet.getString(2)
        );
        if (value == null) {
            throw new IllegalStateException("MySQL returned no Handler_read_next status");
        }
        return Long.parseLong(value);
    }

    private void assertTimedOut(long enrollmentId) {
        String state = jdbcTemplate.queryForObject(
                "SELECT CONCAT(status, ':', cancellation_reason) FROM enrollment WHERE id = ?",
                String.class,
                enrollmentId
        );
        assertThat(state).isEqualTo("CANCELLED:PAYMENT_TIMEOUT");
    }

    private void insertExpirationClaim(EnrollmentCommandResult enrollment) {
        jdbcTemplate.update("""
                INSERT INTO expiration_work_claim (
                    enrollment_id, course_id, hold_expires_at, claim_token,
                    lease_until, next_attempt_at, attempt_count, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, ?, TIMESTAMPADD(SECOND, 30, UTC_TIMESTAMP(6)),
                    UTC_TIMESTAMP(6), 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)
                )
                """,
                enrollment.enrollment().id(),
                enrollment.enrollment().courseId(),
                java.sql.Timestamp.from(enrollment.enrollment().holdExpiresAt()),
                UUID.randomUUID().toString()
        );
    }

    private int completedClaimCount(long courseId) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*)
                  FROM expiration_work_claim c
                  JOIN enrollment e ON e.id = c.enrollment_id
                 WHERE e.course_id = ?
                   AND e.status <> 'PENDING'
                """, Integer.class, courseId);
        return count == null ? 0 : count;
    }

    private boolean expirationClaimExists(long enrollmentId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM expiration_work_claim WHERE enrollment_id = ?",
                Integer.class,
                enrollmentId
        );
        return count != null && count == 1;
    }

    private void removeAllExpirationClaims() {
        jdbcTemplate.update("DELETE FROM expiration_work_claim");
    }

    private void setCleanupCursor(long enrollmentId) {
        int updated = jdbcTemplate.update("""
                UPDATE expiration_job_checkpoint
                   SET cursor_hold_expires_at = UTC_TIMESTAMP(6),
                       cursor_enrollment_id = ?,
                       updated_at = UTC_TIMESTAMP(6)
                 WHERE job_name = 'pending-expiration'
                """, enrollmentId);
        assertThat(updated).isOne();
    }

    private void resetCleanupCursor() {
        int updated = jdbcTemplate.update("""
                UPDATE expiration_job_checkpoint
                   SET cursor_hold_expires_at = NULL,
                       cursor_enrollment_id = NULL,
                       updated_at = UTC_TIMESTAMP(6)
                 WHERE job_name = 'pending-expiration'
                """);
        assertThat(updated).isOne();
    }

    private void resetDiscoveryCursor() {
        int updated = jdbcTemplate.update("""
                UPDATE expiration_job_checkpoint
                   SET cursor_hold_expires_at = NULL,
                       cursor_enrollment_id = NULL,
                       updated_at = UTC_TIMESTAMP(6)
                 WHERE job_name = 'pending-expiration-discovery'
                """);
        assertThat(updated).isOne();
    }

    private void resetClaimSource() {
        int updated = jdbcTemplate.update("""
                UPDATE expiration_job_checkpoint
                   SET next_claim_source = 'RETRY',
                       updated_at = UTC_TIMESTAMP(6)
                 WHERE job_name = 'pending-expiration'
                """);
        assertThat(updated).isOne();
    }

    private String claimSource() {
        return jdbcTemplate.queryForObject("""
                SELECT next_claim_source
                  FROM expiration_job_checkpoint
                 WHERE job_name = 'pending-expiration'
                """, String.class);
    }

    private long discoveryCursor() {
        Long cursor = jdbcTemplate.queryForObject("""
                SELECT cursor_enrollment_id
                  FROM expiration_job_checkpoint
                 WHERE job_name = 'pending-expiration-discovery'
                """, Long.class);
        if (cursor == null) {
            throw new IllegalStateException("Expiration discovery cursor is null");
        }
        return cursor;
    }

    private long cleanupCursor() {
        Long cursor = jdbcTemplate.queryForObject("""
                SELECT cursor_enrollment_id
                  FROM expiration_job_checkpoint
                 WHERE job_name = 'pending-expiration'
                """, Long.class);
        if (cursor == null) {
            throw new IllegalStateException("Expiration cleanup cursor is null");
        }
        return cursor;
    }

    private Course openCourse(int capacity) {
        long creatorId = USERS.incrementAndGet();
        Instant now = timeProvider.now();
        Course course = courseCommandService.create(
                creatorId,
                "course-" + UUID.randomUUID(),
                new CourseCommandService.CreateCommand(
                        "Expiration class " + UUID.randomUUID(),
                        "Scheduler recovery behavior",
                        Money.of("10.00", "USD"),
                        capacity,
                        now.plusSeconds(3600),
                        now.plusSeconds(7200)
                )
        ).course();
        return courseCommandService.open(course.id(), creatorId);
    }

    private void assertInvariant(long courseId, int expected) {
        Integer occupied = jdbcTemplate.queryForObject(
                "SELECT occupied_count FROM course WHERE id = ?",
                Integer.class,
                courseId
        );
        Integer active = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM enrollment
                 WHERE course_id = ? AND status IN ('PENDING', 'CONFIRMED')
                """, Integer.class, courseId);
        assertThat(occupied).isEqualTo(expected);
        assertThat(active).isEqualTo(expected);
    }
}
