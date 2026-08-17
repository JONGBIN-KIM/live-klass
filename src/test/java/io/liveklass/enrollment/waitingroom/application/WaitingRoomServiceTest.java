package io.liveklass.enrollment.waitingroom.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.times;

import io.liveklass.enrollment.common.config.LiveklassProperties;
import io.liveklass.enrollment.common.error.ErrorCode;
import io.liveklass.enrollment.common.error.ServiceException;
import io.liveklass.enrollment.course.application.CourseQueryService;
import io.liveklass.enrollment.waitingroom.application.port.WaitingRoomStore;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomAdmissionAttempt;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomManualOverride;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomMode;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomSnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;

class WaitingRoomServiceTest {

    private static final Instant NOW = Instant.parse("2026-08-16T00:00:00Z");

    @Test
    void usesAuthoritativeRedisOnBeforeLocalReconciliation() {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        WaitingRoomSnapshot active = snapshot(42, 10, 0);
        when(store.resolveGate(42L)).thenReturn(Optional.of(active));
        WaitingRoomService service = service(registry, store, NOW);

        assertThat(service.activeSnapshot(42)).contains(active);
        assertThat(registry.knownSnapshot(42)).isEmpty();
        verify(store).resolveGate(42L);
    }

    @Test
    void authoritativeRedisOffOverridesAStaleLocalOn() {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        WaitingRoomSnapshot staleOn = snapshot(42, 1, 10, 0);
        WaitingRoomSnapshot authoritativeOff = offSnapshot(42, 2);
        apply(registry, staleOn);
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        when(store.resolveGate(42L)).thenReturn(Optional.of(authoritativeOff));
        WaitingRoomService service = service(registry, store, NOW);

        assertThat(service.activeSnapshot(42)).isEmpty();
        assertThat(registry.activeSnapshot(42)).contains(staleOn);
        verify(store).resolveGate(42L);
    }

    @Test
    void authoritativeRedisOnOverridesAStaleLocalOff() {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        WaitingRoomSnapshot staleOff = offSnapshot(42, 1);
        WaitingRoomSnapshot authoritativeOn = snapshot(42, 2, 2, 10, 0);
        apply(registry, staleOff);
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        when(store.resolveGate(42L)).thenReturn(Optional.of(authoritativeOn));
        WaitingRoomService service = service(registry, store, NOW);

        assertThat(service.activeSnapshot(42)).contains(authoritativeOn);
        assertThat(registry.activeSnapshot(42)).isEmpty();
        verify(store).resolveGate(42L);
    }

    @Test
    void failsClosedOnRedisFailureEvenWithAKnownLocalOnSnapshot() {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        WaitingRoomSnapshot knownOn = snapshot(42, 10, 0);
        apply(registry, knownOn);
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        when(store.resolveGate(42L)).thenThrow(new QueryTimeoutException("Redis timeout"));
        WaitingRoomService service = service(registry, store, NOW);

        assertThatThrownBy(() -> service.activeSnapshot(42))
                .isInstanceOfSatisfying(ServiceException.class, exception ->
                        assertThat(exception.code()).isEqualTo(ErrorCode.WAITING_ROOM_UNAVAILABLE));
        assertThat(service.registryHealth().available()).isFalse();
        assertThat(registry.activeSnapshot(42)).contains(knownOn);
    }

    @Test
    void acceptsOnlyAnUnobservedRedisMissAsOffAndRemembersFailures() {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        when(store.resolveGate(42L)).thenReturn(Optional.empty());
        when(store.resolveGate(43L))
                .thenThrow(new IllegalStateException("invalid state"))
                .thenReturn(Optional.empty());
        when(store.resolveGate(44L))
                .thenThrow(new QueryTimeoutException("Redis timeout"))
                .thenReturn(Optional.empty());
        WaitingRoomService service = service(registry, store, NOW);

        assertThat(service.activeSnapshot(42)).isEmpty();

        apply(registry, snapshot(42, 10, 0));
        assertThatThrownBy(() -> service.activeSnapshot(42))
                .isInstanceOfSatisfying(ServiceException.class, exception ->
                        assertThat(exception.code()).isEqualTo(ErrorCode.WAITING_ROOM_UNAVAILABLE));
        assertThatThrownBy(() -> service.activeSnapshot(43))
                .isInstanceOfSatisfying(ServiceException.class, exception ->
                        assertThat(exception.code()).isEqualTo(ErrorCode.WAITING_ROOM_UNAVAILABLE));
        assertThatThrownBy(() -> service.activeSnapshot(43))
                .isInstanceOfSatisfying(ServiceException.class, exception ->
                        assertThat(exception.code()).isEqualTo(ErrorCode.WAITING_ROOM_UNAVAILABLE));
        assertThatThrownBy(() -> service.activeSnapshot(44))
                .isInstanceOfSatisfying(ServiceException.class, exception ->
                        assertThat(exception.code()).isEqualTo(ErrorCode.WAITING_ROOM_UNAVAILABLE));
        assertThat(service.activeSnapshot(44)).isEmpty();
    }

    @Test
    void rejectsAControlRollbackAndGenerationReuseButAllowsAnEarlierCounterSnapshot() {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        WaitingRoomSnapshot observed = snapshot(42, 2, 10, 0);
        WaitingRoomSnapshot revisionRollback = snapshot(42, 1, 10, 0);
        WaitingRoomSnapshot earlierInFlight = snapshot(42, 2, 9, 0);
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        when(store.resolveGate(42L)).thenReturn(
                Optional.of(observed),
                Optional.of(revisionRollback),
                Optional.of(earlierInFlight)
        );
        WaitingRoomService service = service(registry, store, NOW);

        assertThat(service.activeSnapshot(42)).contains(observed);
        assertThatThrownBy(() -> service.activeSnapshot(42))
                .isInstanceOfSatisfying(ServiceException.class, exception ->
                        assertThat(exception.code()).isEqualTo(ErrorCode.WAITING_ROOM_UNAVAILABLE));
        assertThat(service.activeSnapshot(42)).contains(earlierInFlight);
        assertThat(registry.knownSnapshot(42)).isEmpty();

        WaitingRoomSnapshot observedOff = offSnapshot(43, 2);
        WaitingRoomSnapshot reusedGeneration = snapshot(43, 3, 10, 0);
        when(store.resolveGate(43L)).thenReturn(
                Optional.of(observedOff),
                Optional.of(reusedGeneration)
        );
        assertThat(service.activeSnapshot(43)).isEmpty();
        assertThatThrownBy(() -> service.activeSnapshot(43))
                .isInstanceOfSatisfying(ServiceException.class, exception ->
                        assertThat(exception.code()).isEqualTo(ErrorCode.WAITING_ROOM_UNAVAILABLE));
    }

    @Test
    void adminDecisionNeverCombinesAPreApplyMissWithPostApplyKnownState() throws Exception {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        registry.markSuccessfulSync(NOW, registry.failureVersion());
        registry.markFailure(NOW.plusSeconds(1));
        WaitingRoomSnapshot active = snapshot(42, 10, 0);

        WaitingRoomRegistry.AdminStateDecision before = registry.adminStateDecision(
                42,
                NOW.plusSeconds(2),
                java.time.Duration.ofSeconds(5)
        );
        assertThat(before.stateKnown()).isFalse();
        assertThat(before.snapshot()).isEmpty();

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        WaitingRoomRegistry.AdminStateDecision concurrent;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<WaitingRoomRegistry.AdminStateDecision> read = executor.submit(() -> {
                ready.countDown();
                start.await();
                return registry.adminStateDecision(
                        42,
                        NOW.plusSeconds(2),
                        java.time.Duration.ofSeconds(5)
                );
            });
            Future<?> write = executor.submit(() -> {
                ready.countDown();
                start.await();
                apply(registry, active);
                return null;
            });
            try {
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                start.countDown();
            }
            concurrent = read.get(10, TimeUnit.SECONDS);
            write.get(10, TimeUnit.SECONDS);
        }

        if (concurrent.stateKnown()) {
            assertThat(concurrent.snapshot()).contains(active);
        } else {
            assertThat(concurrent.snapshot()).isEmpty();
        }
        WaitingRoomRegistry.AdminStateDecision after = registry.adminStateDecision(
                42,
                NOW.plusSeconds(2),
                java.time.Duration.ofSeconds(5)
        );
        assertThat(after.stateKnown()).isTrue();
        assertThat(after.snapshot()).contains(active);
    }

    @Test
    void isolatesOneCourseTickFailureFromOtherActiveCourses() {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        registry.markSuccessfulSync(NOW, registry.failureVersion());
        WaitingRoomSnapshot first = snapshot(42, 10, 0);
        WaitingRoomSnapshot second = snapshot(43, 10, 0);
        WaitingRoomSnapshot secondAdvanced = snapshot(43, 10, 1);
        apply(registry, first);
        apply(registry, second);
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        when(store.tick(42L))
                .thenThrow(new IllegalStateException("corrupt state"));
        when(store.tick(43L))
                .thenReturn(secondAdvanced);
        WaitingRoomService service = service(registry, store, NOW);

        service.tickActiveRooms();

        verify(store).tick(42L);
        verify(store).tick(43L);
        assertThat(registry.activeSnapshot(43)).contains(secondAdvanced);
        assertThatThrownBy(() -> service.activeSnapshot(42))
                .isInstanceOf(ServiceException.class);
        assertThat(service.activeSnapshot(99)).isEmpty();
    }

    @Test
    void abortsTheTickCycleAfterTheFirstBackendWideFailure() {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        registry.markSuccessfulSync(NOW, registry.failureVersion());
        apply(registry, snapshot(42, 10, 0));
        apply(registry, snapshot(43, 10, 0));
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        when(store.tick(anyLong())).thenThrow(new QueryTimeoutException("Redis timeout"));
        WaitingRoomService service = service(registry, store, NOW);

        service.tickActiveRooms();

        verify(store, times(1)).tick(anyLong());
        assertThat(service.registryHealth().available()).isFalse();
    }

    @Test
    void keepsANearExpiryAdmissionRetryCourseLocalAndHealthy() {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        registry.markSuccessfulSync(NOW, registry.failureVersion());
        WaitingRoomSnapshot active = snapshot(42, 1, 1);
        apply(registry, active);
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        WaitingRoomAdmissionAttempt retry = new WaitingRoomAdmissionAttempt(
                active,
                false,
                false,
                null,
                null
        );
        when(store.tryAdmit(42L, active.generation(), 1L)).thenReturn(retry);
        WaitingRoomService service = service(registry, store, NOW);

        assertThat(service.tryAdmit(42L, active.generation(), 1L)).isEqualTo(retry);
        assertThat(registry.isQuarantined(42L)).isFalse();
        assertThat(registry.activeSnapshot(42L)).contains(active);
        assertThat(service.registryHealth().available()).isTrue();
    }

    @Test
    void quarantinesAnInvalidCourseWithoutPoisoningHealthyMisses() {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        registry.markSuccessfulSync(NOW, registry.failureVersion());
        WaitingRoomSnapshot recovered = snapshot(42, 10, 0);
        apply(registry, recovered);
        registry.quarantine(42, NOW);
        WaitingRoomService service = service(registry, mock(WaitingRoomStore.class), NOW);

        assertThatThrownBy(() -> service.activeSnapshot(42))
                .isInstanceOfSatisfying(ServiceException.class, exception ->
                        assertThat(exception.code()).isEqualTo(ErrorCode.WAITING_ROOM_UNAVAILABLE));
        assertThat(service.activeSnapshot(99)).isEmpty();
        assertThat(service.adminStateDecision(42).stateKnown()).isFalse();
        assertThat(service.adminStateDecision(99).stateKnown()).isTrue();

        apply(registry, recovered);
        assertThat(registry.activeSnapshot(42)).contains(recovered);
    }

    @Test
    void doesNotLetAReadStartedBeforeQuarantineClearThatQuarantine() throws Exception {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        registry.markSuccessfulSync(NOW, registry.failureVersion());
        apply(registry, snapshot(42, 10, 0));
        WaitingRoomSnapshot delayedSnapshot = snapshot(42, 10, 1);
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        CountDownLatch readStarted = new CountDownLatch(1);
        CountDownLatch allowReadToReturn = new CountDownLatch(1);
        when(store.tick(42L)).thenAnswer(invocation -> {
            readStarted.countDown();
            assertThat(allowReadToReturn.await(10, TimeUnit.SECONDS)).isTrue();
            return delayedSnapshot;
        });
        WaitingRoomService service = service(registry, store, NOW);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> delayedRead = executor.submit(() -> service.tickNow(42));
            assertThat(readStarted.await(10, TimeUnit.SECONDS)).isTrue();
            registry.quarantine(42, NOW.plusSeconds(1));
            allowReadToReturn.countDown();
            delayedRead.get(10, TimeUnit.SECONDS);
        }

        assertThat(registry.isQuarantined(42)).isTrue();
        assertThat(registry.activeSnapshot(42)).isEmpty();
        assertThatThrownBy(() -> service.activeSnapshot(42))
                .isInstanceOfSatisfying(ServiceException.class, exception ->
                        assertThat(exception.code()).isEqualTo(ErrorCode.WAITING_ROOM_UNAVAILABLE));
    }

    @Test
    void letsAValidReadStartedAfterQuarantineRecoverThatCourse() throws Exception {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        registry.markSuccessfulSync(NOW, registry.failureVersion());
        apply(registry, snapshot(42, 10, 0));
        registry.quarantine(42, NOW.plusSeconds(1));
        WaitingRoomSnapshot recoveredSnapshot = snapshot(42, 10, 1);
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        CountDownLatch readStarted = new CountDownLatch(1);
        CountDownLatch allowReadToReturn = new CountDownLatch(1);
        when(store.tick(42L)).thenAnswer(invocation -> {
            readStarted.countDown();
            assertThat(allowReadToReturn.await(10, TimeUnit.SECONDS)).isTrue();
            return recoveredSnapshot;
        });
        WaitingRoomService service = service(registry, store, NOW.plusSeconds(2));

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> recoveringRead = executor.submit(() -> service.tickNow(42));
            assertThat(readStarted.await(10, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> service.activeSnapshot(42))
                    .isInstanceOf(ServiceException.class);
            allowReadToReturn.countDown();
            recoveringRead.get(10, TimeUnit.SECONDS);
        }

        assertThat(registry.isQuarantined(42)).isFalse();
        assertThat(registry.activeSnapshot(42)).contains(recoveredSnapshot);
    }

    @Test
    void doesNotRecoverAQuarantineFromAnOlderPolicyRevision() {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        WaitingRoomSnapshot current = snapshot(42, 2, 20, 10);
        WaitingRoomSnapshot stale = snapshot(42, 1, 10, 5);
        apply(registry, current);
        registry.quarantine(42, NOW.plusSeconds(1));
        long readEpoch = registry.captureEpoch(42);

        registry.apply(stale, readEpoch);

        assertThat(registry.isQuarantined(42)).isTrue();
        assertThat(registry.knownSnapshot(42)).contains(current);
        assertThat(registry.activeSnapshot(42)).isEmpty();
    }

    @Test
    void rejectsAStaleReconciliationSnapshotAfterANewerModeEvent() {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        WaitingRoomSnapshot current = snapshot(42, 2, 20, 10);
        WaitingRoomSnapshot staleOff = new WaitingRoomSnapshot(
                42,
                WaitingRoomMode.OFF,
                WaitingRoomMode.OFF,
                WaitingRoomManualOverride.AUTO,
                1,
                1,
                10,
                5,
                400,
                20,
                20,
                NOW.minusSeconds(30),
                NOW.minusSeconds(1)
        );
        apply(registry, current);
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        when(store.activeCourseIds()).thenReturn(Set.of());
        when(store.findAll(Set.of(42L))).thenReturn(Map.of(42L, staleOff));

        service(registry, store, NOW).reconcileModes();

        assertThat(registry.activeSnapshot(42)).contains(current);
        assertThat(registry.knownSnapshot(42)).contains(current);
    }

    @Test
    void convergesALocalOnlyActiveRoomToTheOffTombstone() {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        apply(registry, snapshot(42, 1, 20, 10));
        WaitingRoomSnapshot off = new WaitingRoomSnapshot(
                42,
                WaitingRoomMode.OFF,
                WaitingRoomMode.OFF,
                WaitingRoomManualOverride.AUTO,
                1,
                2,
                20,
                10,
                400,
                20,
                20,
                NOW.minusSeconds(30),
                NOW
        );
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        when(store.activeCourseIds()).thenReturn(Set.of());
        when(store.findAll(Set.of(42L))).thenReturn(Map.of(42L, off));

        service(registry, store, NOW).reconcileModes();

        assertThat(registry.activeSnapshot(42)).isEmpty();
        assertThat(registry.knownSnapshot(42)).contains(off);
    }

    @Test
    void coldReconciliationRecoversAnActiveCourseFromTheStoreIndexUnion() {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        WaitingRoomSnapshot active = snapshot(42, 10, 0);
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        when(store.activeCourseIds()).thenReturn(Set.of(42L));
        when(store.findAll(Set.of(42L))).thenReturn(Map.of(42L, active));

        WaitingRoomService service = service(registry, store, NOW);
        service.reconcileModes();

        assertThat(service.registryHealth().available()).isTrue();
        assertThat(registry.activeSnapshot(42)).contains(active);
    }

    @Test
    void staleCourseFailureCannotQuarantineANewerSuccessfulRead() throws Exception {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        registry.markSuccessfulSync(NOW, registry.failureVersion());
        apply(registry, snapshot(42, 10, 0));
        WaitingRoomSnapshot advanced = snapshot(42, 10, 1);
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        CountDownLatch staleReadStarted = new CountDownLatch(1);
        CountDownLatch allowStaleFailure = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();
        when(store.tick(42L)).thenAnswer(invocation -> {
            if (attempts.getAndIncrement() == 0) {
                staleReadStarted.countDown();
                assertThat(allowStaleFailure.await(10, TimeUnit.SECONDS)).isTrue();
                throw new IllegalStateException("delayed corrupt read");
            }
            return advanced;
        });
        WaitingRoomService service = service(registry, store, NOW.plusSeconds(1));

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> staleFailure = executor.submit(() -> service.tickNow(42));
            try {
                assertThat(staleReadStarted.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(service.tickNow(42)).contains(advanced);
            } finally {
                allowStaleFailure.countDown();
            }
            staleFailure.get(10, TimeUnit.SECONDS);
        }

        assertThat(registry.isQuarantined(42)).isFalse();
        assertThat(registry.activeSnapshot(42)).contains(advanced);
    }

    @Test
    void mergesRuntimeCountersMonotonicallyWithinOnePolicyRevision() {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        WaitingRoomSnapshot newer = snapshot(42, 3, 20, 10);
        WaitingRoomSnapshot delayed = snapshot(42, 3, 15, 8);

        apply(registry, newer);
        apply(registry, delayed);

        assertThat(registry.activeSnapshot(42)).contains(newer);
    }

    @Test
    void doesNotLetAnOlderReconciliationClearANewerRedisFailure() throws Exception {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        registry.markSuccessfulSync(NOW, registry.failureVersion());
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        CountDownLatch reconciliationStarted = new CountDownLatch(1);
        CountDownLatch allowCompletion = new CountDownLatch(1);
        when(store.activeCourseIds()).thenAnswer(invocation -> {
            reconciliationStarted.countDown();
            assertThat(allowCompletion.await(10, TimeUnit.SECONDS)).isTrue();
            return Set.of();
        });
        when(store.findAll(Set.of())).thenReturn(Map.of());
        WaitingRoomService service = service(registry, store, NOW.plusSeconds(2));

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> reconciliation = executor.submit(service::reconcileModes);
            assertThat(reconciliationStarted.await(10, TimeUnit.SECONDS)).isTrue();
            registry.markFailure(NOW.plusSeconds(3));
            allowCompletion.countDown();
            reconciliation.get(10, TimeUnit.SECONDS);
        }

        assertThat(registry.health(NOW.plusSeconds(4), java.time.Duration.ofSeconds(5)).available())
                .isFalse();
        when(store.resolveGate(999L)).thenReturn(Optional.empty());
        assertThat(service.activeSnapshot(999)).isEmpty();
    }

    @Test
    void keepsAFailureUnavailableEvenWhenItsWallClockTimestampLooksOlder() {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        registry.markSuccessfulSync(NOW, registry.failureVersion());
        registry.markFailure(NOW.minusSeconds(1));
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        WaitingRoomService service = service(registry, store, NOW.plusSeconds(1));

        WaitingRoomRegistry.RegistryHealth health = registry.health(
                NOW.plusSeconds(1),
                java.time.Duration.ofSeconds(5)
        );
        assertThat(health.available()).isFalse();
        assertThat(health.stale()).isFalse();
        when(store.resolveGate(999L)).thenReturn(Optional.empty());
        assertThat(service.activeSnapshot(999)).isEmpty();
    }

    @Test
    void treatsAClockRegressionBeforeTheLastSuccessfulSyncAsStale() {
        WaitingRoomRegistry registry = new WaitingRoomRegistry();
        registry.markSuccessfulSync(NOW, registry.failureVersion());
        WaitingRoomStore store = mock(WaitingRoomStore.class);
        WaitingRoomService service = service(registry, store, NOW.minusSeconds(1));

        WaitingRoomRegistry.RegistryHealth health = registry.health(
                NOW.minusSeconds(1),
                java.time.Duration.ofSeconds(5)
        );
        assertThat(health.available()).isFalse();
        assertThat(health.stale()).isTrue();
        assertThat(registry.successfulSyncAgeSeconds(NOW.minusSeconds(1))).isEqualTo(-1.0);
        when(store.resolveGate(999L)).thenReturn(Optional.empty());
        assertThat(service.activeSnapshot(999)).isEmpty();
    }

    private WaitingRoomSnapshot snapshot(long courseId, long issued, long serving) {
        return snapshot(courseId, 1, issued, serving);
    }

    private void apply(WaitingRoomRegistry registry, WaitingRoomSnapshot snapshot) {
        long courseEpoch = registry.captureEpoch(snapshot.courseId());
        registry.apply(snapshot, courseEpoch);
    }

    private WaitingRoomSnapshot snapshot(
            long courseId,
            long policyRevision,
            long issued,
            long serving
    ) {
        return snapshot(courseId, 1, policyRevision, issued, serving);
    }

    private WaitingRoomSnapshot snapshot(
            long courseId,
            long generation,
            long policyRevision,
            long issued,
            long serving
    ) {
        return new WaitingRoomSnapshot(
                courseId,
                WaitingRoomMode.ON,
                WaitingRoomMode.ON,
                WaitingRoomManualOverride.AUTO,
                generation,
                policyRevision,
                issued,
                serving,
                400,
                20,
                20,
                NOW.minusSeconds(30),
                NOW
        );
    }

    private WaitingRoomSnapshot offSnapshot(long courseId, long policyRevision) {
        return new WaitingRoomSnapshot(
                courseId,
                WaitingRoomMode.OFF,
                WaitingRoomMode.OFF,
                WaitingRoomManualOverride.AUTO,
                1,
                policyRevision,
                10,
                0,
                400,
                20,
                20,
                NOW.minusSeconds(30),
                NOW
        );
    }

    private WaitingRoomService service(
            WaitingRoomRegistry registry,
            WaitingRoomStore store,
            Instant now
    ) {
        LiveklassProperties properties = new LiveklassProperties();
        properties.getWaitingRoom().setEnabled(true);
        return new WaitingRoomService(
                store,
                registry,
                mock(CourseQueryService.class),
                properties,
                Clock.fixed(now, ZoneOffset.UTC),
                new SimpleMeterRegistry()
        );
    }
}
