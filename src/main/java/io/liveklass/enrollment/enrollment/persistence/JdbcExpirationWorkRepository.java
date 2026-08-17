package io.liveklass.enrollment.enrollment.persistence;

import io.liveklass.enrollment.enrollment.application.port.ExpirationWorkRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcExpirationWorkRepository implements ExpirationWorkRepository {

    private static final String EXPIRATION_JOB_NAME = "pending-expiration";
    private static final String DISCOVERY_JOB_NAME = "pending-expiration-discovery";
    private static final int MAX_ATTEMPT_COUNT = 1_000_000;

    private final JdbcTemplate jdbcTemplate;

    public JdbcExpirationWorkRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<ExpirationCandidate> claimNextBatch(int batchSize, Duration leaseDuration) {
        if (batchSize <= 0
                || leaseDuration == null
                || leaseDuration.isZero()
                || leaseDuration.isNegative()) {
            throw new IllegalArgumentException("Expiration claim policy is invalid");
        }
        String claimToken = UUID.randomUUID().toString();
        long leaseMicros = durationMicros(leaseDuration);
        ExpirationJobState jobState = lockExpirationJob();
        cleanupCompletedClaims(jobState.cleanupCursorEnrollmentId(), batchSize);
        List<ExpirationCandidate> claimed = new ArrayList<>(batchSize);
        if (jobState.nextClaimSource() == ClaimSource.RETRY) {
            addRetryClaims(claimed, claimToken, batchSize, leaseMicros);
            addFreshClaims(claimed, claimToken, batchSize, leaseMicros);
        } else {
            addFreshClaims(claimed, claimToken, batchSize, leaseMicros);
            addRetryClaims(claimed, claimToken, batchSize, leaseMicros);
        }
        updateNextClaimSource(jobState.nextClaimSource().other());
        return List.copyOf(claimed);
    }

    private void addRetryClaims(
            List<ExpirationCandidate> claimed,
            String claimToken,
            int batchSize,
            long leaseMicros
    ) {
        int remaining = batchSize - claimed.size();
        if (remaining > 0) {
            claimed.addAll(reclaimExpiredLeases(claimToken, remaining, leaseMicros));
        }
    }

    private void addFreshClaims(
            List<ExpirationCandidate> claimed,
            String claimToken,
            int batchSize,
            long leaseMicros
    ) {
        int remaining = batchSize - claimed.size();
        if (remaining > 0) {
            claimed.addAll(claimNewCandidates(
                    claimToken,
                    remaining,
                    batchSize,
                    leaseMicros
            ));
        }
    }

    @Override
    public boolean renewLease(ExpirationCandidate candidate, Duration leaseDuration) {
        int updated = jdbcTemplate.update("""
                UPDATE expiration_work_claim
                   SET lease_until = TIMESTAMPADD(MICROSECOND, ?, UTC_TIMESTAMP(6)),
                       updated_at = UTC_TIMESTAMP(6)
                 WHERE enrollment_id = ?
                   AND claim_token = ?
                   AND next_attempt_at <= UTC_TIMESTAMP(6)
                   AND lease_until > UTC_TIMESTAMP(6)
                """,
                durationMicros(leaseDuration),
                candidate.enrollmentId(),
                candidate.claimToken()
        );
        return singleRowResult(updated, "renew");
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean lockClaimForProcessing(ExpirationCandidate candidate) {
        List<Long> rows = jdbcTemplate.queryForList("""
                SELECT enrollment_id
                  FROM expiration_work_claim
                 WHERE enrollment_id = ?
                   AND claim_token = ?
                   AND next_attempt_at <= UTC_TIMESTAMP(6)
                   AND lease_until > UTC_TIMESTAMP(6)
                   FOR UPDATE
                """,
                Long.class,
                candidate.enrollmentId(),
                candidate.claimToken()
        );
        if (rows.size() > 1) {
            throw new IllegalStateException("Expiration claim lookup returned more than one row");
        }
        return rows.size() == 1;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean acknowledge(ExpirationCandidate candidate) {
        int updated = jdbcTemplate.update("""
                DELETE FROM expiration_work_claim
                 WHERE enrollment_id = ?
                   AND claim_token = ?
                   AND lease_until > UTC_TIMESTAMP(6)
                """, candidate.enrollmentId(), candidate.claimToken());
        return singleRowResult(updated, "acknowledge");
    }

    @Override
    public boolean releaseForRetry(ExpirationCandidate candidate, Duration retryDelay) {
        int updated = jdbcTemplate.update("""
                UPDATE expiration_work_claim
                   SET lease_until = UTC_TIMESTAMP(6),
                       next_attempt_at = TIMESTAMPADD(MICROSECOND, ?, UTC_TIMESTAMP(6)),
                       updated_at = UTC_TIMESTAMP(6)
                 WHERE enrollment_id = ?
                   AND claim_token = ?
                   AND lease_until > UTC_TIMESTAMP(6)
                """,
                durationMicros(retryDelay),
                candidate.enrollmentId(),
                candidate.claimToken()
        );
        return singleRowResult(updated, "release");
    }

    private List<ExpirationCandidate> reclaimExpiredLeases(
            String claimToken,
            int batchSize,
            long leaseMicros
    ) {
        List<ClaimRow> rows = jdbcTemplate.query("""
                SELECT c.course_id, c.enrollment_id, c.hold_expires_at, c.attempt_count
                  FROM expiration_work_claim c FORCE INDEX (idx_expiration_claim_ready)
                 WHERE c.ready_at <= UTC_TIMESTAMP(6)
                 ORDER BY c.ready_at ASC, c.enrollment_id ASC
                 LIMIT ?
                   FOR UPDATE SKIP LOCKED
                """,
                (resultSet, rowNumber) -> new ClaimRow(
                        resultSet.getLong("course_id"),
                        resultSet.getLong("enrollment_id"),
                        resultSet.getTimestamp("hold_expires_at").toInstant(),
                        resultSet.getInt("attempt_count")
                ),
                batchSize
        );
        List<ExpirationCandidate> claimed = new ArrayList<>(rows.size());
        for (ClaimRow row : rows) {
            int updated = jdbcTemplate.update("""
                    UPDATE expiration_work_claim
                       SET claim_token = ?,
                           lease_until = TIMESTAMPADD(MICROSECOND, ?, UTC_TIMESTAMP(6)),
                           attempt_count = LEAST(attempt_count + 1, ?),
                           updated_at = UTC_TIMESTAMP(6)
                     WHERE enrollment_id = ?
                    """, claimToken, leaseMicros, MAX_ATTEMPT_COUNT, row.enrollmentId());
            if (updated == 1) {
                claimed.add(row.toCandidate(
                        claimToken,
                        Math.min(row.attemptCount() + 1, MAX_ATTEMPT_COUNT)
                ));
            }
        }
        return claimed;
    }

    private List<ExpirationCandidate> claimNewCandidates(
            String claimToken,
            int claimCapacity,
            int discoveryScanSize,
            long leaseMicros
    ) {
        DiscoveryCursor cursor = lockDiscoveryJob();
        List<ClaimRow> candidates = scanDiscoveryChunk(cursor, discoveryScanSize);
        if (candidates.isEmpty() && !cursor.isStart()) {
            candidates = scanDiscoveryChunk(DiscoveryCursor.start(), discoveryScanSize);
        }
        if (candidates.isEmpty()) {
            if (!cursor.isStart()) {
                resetDiscoveryCursor();
            }
            return List.of();
        }

        Set<Long> alreadyClaimed = findAlreadyClaimedEnrollmentIds(candidates);
        List<ClaimRow> unclaimed = candidates.stream()
                .filter(candidate -> !alreadyClaimed.contains(candidate.enrollmentId()))
                .toList();
        Set<Long> eligibleEnrollmentIds = lockCandidateParentsInAggregateOrder(unclaimed);
        List<ExpirationCandidate> claimed = new ArrayList<>(claimCapacity);
        ClaimRow lastConsidered = null;
        for (ClaimRow candidate : candidates) {
            if (claimed.size() == claimCapacity) {
                break;
            }
            lastConsidered = candidate;
            if (alreadyClaimed.contains(candidate.enrollmentId())) {
                continue;
            }
            if (!eligibleEnrollmentIds.contains(candidate.enrollmentId())) {
                continue;
            }
            try {
                int inserted = jdbcTemplate.update("""
                        INSERT INTO expiration_work_claim (
                            enrollment_id, course_id, hold_expires_at, claim_token,
                            lease_until, next_attempt_at, attempt_count, created_at, updated_at
                        ) VALUES (
                            ?, ?, ?, ?,
                            TIMESTAMPADD(MICROSECOND, ?, UTC_TIMESTAMP(6)),
                            UTC_TIMESTAMP(6), 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)
                        )
                        """,
                        candidate.enrollmentId(),
                        candidate.courseId(),
                        java.sql.Timestamp.from(candidate.holdExpiresAt()),
                        claimToken,
                        leaseMicros
                );
                if (inserted != 1) {
                    throw new IllegalStateException("A new expiration claim did not insert one row");
                }
                claimed.add(candidate.toCandidate(claimToken, 1));
            } catch (DuplicateKeyException lostRace) {
                // enrollment_id is the claim ownership linearization point.
            }
        }
        if (lastConsidered == null) {
            throw new IllegalStateException("Expiration discovery did not consider a scanned row");
        }
        updateDiscoveryCursor(lastConsidered);
        return claimed;
    }

    private DiscoveryCursor lockDiscoveryJob() {
        return jdbcTemplate.queryForObject("""
                SELECT cursor_hold_expires_at, cursor_enrollment_id
                  FROM expiration_job_checkpoint
                 WHERE job_name = ?
                   FOR UPDATE
                """, (resultSet, rowNumber) -> {
                    java.sql.Timestamp holdExpiresAt = resultSet.getTimestamp(
                            "cursor_hold_expires_at"
                    );
                    Long enrollmentId = resultSet.getObject("cursor_enrollment_id", Long.class);
                    if ((holdExpiresAt == null) != (enrollmentId == null)) {
                        throw new IllegalStateException("Expiration discovery cursor is malformed");
                    }
                    return holdExpiresAt == null
                            ? DiscoveryCursor.start()
                            : new DiscoveryCursor(holdExpiresAt.toInstant(), enrollmentId);
                }, DISCOVERY_JOB_NAME);
    }

    private List<ClaimRow> scanDiscoveryChunk(DiscoveryCursor cursor, int discoveryScanSize) {
        String cursorPredicate = cursor.isStart()
                ? ""
                : """
                   AND (e.hold_expires_at > ?
                        OR (e.hold_expires_at = ? AND e.id > ?))
                """;
        List<Object> arguments = new ArrayList<>(4);
        if (!cursor.isStart()) {
            java.sql.Timestamp holdExpiresAt = java.sql.Timestamp.from(cursor.holdExpiresAt());
            arguments.add(holdExpiresAt);
            arguments.add(holdExpiresAt);
            arguments.add(cursor.enrollmentId());
        }
        arguments.add(discoveryScanSize);
        return jdbcTemplate.query("""
                SELECT e.course_id, e.id AS enrollment_id, e.hold_expires_at
                  FROM enrollment e FORCE INDEX (idx_enrollment_expiration_cover)
                 WHERE e.status = 'PENDING'
                   AND e.hold_expires_at <= UTC_TIMESTAMP(6)
                """ + cursorPredicate + """
                 ORDER BY e.hold_expires_at ASC, e.id ASC
                 LIMIT ?
                """,
                (resultSet, rowNumber) -> new ClaimRow(
                        resultSet.getLong("course_id"),
                        resultSet.getLong("enrollment_id"),
                        resultSet.getTimestamp("hold_expires_at").toInstant(),
                        0
                ),
                arguments.toArray()
        );
    }

    private Set<Long> findAlreadyClaimedEnrollmentIds(List<ClaimRow> candidates) {
        if (candidates.isEmpty()) {
            return Set.of();
        }
        List<Long> enrollmentIds = candidates.stream()
                .map(ClaimRow::enrollmentId)
                .toList();
        return new HashSet<>(jdbcTemplate.queryForList(
                "SELECT enrollment_id FROM expiration_work_claim WHERE enrollment_id IN ("
                        + placeholders(enrollmentIds.size()) + ")",
                Long.class,
                enrollmentIds.toArray()
        ));
    }

    private void updateDiscoveryCursor(ClaimRow lastScanned) {
        int updated = jdbcTemplate.update("""
                UPDATE expiration_job_checkpoint
                   SET cursor_hold_expires_at = ?,
                       cursor_enrollment_id = ?,
                       updated_at = UTC_TIMESTAMP(6)
                 WHERE job_name = ?
                """,
                java.sql.Timestamp.from(lastScanned.holdExpiresAt()),
                lastScanned.enrollmentId(),
                DISCOVERY_JOB_NAME
        );
        if (updated != 1) {
            throw new IllegalStateException("Expiration discovery cursor was not updated");
        }
    }

    private void resetDiscoveryCursor() {
        int updated = jdbcTemplate.update("""
                UPDATE expiration_job_checkpoint
                   SET cursor_hold_expires_at = NULL,
                       cursor_enrollment_id = NULL,
                       updated_at = UTC_TIMESTAMP(6)
                 WHERE job_name = ?
                """, DISCOVERY_JOB_NAME);
        if (updated != 1) {
            throw new IllegalStateException("Expiration discovery cursor was not reset");
        }
    }

    private void cleanupCompletedClaims(Long cursorEnrollmentId, int batchSize) {
        List<CleanupRow> scanned = scanCleanupChunk(cursorEnrollmentId, batchSize);
        if (scanned.isEmpty() && cursorEnrollmentId != null) {
            scanned = scanCleanupChunk(null, batchSize);
        }
        if (scanned.isEmpty()) {
            if (cursorEnrollmentId != null) {
                resetCleanupCursor();
            }
            return;
        }

        List<Long> completedClaimIds = scanned.stream()
                .filter(CleanupRow::terminal)
                .map(CleanupRow::enrollmentId)
                .toList();
        if (completedClaimIds.isEmpty()) {
            updateCleanupCursor(scanned.getLast());
            return;
        }

        jdbcTemplate.update(
                "DELETE FROM expiration_work_claim WHERE enrollment_id IN ("
                        + placeholders(completedClaimIds.size()) + ")",
                completedClaimIds.toArray()
        );
        updateCleanupCursor(scanned.getLast());
    }

    private ExpirationJobState lockExpirationJob() {
        return jdbcTemplate.queryForObject("""
                SELECT cursor_enrollment_id, next_claim_source
                  FROM expiration_job_checkpoint
                 WHERE job_name = ?
                   FOR UPDATE
                """, (resultSet, rowNumber) -> {
                    String source = resultSet.getString("next_claim_source");
                    if (source == null) {
                        throw new IllegalStateException("Expiration claim source turn is missing");
                    }
                    return new ExpirationJobState(
                            resultSet.getObject("cursor_enrollment_id", Long.class),
                            ClaimSource.valueOf(source)
                    );
                }, EXPIRATION_JOB_NAME);
    }

    private void updateNextClaimSource(ClaimSource nextClaimSource) {
        int updated = jdbcTemplate.update("""
                UPDATE expiration_job_checkpoint
                   SET next_claim_source = ?,
                       updated_at = UTC_TIMESTAMP(6)
                 WHERE job_name = ?
                """, nextClaimSource.name(), EXPIRATION_JOB_NAME);
        if (updated != 1) {
            throw new IllegalStateException("Expiration claim source turn was not updated");
        }
    }

    private List<CleanupRow> scanCleanupChunk(Long cursorEnrollmentId, int batchSize) {
        String cursorPredicate = cursorEnrollmentId == null
                ? ""
                : " WHERE c.enrollment_id < ?";
        List<Object> arguments = new ArrayList<>(2);
        if (cursorEnrollmentId != null) {
            arguments.add(cursorEnrollmentId);
        }
        arguments.add(batchSize);
        return jdbcTemplate.query("""
                SELECT c.enrollment_id, c.hold_expires_at,
                       e.status <> 'PENDING' AS terminal
                  FROM expiration_work_claim c
                  STRAIGHT_JOIN enrollment e ON e.id = c.enrollment_id
                """ + cursorPredicate + """
                 ORDER BY c.enrollment_id DESC
                 LIMIT ?
                """,
                (resultSet, rowNumber) -> new CleanupRow(
                        resultSet.getLong("enrollment_id"),
                        resultSet.getTimestamp("hold_expires_at").toInstant(),
                        resultSet.getBoolean("terminal")
                ),
                arguments.toArray()
        );
    }

    private void updateCleanupCursor(CleanupRow lastScanned) {
        int updated = jdbcTemplate.update("""
                UPDATE expiration_job_checkpoint
                   SET cursor_hold_expires_at = ?,
                       cursor_enrollment_id = ?,
                       updated_at = UTC_TIMESTAMP(6)
                 WHERE job_name = ?
                """,
                java.sql.Timestamp.from(lastScanned.holdExpiresAt()),
                lastScanned.enrollmentId(),
                EXPIRATION_JOB_NAME
        );
        if (updated != 1) {
            throw new IllegalStateException("Expiration cleanup cursor was not updated");
        }
    }

    private void resetCleanupCursor() {
        int updated = jdbcTemplate.update("""
                UPDATE expiration_job_checkpoint
                   SET cursor_hold_expires_at = NULL,
                       cursor_enrollment_id = NULL,
                       updated_at = UTC_TIMESTAMP(6)
                 WHERE job_name = ?
                """, EXPIRATION_JOB_NAME);
        if (updated != 1) {
            throw new IllegalStateException("Expiration cleanup cursor was not reset");
        }
    }

    private Set<Long> lockCandidateParentsInAggregateOrder(List<ClaimRow> candidates) {
        if (candidates.isEmpty()) {
            return Set.of();
        }
        List<Long> courseIds = candidates.stream()
                .map(ClaimRow::courseId)
                .distinct()
                .sorted()
                .toList();
        List<Long> lockedCourseIds = jdbcTemplate.queryForList(
                "SELECT id FROM course FORCE INDEX (PRIMARY) WHERE id IN ("
                        + placeholders(courseIds.size())
                        + ") ORDER BY id FOR SHARE SKIP LOCKED",
                Long.class,
                courseIds.toArray()
        );
        Set<Long> lockedCourses = new HashSet<>(lockedCourseIds);

        List<Long> enrollmentIds = candidates.stream()
                .filter(candidate -> lockedCourses.contains(candidate.courseId()))
                .map(ClaimRow::enrollmentId)
                .distinct()
                .sorted()
                .toList();
        if (enrollmentIds.isEmpty()) {
            return Set.of();
        }
        List<Long> eligibleEnrollmentIds = jdbcTemplate.queryForList(
                "SELECT id FROM enrollment FORCE INDEX (PRIMARY) WHERE id IN ("
                        + placeholders(enrollmentIds.size())
                        + ") AND status = 'PENDING'"
                        + " AND hold_expires_at <= UTC_TIMESTAMP(6)"
                        + " ORDER BY id FOR SHARE SKIP LOCKED",
                Long.class,
                enrollmentIds.toArray()
        );
        return new HashSet<>(eligibleEnrollmentIds);
    }

    private String placeholders(int size) {
        return String.join(", ", java.util.Collections.nCopies(size, "?"));
    }

    private long durationMicros(Duration duration) {
        if (duration == null || duration.isNegative() || duration.isZero()) {
            throw new IllegalArgumentException("Duration must be positive");
        }
        return Math.addExact(
                Math.multiplyExact(duration.getSeconds(), 1_000_000L),
                duration.getNano() / 1_000L
        );
    }

    private boolean singleRowResult(int updated, String operation) {
        if (updated > 1) {
            throw new IllegalStateException(
                    "Expiration claim " + operation + " matched multiple rows"
            );
        }
        return updated == 1;
    }

    private record ClaimRow(
            long courseId,
            long enrollmentId,
            Instant holdExpiresAt,
            int attemptCount
    ) {

        ExpirationCandidate toCandidate(String claimToken, int claimedAttemptCount) {
            return new ExpirationCandidate(
                    courseId,
                    enrollmentId,
                    holdExpiresAt,
                    claimToken,
                    claimedAttemptCount
            );
        }
    }

    private record CleanupRow(long enrollmentId, Instant holdExpiresAt, boolean terminal) {
    }

    private record ExpirationJobState(
            Long cleanupCursorEnrollmentId,
            ClaimSource nextClaimSource
    ) {
    }

    private enum ClaimSource {
        RETRY,
        FRESH;

        private ClaimSource other() {
            return this == RETRY ? FRESH : RETRY;
        }
    }

    private record DiscoveryCursor(Instant holdExpiresAt, Long enrollmentId) {

        private static DiscoveryCursor start() {
            return new DiscoveryCursor(null, null);
        }

        private boolean isStart() {
            return holdExpiresAt == null;
        }
    }
}
