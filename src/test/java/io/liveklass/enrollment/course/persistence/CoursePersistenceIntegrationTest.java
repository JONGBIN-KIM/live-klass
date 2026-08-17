package io.liveklass.enrollment.course.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.liveklass.enrollment.course.application.CourseCommandService;
import io.liveklass.enrollment.course.application.port.CourseCreationGuard;
import io.liveklass.enrollment.course.domain.Course;
import io.liveklass.enrollment.course.domain.Money;
import io.liveklass.enrollment.support.MySqlIntegrationTest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;

class CoursePersistenceIntegrationTest extends MySqlIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CourseCommandService courseCommandService;

    @Autowired
    private CourseCreationGuard courseCreationGuard;

    @Test
    void databaseRejectsCounterAndEnrollmentStateShapeViolations() {
        Instant now = Instant.now();
        Timestamp timestamp = Timestamp.from(now);

        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO course (
                    creator_id, title, description, price_amount, currency_code,
                    capacity, occupied_count, status, starts_at, ends_at,
                    created_at, updated_at, version
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                """,
                9_001L,
                "Invalid counter",
                "The DB must reject this row",
                new java.math.BigDecimal("10.00"),
                "USD",
                1,
                2,
                "OPEN",
                timestamp,
                Timestamp.from(now.plusSeconds(3600)),
                timestamp,
                timestamp
        )).isInstanceOf(DataAccessException.class);

        Course course = createCourse();
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO enrollment (
                    course_id, user_id, status, cancellation_reason,
                    hold_expires_at, confirmed_at, cancelled_at,
                    created_at, updated_at, version
                ) VALUES (?, ?, 'PENDING', NULL, NULL, NULL, NULL, ?, ?, 0)
                """,
                course.id(),
                9_002L,
                timestamp,
                timestamp
        )).isInstanceOf(DataAccessException.class);
    }

    @Test
    void selectsIndexesForCatalogRosterAndExpirationQueries() {
        ExplainRow catalog = jdbcTemplate.queryForObject("""
                EXPLAIN SELECT id
                  FROM course
                 WHERE status = 'OPEN'
                 ORDER BY created_at DESC, id DESC
                 LIMIT 20
                """, (resultSet, rowNumber) -> explainRow(resultSet));
        ExplainRow expirationDiscovery = jdbcTemplate.queryForObject("""
                EXPLAIN SELECT e.course_id, e.id, e.hold_expires_at
                  FROM enrollment e FORCE INDEX (idx_enrollment_expiration_cover)
                 WHERE e.status = 'PENDING'
                   AND e.hold_expires_at <= UTC_TIMESTAMP(6)
                   AND (e.hold_expires_at > '1000-01-01 00:00:00.000000'
                        OR (e.hold_expires_at = '1000-01-01 00:00:00.000000'
                            AND e.id > 0))
                 ORDER BY e.hold_expires_at ASC, e.id ASC
                 LIMIT 200
                """, (resultSet, rowNumber) -> explainRow(resultSet));
        ExplainRow leaseReclaim = jdbcTemplate.queryForObject("""
                EXPLAIN SELECT c.course_id, c.enrollment_id,
                               c.hold_expires_at, c.attempt_count
                  FROM expiration_work_claim c FORCE INDEX (idx_expiration_claim_ready)
                 WHERE c.ready_at <= UTC_TIMESTAMP(6)
                 ORDER BY c.ready_at ASC, c.enrollment_id ASC
                 LIMIT 200
                   FOR UPDATE SKIP LOCKED
                """, (resultSet, rowNumber) -> explainRow(resultSet));
        ExplainRow creatorRoster = jdbcTemplate.queryForObject("""
                EXPLAIN SELECT id
                  FROM enrollment
                 WHERE course_id = 1
                 ORDER BY created_at DESC, id DESC
                 LIMIT 20
                """, (resultSet, rowNumber) -> explainRow(resultSet));
        ExplainRow filteredCreatorRoster = jdbcTemplate.queryForObject("""
                EXPLAIN SELECT id
                  FROM enrollment FORCE INDEX (idx_enrollment_course_status_list)
                 WHERE course_id = 1
                   AND status = 'CONFIRMED'
                 ORDER BY created_at DESC, id DESC
                 LIMIT 20
                """, (resultSet, rowNumber) -> explainRow(resultSet));
        List<ExplainRow> cleanupScan = jdbcTemplate.query("""
                EXPLAIN SELECT c.enrollment_id, c.hold_expires_at,
                               e.status <> 'PENDING' AS terminal
                  FROM expiration_work_claim c
                  STRAIGHT_JOIN enrollment e ON e.id = c.enrollment_id
                 WHERE c.enrollment_id < 9223372036854775807
                 ORDER BY c.enrollment_id DESC
                 LIMIT 200
                """, (resultSet, rowNumber) -> explainRow(resultSet));
        ExplainRow cleanupClaim = cleanupScan.stream()
                .filter(row -> "c".equals(row.table()))
                .findFirst()
                .orElseThrow();
        ExplainRow cleanupEnrollment = cleanupScan.stream()
                .filter(row -> "e".equals(row.table()))
                .findFirst()
                .orElseThrow();

        assertThat(catalog.key()).isEqualTo("idx_course_public_list");
        assertThat(catalog.accessType()).isIn("ref", "range");
        assertThat(catalog.extra()).doesNotContain("Using filesort");
        assertThat(expirationDiscovery.key()).isEqualTo("idx_enrollment_expiration_cover");
        // Empty/tiny fixtures can make MySQL prefer an ordered covering-index
        // scan. The production invariant here is the selected covering key and
        // absence of filesort; bounded progress is verified by scheduler tests.
        assertThat(expirationDiscovery.accessType()).isIn("range", "index");
        assertThat(expirationDiscovery.extra()).doesNotContain("Using filesort");
        assertThat(leaseReclaim.key()).isEqualTo("idx_expiration_claim_ready");
        assertThat(leaseReclaim.accessType()).isEqualTo("range");
        assertThat(leaseReclaim.extra()).doesNotContain("Using filesort");
        assertThat(creatorRoster.key()).isEqualTo("idx_enrollment_course_list");
        assertThat(creatorRoster.accessType()).isIn("ref", "range");
        assertThat(creatorRoster.extra()).doesNotContain("Using filesort");
        assertThat(filteredCreatorRoster.key()).isEqualTo("idx_enrollment_course_status_list");
        assertThat(filteredCreatorRoster.accessType()).isIn("ref", "range");
        assertThat(filteredCreatorRoster.extra()).doesNotContain("Using filesort");
        assertThat(cleanupClaim.key()).isEqualTo("PRIMARY");
        assertThat(cleanupClaim.accessType()).isEqualTo("range");
        assertThat(cleanupClaim.extra()).doesNotContain("Using filesort");
        assertThat(cleanupEnrollment.key()).isEqualTo("PRIMARY");
        assertThat(cleanupEnrollment.accessType()).isEqualTo("eq_ref");
    }

    @Test
    void courseCreationClaimFailsFastWithoutAnExistingTransaction() {
        assertThatThrownBy(() -> courseCreationGuard.claim(
                9_004L,
                "outside-transaction-key",
                "0".repeat(64),
                Instant.now()
        )).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> courseCreationGuard.complete(
                9_004L,
                "outside-transaction-key",
                1L,
                Instant.now()
        )).isInstanceOf(IllegalTransactionStateException.class);
    }

    private Course createCourse() {
        Instant now = Instant.now();
        return courseCommandService.create(
                9_003L,
                "course-" + UUID.randomUUID(),
                new CourseCommandService.CreateCommand(
                        "Constraint parent",
                        "A valid parent for an invalid enrollment",
                        Money.of("10.00", "USD"),
                        1,
                        now.plusSeconds(3600),
                        now.plusSeconds(7200)
                )
        ).course();
    }

    private ExplainRow explainRow(java.sql.ResultSet resultSet) throws java.sql.SQLException {
        return new ExplainRow(
                resultSet.getString("table"),
                resultSet.getString("key"),
                resultSet.getString("type"),
                resultSet.getString("Extra")
        );
    }

    private record ExplainRow(String table, String key, String accessType, String extra) {
    }
}
