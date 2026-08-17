package io.liveklass.enrollment;

import static org.assertj.core.api.Assertions.assertThat;

import io.liveklass.enrollment.support.MySqlIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import io.liveklass.enrollment.waitingroom.application.WaitingRoomRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

class ApplicationContextTest extends MySqlIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private WaitingRoomRegistry waitingRoomRegistry;

    @Test
    void appliesFlywaySchemaAndUsesTheExpectedSessionContract() {
        Integer tableCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*)
                  FROM information_schema.tables
                 WHERE table_schema = DATABASE()
                   AND table_name IN (
                       'course',
                       'enrollment',
                       'course_creation_request',
                       'expiration_job_checkpoint',
                       'expiration_work_claim'
                   )
                """, Integer.class);
        String isolation = jdbcTemplate.queryForObject(
                "SELECT @@transaction_isolation",
                String.class
        );
        String flywayVersion = jdbcTemplate.queryForObject("""
                SELECT version
                  FROM flyway_schema_history
                 WHERE success = TRUE
                 ORDER BY installed_rank DESC
                 LIMIT 1
                """, String.class);
        String timeZone = jdbcTemplate.queryForObject("SELECT @@session.time_zone", String.class);
        LocalDateTime databaseNow = jdbcTemplate.queryForObject(
                "SELECT UTC_TIMESTAMP(6)",
                LocalDateTime.class
        );

        assertThat(tableCount).isEqualTo(5);
        assertThat(flywayVersion).isEqualTo("5");
        assertThat(isolation).isEqualToIgnoringCase("READ-COMMITTED");
        assertThat(timeZone).isIn("+00:00", "UTC");
        assertThat(Duration.between(
                databaseNow.toInstant(ZoneOffset.UTC),
                Instant.now()
        ).abs()).isLessThan(Duration.ofSeconds(5));

        List<String> textColumns = jdbcTemplate.queryForList("""
                SELECT CONCAT(column_name, ':', collation_name)
                  FROM information_schema.columns
                 WHERE table_schema = DATABASE()
                   AND table_name = 'course'
                   AND column_name IN ('title', 'description')
                 ORDER BY column_name
                """, String.class);
        assertThat(textColumns).containsExactly(
                "description:utf8mb4_0900_ai_ci",
                "title:utf8mb4_0900_ai_ci"
        );

        ThreadPoolTaskScheduler waitingRoomTick = applicationContext.getBean(
                "waitingRoomTickTaskScheduler",
                ThreadPoolTaskScheduler.class
        );
        ThreadPoolTaskScheduler waitingRoomReconciliation = applicationContext.getBean(
                "waitingRoomReconciliationTaskScheduler",
                ThreadPoolTaskScheduler.class
        );
        ThreadPoolTaskScheduler expiration = applicationContext.getBean(
                "expirationTaskScheduler",
                ThreadPoolTaskScheduler.class
        );
        ThreadPoolTaskExecutor modeEvents = applicationContext.getBean(
                "waitingRoomModeEventExecutor",
                ThreadPoolTaskExecutor.class
        );
        ThreadPoolTaskExecutor modeSubscription = applicationContext.getBean(
                "waitingRoomModeSubscriptionExecutor",
                ThreadPoolTaskExecutor.class
        );
        assertThat(waitingRoomTick).isNotSameAs(waitingRoomReconciliation);
        assertThat(waitingRoomTick).isNotSameAs(expiration);
        assertThat(waitingRoomReconciliation).isNotSameAs(expiration);
        assertThat(waitingRoomTick.getThreadNamePrefix()).isEqualTo("waiting-room-tick-");
        assertThat(waitingRoomReconciliation.getThreadNamePrefix())
                .isEqualTo("waiting-room-reconcile-");
        assertThat(expiration.getThreadNamePrefix()).isEqualTo("enrollment-expiration-");
        assertThat(modeEvents.getCorePoolSize()).isEqualTo(1);
        assertThat(modeEvents.getMaxPoolSize()).isEqualTo(1);
        assertThat(modeEvents.getThreadNamePrefix()).isEqualTo("waiting-room-mode-event-");
        double droppedBefore = meterRegistry.get("liveklass.waiting_room.mode_events.dropped")
                .counter().count();
        modeEvents.getThreadPoolExecutor().getRejectedExecutionHandler().rejectedExecution(
                () -> { },
                modeEvents.getThreadPoolExecutor()
        );
        assertThat(meterRegistry.get("liveklass.waiting_room.mode_events.dropped")
                .counter().count()).isEqualTo(droppedBefore + 1.0);
        assertThat(waitingRoomRegistry.health(Instant.now(), Duration.ofMinutes(1)).available())
                .isFalse();
        // This context is cached across integration test classes. Restore the
        // synthetic rejection failure so unrelated public-detail tests do not
        // inherit an intentionally unhealthy registry.
        assertThat(waitingRoomRegistry.markSuccessfulSync(
                Instant.now(),
                waitingRoomRegistry.failureVersion()
        )).isTrue();
        assertThat(modeSubscription).isNotSameAs(modeEvents);
        assertThat(modeSubscription.getCorePoolSize()).isEqualTo(1);
        assertThat(modeSubscription.getMaxPoolSize()).isEqualTo(1);
        assertThat(modeSubscription.getThreadNamePrefix())
                .isEqualTo("waiting-room-mode-subscription-");

        HealthIndicator waitingRoomReadiness = applicationContext.getBean(
                "waitingRoomReadiness",
                HealthIndicator.class
        );
        assertThat(waitingRoomReadiness.health().getStatus()).isEqualTo(Status.UP);
    }
}
