package io.liveklass.enrollment.waitingroom.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.liveklass.enrollment.support.MySqlIntegrationTest;
import io.liveklass.enrollment.waitingroom.application.port.WaitingRoomStore;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomAdmissionAttempt;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomJoin;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomManualOverride;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomMode;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomSnapshot;
import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.ClusterSlotHashUtil;
import org.springframework.data.redis.core.script.DefaultRedisScript;

class RedisWaitingRoomStoreIntegrationTest extends MySqlIntegrationTest {

    private static final DefaultRedisScript<String> REDIS_TIME_SCRIPT =
            new DefaultRedisScript<>("""
                    local value = redis.call('TIME')
                    return table.concat({value[1], value[2]}, '|')
                    """, String.class);

    @Autowired
    private WaitingRoomStore store;

    @Autowired
    private RedisWaitingRoomStore redisStore;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @BeforeEach
    void clearRedis() {
        try (RedisConnection connection = redisTemplate.getConnectionFactory().getConnection()) {
            connection.serverCommands().flushAll();
        }
    }

    @Test
    void advancesTheServingWatermarkOncePerSecondByTheConfiguredRate() {
        long courseId = 71_001L;
        Instant beforeActivation = Instant.now();
        WaitingRoomSnapshot activated = forceOn(courseId, 2, 2, 20);

        for (int index = 0; index < 10; index++) {
            store.issue(courseId);
        }

        String stateKey = keyEndingWith(
                redisTemplate.keys("liveklass:waiting-room:*"),
                ":course:" + courseId + ":state"
        );
        redisTemplate.opsForHash().put(
                stateKey,
                "last_tick_second",
                Long.toString(Instant.now().minusSeconds(10).getEpochSecond())
        );
        WaitingRoomSnapshot first = store.tick(courseId);
        redisTemplate.opsForHash().put(
                stateKey,
                "last_tick_second",
                Long.toString(Instant.now().plusSeconds(60).getEpochSecond())
        );
        WaitingRoomSnapshot duplicateTick = store.tick(courseId);
        redisTemplate.opsForHash().put(
                stateKey,
                "last_tick_second",
                Long.toString(Instant.now().minusSeconds(1).getEpochSecond())
        );
        WaitingRoomSnapshot second = store.tick(courseId);

        assertThat(activated.mode()).isEqualTo(WaitingRoomMode.ON);
        assertThat(activated.activatedAt())
                .isBetween(beforeActivation.minusSeconds(1), Instant.now().plusSeconds(1));
        assertThat(first.servingNumber()).isEqualTo(2);
        assertThat(duplicateTick.servingNumber()).isEqualTo(2);
        assertThat(second.servingNumber()).isEqualTo(4);
        assertThat(second.issuedNumber()).isEqualTo(10);
        assertThat(second.notYetEligibleCount()).isEqualTo(6);
    }

    @Test
    void issuesUniqueMonotonicNumbersUnderConcurrency() throws Exception {
        long courseId = 71_002L;
        forceOn(courseId, 20, 20, 30);

        int requestCount = 200;
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Long>> futures = new ArrayList<>();
            for (int index = 0; index < requestCount; index++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return store.issue(courseId).queueNumber();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            Set<Long> numbers = new HashSet<>();
            for (Future<Long> future : futures) {
                numbers.add(future.get(10, TimeUnit.SECONDS));
            }
            assertThat(numbers).hasSize(requestCount);
            assertThat(numbers).contains(1L, (long) requestCount);
            assertThat(store.find(courseId).orElseThrow().issuedNumber()).isEqualTo(requestCount);
        }
    }

    @Test
    void limitsDelayedEligibleTicketsToOneSecondAdmissionBurstUnderConcurrency()
            throws Exception {
        long courseId = 71_005L;
        WaitingRoomSnapshot activated = forceOn(courseId, 20, 20, 30);
        int requestCount = 200;
        List<WaitingRoomJoin> joins = new ArrayList<>();
        for (int index = 0; index < requestCount; index++) {
            joins.add(store.issue(courseId));
        }

        String stateKey = keyEndingWith(
                redisTemplate.keys("liveklass:waiting-room:*"),
                ":course:" + courseId + ":state"
        );
        redisTemplate.opsForHash().put(stateKey, "serving", Integer.toString(requestCount));
        redisTemplate.opsForHash().put(stateKey, "admission_credit_units", "20000000");
        redisTemplate.opsForHash().put(
                stateKey,
                "admission_refill_us",
                Long.toString(Math.addExact(redisMicroseconds(), 60_000_000L))
        );

        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        Set<Long> admittedQueueNumbers = new HashSet<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (WaitingRoomJoin join : joins) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    WaitingRoomAdmissionAttempt attempt = store.tryAdmit(
                            courseId,
                            activated.generation(),
                            join.queueNumber()
                    );
                    return attempt.admitted();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            int admittedCount = 0;
            for (int index = 0; index < futures.size(); index++) {
                if (futures.get(index).get(10, TimeUnit.SECONDS)) {
                    admittedCount++;
                    admittedQueueNumbers.add(joins.get(index).queueNumber());
                }
            }
            assertThat(admittedCount).isEqualTo(20);
        }

        assertThat(redisTemplate.opsForHash().get(stateKey, "admission_credit_units"))
                .isEqualTo("0");

        for (long queueNumber : admittedQueueNumbers) {
            assertThat(store.tryAdmit(courseId, activated.generation(), queueNumber).admitted())
                    .isTrue();
        }
        long neverGranted = joins.stream()
                .mapToLong(WaitingRoomJoin::queueNumber)
                .filter(queueNumber -> !admittedQueueNumbers.contains(queueNumber))
                .findFirst()
                .orElseThrow();
        assertThat(store.tryAdmit(courseId, activated.generation(), neverGranted).admitted())
                .isFalse();
        assertThat(redisTemplate.opsForHash().get(stateKey, "admission_credit_units"))
                .isEqualTo("0");
        Set<String> grantKeys = redisTemplate.keys(
                "liveklass:waiting-room:*:course:" + courseId + ":grant:*"
        );
        assertThat(grantKeys).hasSize(20);
        assertThat(grantKeys)
                .allMatch(key -> ClusterSlotHashUtil.calculateSlot(key)
                        == ClusterSlotHashUtil.calculateSlot(stateKey));
    }

    @Test
    void refillsLowRateAdmissionCreditContinuouslyWithoutABoundaryBurst() {
        long courseId = 71_006L;
        WaitingRoomSnapshot activated = forceOn(courseId, 1, 1, 20);
        WaitingRoomJoin first = store.issue(courseId);
        WaitingRoomJoin second = store.issue(courseId);
        String stateKey = keyEndingWith(
                redisTemplate.keys("liveklass:waiting-room:*"),
                ":course:" + courseId + ":state"
        );
        redisTemplate.opsForHash().put(stateKey, "serving", "2");
        redisTemplate.opsForHash().put(stateKey, "admission_credit_units", "1000000");
        redisTemplate.opsForHash().put(
                stateKey,
                "admission_refill_us",
                Long.toString(Math.addExact(redisMicroseconds(), 60_000_000L))
        );

        assertThat(store.tryAdmit(
                courseId,
                activated.generation(),
                first.queueNumber()
        ).admitted()).isTrue();
        assertThat(store.tryAdmit(
                courseId,
                activated.generation(),
                second.queueNumber()
        ).admitted()).isFalse();

        redisTemplate.opsForHash().put(stateKey, "admission_credit_units", "0");
        redisTemplate.opsForHash().put(
                stateKey,
                "admission_refill_us",
                Long.toString(Math.subtractExact(redisMicroseconds(), 900_000L))
        );
        assertThat(store.tryAdmit(
                courseId,
                activated.generation(),
                second.queueNumber()
        ).admitted()).isFalse();

        redisTemplate.opsForHash().put(stateKey, "admission_credit_units", "0");
        redisTemplate.opsForHash().put(
                stateKey,
                "admission_refill_us",
                Long.toString(Math.subtractExact(redisMicroseconds(), 1_100_000L))
        );
        assertThat(store.tryAdmit(
                courseId,
                activated.generation(),
                second.queueNumber()
        ).admitted()).isTrue();
    }

    @Test
    void chargesOneAdmissionForConcurrentRetriesOfTheSameTicket() throws Exception {
        long courseId = 71_007L;
        WaitingRoomSnapshot activated = forceOn(courseId, 1, 1, 20);
        WaitingRoomJoin join = store.issue(courseId);
        String stateKey = keyEndingWith(
                redisTemplate.keys("liveklass:waiting-room:*"),
                ":course:" + courseId + ":state"
        );
        redisTemplate.opsForHash().put(stateKey, "serving", "1");
        redisTemplate.opsForHash().put(stateKey, "admission_credit_units", "1000000");
        redisTemplate.opsForHash().put(
                stateKey,
                "admission_refill_us",
                Long.toString(Math.addExact(redisMicroseconds(), 60_000_000L))
        );

        int requestCount = 50;
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<WaitingRoomAdmissionAttempt>> futures = new ArrayList<>();
            for (int index = 0; index < requestCount; index++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return store.tryAdmit(
                            courseId,
                            activated.generation(),
                            join.queueNumber()
                    );
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Duration> admissionTtls = new ArrayList<>();
            int newGrantCount = 0;
            for (Future<WaitingRoomAdmissionAttempt> future : futures) {
                WaitingRoomAdmissionAttempt attempt = future.get(10, TimeUnit.SECONDS);
                assertThat(attempt.admitted()).isTrue();
                admissionTtls.add(attempt.admissionTtl());
                if (attempt.newlyGranted()) {
                    newGrantCount++;
                }
            }
            assertThat(admissionTtls)
                    .allMatch(ttl -> !ttl.isNegative() && !ttl.isZero())
                    .allMatch(ttl -> ttl.compareTo(Duration.ofSeconds(20)) <= 0);
            assertThat(newGrantCount).isEqualTo(1);
        }

        assertThat(redisTemplate.opsForHash().get(stateKey, "admission_credit_units"))
                .isEqualTo("0");
        assertThat(redisTemplate.keys(
                "liveklass:waiting-room:*:course:" + courseId + ":grant:*"
        )).hasSize(1);
    }

    @Test
    void treatsAGrantThatExpiresDuringTheRedisRoundTripAsANonAdmittedRetry() {
        String oneMillisecondGrant = String.join(
                "|",
                "GRANTED",
                "ON",
                "ON",
                "FORCE_ON",
                "1",
                "1",
                "1",
                "1",
                "1",
                "1",
                "1",
                "1700000000",
                "1700000000",
                "1",
                "1700000000000"
        );

        WaitingRoomAdmissionAttempt attempt = redisStore.parseAdmissionAttempt(
                73_405L,
                oneMillisecondGrant,
                TimeUnit.MILLISECONDS.toNanos(2)
        );

        assertThat(attempt.admitted()).isFalse();
        assertThat(attempt.newlyGranted()).isFalse();
        assertThat(attempt.admissionIssuedAt()).isNull();
        assertThat(attempt.admissionTtl()).isNull();
    }

    @Test
    void resetsAdmissionCreditOnlyWhenTheEffectivePolicyChanges() {
        long courseId = 71_008L;
        WaitingRoomSnapshot activated = forceOn(courseId, 20, 20, 30);
        String stateKey = keyEndingWith(
                redisTemplate.keys("liveklass:waiting-room:*"),
                ":course:" + courseId + ":state"
        );
        assertThat(redisTemplate.opsForHash().get(stateKey, "admission_credit_units"))
                .isEqualTo("0");
        redisTemplate.opsForHash().put(stateKey, "admission_credit_units", "123456");

        WaitingRoomSnapshot replayed = forceOn(courseId, 20, 20, 30);
        assertThat(replayed.policyRevision()).isEqualTo(activated.policyRevision());
        assertThat(redisTemplate.opsForHash().get(stateKey, "admission_credit_units"))
                .isEqualTo("123456");

        WaitingRoomSnapshot changed = forceOn(courseId, 10, 10, 30);
        assertThat(changed.generation()).isEqualTo(activated.generation());
        assertThat(changed.policyRevision()).isEqualTo(activated.policyRevision() + 1);
        assertThat(redisTemplate.opsForHash().get(stateKey, "admission_credit_units"))
                .isEqualTo("0");
    }

    @Test
    void usesANewGenerationAfterDisableAndReactivation() {
        long courseId = 71_003L;
        WaitingRoomSnapshot first = forceOn(courseId, 20, 20, 30);
        WaitingRoomJoin oldJoin = store.issue(courseId);

        WaitingRoomSnapshot policyReplay = forceOn(courseId, 20, 20, 30);
        WaitingRoomSnapshot disabled = forceOff(courseId);
        WaitingRoomSnapshot reactivated = forceOn(courseId, 20, 20, 30);
        WaitingRoomJoin newJoin = store.issue(courseId);

        assertThat(disabled.mode()).isEqualTo(WaitingRoomMode.OFF);
        assertThat(store.activeCourseIds()).containsExactly(courseId);
        assertThat(policyReplay.policyRevision()).isEqualTo(first.policyRevision());
        assertThat(disabled.policyRevision()).isEqualTo(first.policyRevision() + 1);
        assertThat(reactivated.generation()).isEqualTo(first.generation() + 1);
        assertThat(reactivated.policyRevision()).isEqualTo(disabled.policyRevision() + 1);
        assertThat(oldJoin.queueNumber()).isEqualTo(1);
        assertThat(newJoin.queueNumber()).isEqualTo(1);
    }

    @Test
    void manualOverrideWinsUntilItReturnsToAuto() {
        long courseId = 71_012L;
        WaitingRoomSnapshot automaticOn = store.setAutomaticMode(
                courseId,
                WaitingRoomMode.ON,
                20,
                20,
                30
        );
        WaitingRoomSnapshot forcedOff = store.setManualOverride(
                courseId,
                WaitingRoomManualOverride.FORCE_OFF,
                25,
                30,
                45
        );
        WaitingRoomSnapshot automaticOff = store.setAutomaticMode(
                courseId,
                WaitingRoomMode.OFF,
                20,
                20,
                30
        );
        WaitingRoomSnapshot automaticOnAgain = store.setAutomaticMode(
                courseId,
                WaitingRoomMode.ON,
                20,
                20,
                30
        );
        WaitingRoomSnapshot resumedAutomatic = store.setManualOverride(
                courseId,
                WaitingRoomManualOverride.AUTO,
                25,
                30,
                45
        );

        assertThat(automaticOn.mode()).isEqualTo(WaitingRoomMode.ON);
        assertThat(automaticOn.manualOverride()).isEqualTo(WaitingRoomManualOverride.AUTO);
        assertThat(forcedOff.mode()).isEqualTo(WaitingRoomMode.OFF);
        assertThat(forcedOff.automaticMode()).isEqualTo(WaitingRoomMode.ON);
        assertThat(automaticOff.mode()).isEqualTo(WaitingRoomMode.OFF);
        assertThat(automaticOnAgain.mode()).isEqualTo(WaitingRoomMode.OFF);
        assertThat(automaticOnAgain.manualOverride())
                .isEqualTo(WaitingRoomManualOverride.FORCE_OFF);
        assertThat(resumedAutomatic.mode()).isEqualTo(WaitingRoomMode.ON);
        assertThat(resumedAutomatic.automaticMode()).isEqualTo(WaitingRoomMode.ON);
        assertThat(resumedAutomatic.manualOverride())
                .isEqualTo(WaitingRoomManualOverride.AUTO);
        assertThat(resumedAutomatic.generation())
                .isEqualTo(automaticOnAgain.generation() + 1);
        assertThat(resumedAutomatic.admissionRatePerSecond()).isEqualTo(25);
        assertThat(resumedAutomatic.burstCapacity()).isEqualTo(30);
        assertThat(resumedAutomatic.reentryWindowSeconds()).isEqualTo(45);
    }

    @Test
    void colocatesEachCourseStateAndActiveIndexInOneClusterSlot() {
        long firstCourseId = 71_004L;
        long secondCourseId = firstCourseId + 1;
        forceOn(firstCourseId, 20, 20, 30);
        forceOn(secondCourseId, 20, 20, 30);

        Set<String> keys = redisTemplate.keys("liveklass:waiting-room:*");
        String firstState = keyEndingWith(keys, ":course:" + firstCourseId + ":state");
        String firstIndex = keyWithTagAndSuffix(keys, firstState, ":active-courses");
        String firstShadowIndex = keyWithTagAndSuffix(
                keys,
                firstState,
                ":active-courses-shadow"
        );
        String firstFence = keyEndingWith(keys, ":course:" + firstCourseId + ":fence");
        String secondState = keyEndingWith(keys, ":course:" + secondCourseId + ":state");
        String secondIndex = keyWithTagAndSuffix(keys, secondState, ":active-courses");
        String secondShadowIndex = keyWithTagAndSuffix(
                keys,
                secondState,
                ":active-courses-shadow"
        );
        String secondFence = keyEndingWith(keys, ":course:" + secondCourseId + ":fence");

        assertThat(ClusterSlotHashUtil.calculateSlot(firstState))
                .isEqualTo(ClusterSlotHashUtil.calculateSlot(firstIndex));
        assertThat(ClusterSlotHashUtil.calculateSlot(firstState))
                .isEqualTo(ClusterSlotHashUtil.calculateSlot(firstFence));
        assertThat(ClusterSlotHashUtil.calculateSlot(firstState))
                .isEqualTo(ClusterSlotHashUtil.calculateSlot(firstShadowIndex));
        assertThat(ClusterSlotHashUtil.calculateSlot(secondState))
                .isEqualTo(ClusterSlotHashUtil.calculateSlot(secondIndex));
        assertThat(ClusterSlotHashUtil.calculateSlot(secondState))
                .isEqualTo(ClusterSlotHashUtil.calculateSlot(secondFence));
        assertThat(ClusterSlotHashUtil.calculateSlot(secondState))
                .isEqualTo(ClusterSlotHashUtil.calculateSlot(secondShadowIndex));
        assertThat(store.activeCourseIds()).containsExactlyInAnyOrder(firstCourseId, secondCourseId);
        assertThat(redisTemplate.opsForSet().members(firstShadowIndex))
                .contains(Long.toString(firstCourseId));
        assertThat(redisTemplate.opsForSet().members(secondShadowIndex))
                .contains(Long.toString(secondCourseId));
        Map<Long, WaitingRoomSnapshot> snapshots = store.findAll(Set.of(
                firstCourseId,
                secondCourseId,
                secondCourseId + 10_000
        ));
        assertThat(snapshots.keySet()).containsExactlyInAnyOrder(firstCourseId, secondCourseId);
        assertThat(snapshots.get(firstCourseId)).isEqualTo(store.find(firstCourseId).orElseThrow());
    }

    @Test
    void atomicReadsSelfHealEitherActiveIndexAndRemoveStaleOffEntries() {
        long courseId = 71_009L;
        forceOn(courseId, 20, 20, 30);
        Set<String> keys = redisTemplate.keys("liveklass:waiting-room:*");
        String stateKey = keyEndingWith(keys, ":course:" + courseId + ":state");
        String primaryIndex = keyWithTagAndSuffix(keys, stateKey, ":active-courses");
        String shadowIndex = keyWithTagAndSuffix(
                keys,
                stateKey,
                ":active-courses-shadow"
        );

        redisTemplate.opsForSet().remove(primaryIndex, Long.toString(courseId));
        assertThat(redisTemplate.opsForSet().members(primaryIndex))
                .doesNotContain(Long.toString(courseId));
        assertThat(store.activeCourseIds()).contains(courseId);
        assertThat(store.find(courseId)).isPresent();
        assertThat(redisTemplate.opsForSet().members(primaryIndex))
                .contains(Long.toString(courseId));

        redisTemplate.opsForSet().remove(shadowIndex, Long.toString(courseId));
        assertThat(redisTemplate.opsForSet().members(shadowIndex))
                .doesNotContain(Long.toString(courseId));
        assertThat(store.activeCourseIds()).contains(courseId);
        assertThat(store.findAll(Set.of(courseId))).containsKey(courseId);
        assertThat(redisTemplate.opsForSet().members(shadowIndex))
                .contains(Long.toString(courseId));

        forceOff(courseId);
        redisTemplate.opsForSet().add(primaryIndex, Long.toString(courseId));
        redisTemplate.opsForSet().add(shadowIndex, Long.toString(courseId));
        assertThat(store.activeCourseIds()).contains(courseId);
        assertThat(store.find(courseId)).isPresent();
        assertThat(store.activeCourseIds()).doesNotContain(courseId);
        assertThat(redisTemplate.opsForSet().members(shadowIndex))
                .doesNotContain(Long.toString(courseId));
    }

    @Test
    void resolvesTheAuthoritativeGateWithoutMutatingStateFenceOrActiveIndexes() {
        long courseId = 71_010L;
        WaitingRoomSnapshot active = forceOn(courseId, 20, 20, 30);
        Set<String> keys = redisTemplate.keys("liveklass:waiting-room:*");
        String stateKey = keyEndingWith(keys, ":course:" + courseId + ":state");
        String fenceKey = keyEndingWith(keys, ":course:" + courseId + ":fence");
        String primaryIndex = keyWithTagAndSuffix(keys, stateKey, ":active-courses");
        String shadowIndex = keyWithTagAndSuffix(
                keys,
                stateKey,
                ":active-courses-shadow"
        );
        redisTemplate.opsForSet().remove(primaryIndex, Long.toString(courseId));
        redisTemplate.opsForSet().remove(shadowIndex, Long.toString(courseId));
        Map<Object, Object> activeState = Map.copyOf(redisTemplate.opsForHash().entries(stateKey));
        Map<Object, Object> activeFence = Map.copyOf(redisTemplate.opsForHash().entries(fenceKey));

        assertThat(store.resolveGate(courseId)).contains(active);
        assertThat(redisTemplate.opsForHash().entries(stateKey))
                .containsExactlyInAnyOrderEntriesOf(activeState);
        assertThat(redisTemplate.opsForHash().entries(fenceKey))
                .containsExactlyInAnyOrderEntriesOf(activeFence);
        assertThat(redisTemplate.opsForSet().members(primaryIndex))
                .doesNotContain(Long.toString(courseId));
        assertThat(redisTemplate.opsForSet().members(shadowIndex))
                .doesNotContain(Long.toString(courseId));

        WaitingRoomSnapshot off = forceOff(courseId);
        Map<Object, Object> offState = Map.copyOf(redisTemplate.opsForHash().entries(stateKey));
        Map<Object, Object> offFence = Map.copyOf(redisTemplate.opsForHash().entries(fenceKey));
        assertThat(store.resolveGate(courseId)).contains(off);
        assertThat(redisTemplate.opsForHash().entries(stateKey))
                .containsExactlyInAnyOrderEntriesOf(offState);
        assertThat(redisTemplate.opsForHash().entries(fenceKey))
                .containsExactlyInAnyOrderEntriesOf(offFence);

        assertThat(store.resolveGate(courseId + 1)).isEmpty();
    }

    @Test
    void rejectsAMissingGateStateWhenEitherActiveIndexStillReferencesTheCourse() {
        long courseId = 71_011L;
        forceOn(courseId, 20, 20, 30);
        Set<String> keys = redisTemplate.keys("liveklass:waiting-room:*");
        String stateKey = keyEndingWith(keys, ":course:" + courseId + ":state");
        String fenceKey = keyEndingWith(keys, ":course:" + courseId + ":fence");
        String primaryIndex = keyWithTagAndSuffix(keys, stateKey, ":active-courses");
        String shadowIndex = keyWithTagAndSuffix(
                keys,
                stateKey,
                ":active-courses-shadow"
        );
        redisTemplate.delete(stateKey);
        redisTemplate.delete(fenceKey);

        assertThatThrownBy(() -> store.resolveGate(courseId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("invariants");
        assertThat(redisTemplate.opsForSet().members(primaryIndex))
                .contains(Long.toString(courseId));
        assertThat(redisTemplate.opsForSet().members(shadowIndex))
                .contains(Long.toString(courseId));
        assertThat(redisTemplate.hasKey(stateKey)).isFalse();
        assertThat(redisTemplate.hasKey(fenceKey)).isFalse();
    }

    @Test
    void readsMoreThanOneBoundedReconciliationChunk() {
        Set<Long> courseIds = LongStream.range(72_000L, 72_513L)
                .boxed()
                .collect(Collectors.toSet());
        courseIds.forEach(courseId -> forceOn(courseId, 20, 20, 30));

        Map<Long, WaitingRoomSnapshot> snapshots = store.findAll(courseIds);

        assertThat(snapshots).hasSize(courseIds.size());
        assertThat(snapshots.keySet()).containsExactlyInAnyOrderElementsOf(courseIds);
        assertThat(snapshots.values())
                .allMatch(snapshot -> snapshot.mode() == WaitingRoomMode.ON)
                .allMatch(snapshot -> snapshot.policyRevision() > 0)
                .allMatch(snapshot -> snapshot.policyRevision() == snapshot.generation());
    }

    @Test
    void rejectsIncompleteStateInsteadOfSynthesizingASafeOffSnapshot() {
        List<String> requiredFields = List.of(
                "mode",
                "automatic_mode",
                "manual_override",
                "generation",
                "policy_revision",
                "issued",
                "serving",
                "admission_rate_per_second",
                "burst_capacity",
                "reentry_window_seconds",
                "activated_at",
                "updated_at"
        );

        for (int index = 0; index < requiredFields.size(); index++) {
            long courseId = 73_000L + index;
            forceOn(courseId, 20, 20, 30);
            String stateKey = keyEndingWith(
                    redisTemplate.keys("liveklass:waiting-room:*"),
                    ":course:" + courseId + ":state"
            );
            redisTemplate.opsForHash().delete(stateKey, requiredFields.get(index));
            Map<Object, Object> stateBeforeIssue = Map.copyOf(
                    redisTemplate.opsForHash().entries(stateKey)
            );

            assertThatThrownBy(() -> store.issue(courseId))
                    .isInstanceOf(RuntimeException.class);
            assertThat(redisTemplate.opsForHash().entries(stateKey))
                    .containsExactlyInAnyOrderEntriesOf(stateBeforeIssue);
            assertThatThrownBy(() -> store.find(courseId))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("invariants");
            assertThatThrownBy(() -> store.resolveGate(courseId))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("invariants");
            assertThat(store.findAll(Set.of(courseId))).doesNotContainKey(courseId);
        }

        List<String> admissionRuntimeFields = List.of(
                "admission_credit_units",
                "admission_refill_us"
        );
        for (int index = 0; index < admissionRuntimeFields.size(); index++) {
            long courseId = 73_100L + index;
            WaitingRoomSnapshot snapshot = forceOn(courseId, 20, 20, 30);
            WaitingRoomJoin join = store.issue(courseId);
            String stateKey = keyEndingWith(
                    redisTemplate.keys("liveklass:waiting-room:*"),
                    ":course:" + courseId + ":state"
            );
            redisTemplate.opsForHash().delete(stateKey, admissionRuntimeFields.get(index));
            Map<Object, Object> stateBeforeAdmission = Map.copyOf(
                    redisTemplate.opsForHash().entries(stateKey)
            );

            assertThatThrownBy(() -> store.tryAdmit(
                    courseId,
                    snapshot.generation(),
                    join.queueNumber()
            )).isInstanceOf(RuntimeException.class);
            assertThat(redisTemplate.opsForHash().entries(stateKey))
                    .containsExactlyInAnyOrderEntriesOf(stateBeforeAdmission);
            assertThat(redisTemplate.keys(
                    "liveklass:waiting-room:*:course:" + courseId + ":grant:*"
            )).isEmpty();
        }

        List<String> tickRuntimeFields = List.of("last_tick_second");
        for (int index = 0; index < tickRuntimeFields.size(); index++) {
            long courseId = 73_200L + index;
            forceOn(courseId, 20, 20, 30);
            String stateKey = keyEndingWith(
                    redisTemplate.keys("liveklass:waiting-room:*"),
                    ":course:" + courseId + ":state"
            );
            redisTemplate.opsForHash().delete(stateKey, tickRuntimeFields.get(index));
            Map<Object, Object> stateBeforeTick = Map.copyOf(
                    redisTemplate.opsForHash().entries(stateKey)
            );

            assertThatThrownBy(() -> store.tick(courseId))
                    .isInstanceOf(RuntimeException.class);
            assertThat(redisTemplate.opsForHash().entries(stateKey))
                    .containsExactlyInAnyOrderEntriesOf(stateBeforeTick);
        }

        long neverActivatedCourseId = 73_300L;
        long repairFloor = redisMicroseconds();
        WaitingRoomSnapshot off = forceOff(neverActivatedCourseId);
        assertThat(off.mode()).isEqualTo(WaitingRoomMode.OFF);
        assertThat(off.generation()).isGreaterThanOrEqualTo(repairFloor);
        assertThat(off.policyRevision()).isGreaterThan(off.generation());
        assertThat(store.find(neverActivatedCourseId)).contains(off);
    }

    @Test
    void repairsAPartialHashWithAnAtomicOffTombstoneAndPreservesTheFence() {
        long courseId = 73_400L;
        WaitingRoomSnapshot active = forceOn(courseId, 20, 20, 40);
        WaitingRoomJoin oldJoin = store.issue(courseId);
        String stateKey = keyEndingWith(
                redisTemplate.keys("liveklass:waiting-room:*"),
                ":course:" + courseId + ":state"
        );
        String fenceKey = keyEndingWith(
                redisTemplate.keys("liveklass:waiting-room:*"),
                ":course:" + courseId + ":fence"
        );
        redisTemplate.opsForHash().delete(
                stateKey,
                "admission_rate_per_second",
                "admission_refill_us"
        );

        WaitingRoomSnapshot repaired = forceOff(courseId);
        WaitingRoomSnapshot reactivated = forceOn(courseId, 20, 20, 40);

        assertThat(repaired.mode()).isEqualTo(WaitingRoomMode.OFF);
        assertThat(repaired.generation()).isGreaterThan(active.generation());
        assertThat(repaired.policyRevision()).isGreaterThan(active.policyRevision());
        assertThat(redisTemplate.opsForHash().entries(stateKey)).containsKeys(
                "mode",
                "automatic_mode",
                "manual_override",
                "generation",
                "policy_revision",
                "issued",
                "serving",
                "admission_rate_per_second",
                "burst_capacity",
                "reentry_window_seconds",
                "activated_at",
                "updated_at",
                "admission_credit_units",
                "admission_refill_us",
                "last_tick_second"
        );
        assertThat(redisTemplate.opsForHash().get(fenceKey, "generation"))
                .isEqualTo(Long.toString(reactivated.generation()));
        assertThat(reactivated.generation()).isEqualTo(repaired.generation() + 1);
        assertThatThrownBy(() -> store.tryAdmit(
                courseId,
                oldJoin.snapshot().generation(),
                oldJoin.queueNumber()
        )).isInstanceOf(WaitingRoomStore.WaitingRoomStateChangedException.class);
    }

    @Test
    void missingStateOrFenceCannotReactivateAnOldGeneration() {
        long courseId = 73_406L;
        WaitingRoomSnapshot active = forceOn(courseId, 20, 20, 30);
        WaitingRoomJoin oldJoin = store.issue(courseId);
        Set<String> keys = redisTemplate.keys("liveklass:waiting-room:*");
        String stateKey = keyEndingWith(keys, ":course:" + courseId + ":state");
        String fenceKey = keyEndingWith(keys, ":course:" + courseId + ":fence");
        long repairFloor = redisMicroseconds();
        redisTemplate.delete(fenceKey);

        assertThatThrownBy(() -> forceOn(courseId, 20, 20, 30))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("invariants");

        WaitingRoomSnapshot repaired = forceOff(courseId);
        assertThat(repaired.mode()).isEqualTo(WaitingRoomMode.OFF);
        assertThat(repaired.generation()).isGreaterThanOrEqualTo(repairFloor);
        assertThat(repaired.generation()).isGreaterThan(active.generation());
        assertThat(repaired.policyRevision()).isGreaterThan(repaired.generation());
        assertThat(redisTemplate.opsForHash().entries(stateKey)).containsKeys(
                "mode",
                "automatic_mode",
                "manual_override",
                "generation",
                "policy_revision",
                "issued",
                "serving",
                "admission_rate_per_second",
                "burst_capacity",
                "reentry_window_seconds",
                "activated_at",
                "updated_at",
                "admission_credit_units",
                "admission_refill_us",
                "last_tick_second"
        );
        assertThat(redisTemplate.opsForHash().get(fenceKey, "generation"))
                .isEqualTo(Long.toString(repaired.generation()));

        forceOn(courseId, 20, 20, 30);
        assertThatThrownBy(() -> store.tryAdmit(
                courseId,
                oldJoin.snapshot().generation(),
                oldJoin.queueNumber()
        )).isInstanceOf(WaitingRoomStore.WaitingRoomStateChangedException.class);

        long fullyLostCourseId = 73_407L;
        WaitingRoomSnapshot beforeLoss = forceOn(fullyLostCourseId, 20, 20, 30);
        WaitingRoomJoin ticketBeforeLoss = store.issue(fullyLostCourseId);
        Set<String> lossKeys = redisTemplate.keys("liveklass:waiting-room:*");
        redisTemplate.delete(keyEndingWith(
                lossKeys,
                ":course:" + fullyLostCourseId + ":state"
        ));
        redisTemplate.delete(keyEndingWith(
                lossKeys,
                ":course:" + fullyLostCourseId + ":fence"
        ));
        long fullLossRepairFloor = redisMicroseconds();

        WaitingRoomSnapshot fullLossOff = forceOff(fullyLostCourseId);
        WaitingRoomSnapshot afterLoss = forceOn(fullyLostCourseId, 20, 20, 30);

        assertThat(fullLossOff.generation()).isGreaterThanOrEqualTo(fullLossRepairFloor);
        assertThat(fullLossOff.generation()).isGreaterThan(beforeLoss.generation());
        assertThat(afterLoss.generation()).isGreaterThan(fullLossOff.generation());
        assertThatThrownBy(() -> store.tryAdmit(
                fullyLostCourseId,
                ticketBeforeLoss.snapshot().generation(),
                ticketBeforeLoss.queueNumber()
        )).isInstanceOf(WaitingRoomStore.WaitingRoomStateChangedException.class);

        long directReactivationCourseId = 73_408L;
        WaitingRoomSnapshot directBeforeLoss = forceOn(
                directReactivationCourseId,
                20,
                20,
                30
        );
        WaitingRoomJoin directOldTicket = store.issue(directReactivationCourseId);
        Set<String> directLossKeys = redisTemplate.keys("liveklass:waiting-room:*");
        redisTemplate.delete(keyEndingWith(
                directLossKeys,
                ":course:" + directReactivationCourseId + ":state"
        ));
        redisTemplate.delete(keyEndingWith(
                directLossKeys,
                ":course:" + directReactivationCourseId + ":fence"
        ));
        long directRepairFloor = redisMicroseconds();

        WaitingRoomSnapshot directAfterLoss = forceOn(
                directReactivationCourseId,
                20,
                20,
                30
        );

        assertThat(directAfterLoss.generation()).isGreaterThanOrEqualTo(directRepairFloor);
        assertThat(directAfterLoss.generation()).isGreaterThan(directBeforeLoss.generation());
        assertThatThrownBy(() -> store.tryAdmit(
                directReactivationCourseId,
                directOldTicket.snapshot().generation(),
                directOldTicket.queueNumber()
        )).isInstanceOf(WaitingRoomStore.WaitingRoomStateChangedException.class);
    }

    @Test
    void offPreservesTheLatestRedisPolicyWithoutAJavaReadModifyWriteWindow() {
        long courseId = 73_401L;
        forceOn(courseId, 20, 20, 30);
        WaitingRoomSnapshot latest = forceOn(courseId, 30, 30, 30);

        WaitingRoomSnapshot off = forceOff(courseId);

        assertThat(off.admissionRatePerSecond()).isEqualTo(latest.admissionRatePerSecond());
        assertThat(off.reentryWindowSeconds()).isEqualTo(latest.reentryWindowSeconds());
        assertThat(off.policyRevision()).isEqualTo(latest.policyRevision() + 1);
    }

    @Test
    void rejectsOutOfRangeRuntimeStateWithoutMutatingIt() {
        long courseId = 73_402L;
        forceOn(courseId, 20, 20, 30);
        String stateKey = keyEndingWith(
                redisTemplate.keys("liveklass:waiting-room:*"),
                ":course:" + courseId + ":state"
        );
        redisTemplate.opsForHash().put(
                stateKey,
                "admission_rate_per_second",
                "1000001"
        );
        Map<Object, Object> before = Map.copyOf(redisTemplate.opsForHash().entries(stateKey));

        assertThatThrownBy(() -> store.issue(courseId)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> store.tick(courseId)).isInstanceOf(RuntimeException.class);
        assertThat(redisTemplate.opsForHash().entries(stateKey))
                .containsExactlyInAnyOrderEntriesOf(before);
    }

    @Test
    void keepsAnExistingGrantWhenThePolicyShrinksItsReentryWindow() {
        long courseId = 73_403L;
        WaitingRoomSnapshot original = forceOn(courseId, 1, 1, 20);
        WaitingRoomJoin join = store.issue(courseId);
        String stateKey = keyEndingWith(
                redisTemplate.keys("liveklass:waiting-room:*"),
                ":course:" + courseId + ":state"
        );
        redisTemplate.opsForHash().put(stateKey, "serving", "1");
        redisTemplate.opsForHash().put(stateKey, "admission_credit_units", "1000000");
        redisTemplate.opsForHash().put(
                stateKey,
                "admission_refill_us",
                Long.toString(Math.addExact(redisMicroseconds(), 60_000_000L))
        );
        WaitingRoomAdmissionAttempt granted = store.tryAdmit(
                courseId,
                original.generation(),
                join.queueNumber()
        );

        WaitingRoomSnapshot reduced = forceOn(courseId, 20, 20, 1);
        WaitingRoomAdmissionAttempt replayed = store.tryAdmit(
                courseId,
                original.generation(),
                join.queueNumber()
        );

        assertThat(granted.newlyGranted()).isTrue();
        assertThat(reduced.generation()).isEqualTo(original.generation());
        assertThat(reduced.reentryWindowSeconds()).isEqualTo(1);
        assertThat(replayed.admitted()).isTrue();
        assertThat(replayed.newlyGranted()).isFalse();
        assertThat(replayed.snapshot().reentryWindowSeconds()).isEqualTo(1);
        assertThat(replayed.admissionTtl()).isGreaterThan(Duration.ofSeconds(1));
    }

    @Test
    void rejectsAStaleStateWhoseGenerationAndRevisionDoNotMatchTheFence() {
        long courseId = 73_404L;
        WaitingRoomSnapshot first = forceOn(courseId, 20, 20, 30);
        WaitingRoomJoin oldJoin = store.issue(courseId);
        String stateKey = keyEndingWith(
                redisTemplate.keys("liveklass:waiting-room:*"),
                ":course:" + courseId + ":state"
        );
        String fenceKey = keyEndingWith(
                redisTemplate.keys("liveklass:waiting-room:*"),
                ":course:" + courseId + ":fence"
        );
        Map<Object, Object> staleState = Map.copyOf(
                redisTemplate.opsForHash().entries(stateKey)
        );
        forceOff(courseId);
        WaitingRoomSnapshot second = forceOn(courseId, 20, 20, 30);
        redisTemplate.opsForHash().putAll(stateKey, staleState);
        Map<Object, Object> before = Map.copyOf(redisTemplate.opsForHash().entries(stateKey));

        assertThat(second.generation()).isEqualTo(first.generation() + 1);
        assertThat(redisTemplate.opsForHash().get(fenceKey, "generation"))
                .isEqualTo(Long.toString(second.generation()));
        assertThatThrownBy(() -> store.find(courseId))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.resolveGate(courseId))
                .isInstanceOf(IllegalStateException.class);
        assertThat(store.findAll(Set.of(courseId))).doesNotContainKey(courseId);
        assertThatThrownBy(() -> store.issue(courseId))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.tryAdmit(
                courseId,
                first.generation(),
                oldJoin.queueNumber()
        )).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.tick(courseId))
                .isInstanceOf(IllegalStateException.class);
        assertThat(redisTemplate.opsForHash().entries(stateKey))
                .containsExactlyInAnyOrderEntriesOf(before);
    }

    private String keyEndingWith(Set<String> keys, String suffix) {
        return keys.stream()
                .filter(key -> key.endsWith(suffix))
                .findFirst()
                .orElseThrow();
    }

    private String keyWithTagAndSuffix(Set<String> keys, String stateKey, String suffix) {
        String tag = stateKey.substring(stateKey.indexOf('{'), stateKey.indexOf('}') + 1);
        return keys.stream()
                .filter(key -> key.contains(tag) && key.endsWith(suffix))
                .findFirst()
                .orElseThrow();
    }

    private long redisMicroseconds() {
        String response = redisTemplate.execute(REDIS_TIME_SCRIPT, List.of());
        assertThat(response).isNotNull();
        String[] parts = response.split("\\|", -1);
        assertThat(parts).hasSize(2);
        return Math.addExact(
                Math.multiplyExact(Long.parseLong(parts[0]), 1_000_000L),
                Long.parseLong(parts[1])
        );
    }

    private WaitingRoomSnapshot forceOn(
            long courseId,
            int admissionRate,
            int burstCapacity,
            int reentryWindowSeconds
    ) {
        return store.setManualOverride(
                courseId,
                WaitingRoomManualOverride.FORCE_ON,
                admissionRate,
                burstCapacity,
                reentryWindowSeconds
        );
    }

    private WaitingRoomSnapshot forceOff(long courseId) {
        WaitingRoomSnapshot current;
        try {
            current = store.find(courseId).orElse(null);
        } catch (RuntimeException ignored) {
            current = null;
        }
        return store.setManualOverride(
                courseId,
                WaitingRoomManualOverride.FORCE_OFF,
                current == null ? 20 : current.admissionRatePerSecond(),
                current == null ? 20 : current.burstCapacity(),
                current == null ? 30 : current.reentryWindowSeconds()
        );
    }
}
