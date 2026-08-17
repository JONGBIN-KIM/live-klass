package io.liveklass.enrollment.waitingroom.persistence;

import static io.liveklass.enrollment.waitingroom.persistence.RedisWaitingRoomScripts.ADMIT_SCRIPT;
import static io.liveklass.enrollment.waitingroom.persistence.RedisWaitingRoomScripts.FIND_SCRIPT;
import static io.liveklass.enrollment.waitingroom.persistence.RedisWaitingRoomScripts.ISSUE_SCRIPT;
import static io.liveklass.enrollment.waitingroom.persistence.RedisWaitingRoomScripts.RESOLVE_GATE_SCRIPT;
import static io.liveklass.enrollment.waitingroom.persistence.RedisWaitingRoomScripts.SET_AUTOMATIC_MODE_SCRIPT;
import static io.liveklass.enrollment.waitingroom.persistence.RedisWaitingRoomScripts.SET_MANUAL_OVERRIDE_SCRIPT;
import static io.liveklass.enrollment.waitingroom.persistence.RedisWaitingRoomScripts.TICK_SCRIPT;

import io.liveklass.enrollment.waitingroom.application.port.WaitingRoomStore;
import io.liveklass.enrollment.waitingroom.application.port.WaitingRoomStore.WaitingRoomStateChangedException;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomAdmissionAttempt;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomJoin;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomManualOverride;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomMode;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomSnapshot;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

@Component
public class RedisWaitingRoomStore implements WaitingRoomStore {

    private static final Logger log = LoggerFactory.getLogger(RedisWaitingRoomStore.class);
    static final int ACTIVE_BUCKET_COUNT = 128;
    static final String MODE_EVENT_CHANNEL = "liveklass:waiting-room:mode-events:v2";
    private final StringRedisTemplate redisTemplate;

    public RedisWaitingRoomStore(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public WaitingRoomSnapshot setManualOverride(
            long courseId,
            WaitingRoomManualOverride manualOverride,
            int admissionRatePerSecond,
            int burstCapacity,
            int reentryWindowSeconds
    ) {
        validatePolicy(admissionRatePerSecond, burstCapacity, reentryWindowSeconds);
        String response = redisTemplate.execute(
                SET_MANUAL_OVERRIDE_SCRIPT,
                List.of(
                        stateKey(courseId),
                        activeCoursesKey(courseId),
                        fenceKey(courseId),
                        shadowActiveCoursesKey(courseId)
                ),
                Long.toString(courseId),
                manualOverride.name(),
                Integer.toString(admissionRatePerSecond),
                Integer.toString(burstCapacity),
                Integer.toString(reentryWindowSeconds),
                MODE_EVENT_CHANNEL
        );
        return parseSnapshot(courseId, response);
    }

    @Override
    public WaitingRoomSnapshot setAutomaticMode(
            long courseId,
            WaitingRoomMode automaticMode,
            int defaultAdmissionRatePerSecond,
            int defaultBurstCapacity,
            int defaultReentryWindowSeconds
    ) {
        validatePolicy(
                defaultAdmissionRatePerSecond,
                defaultBurstCapacity,
                defaultReentryWindowSeconds
        );
        String response = redisTemplate.execute(
                SET_AUTOMATIC_MODE_SCRIPT,
                List.of(
                        stateKey(courseId),
                        activeCoursesKey(courseId),
                        fenceKey(courseId),
                        shadowActiveCoursesKey(courseId)
                ),
                Long.toString(courseId),
                automaticMode.name(),
                Integer.toString(defaultAdmissionRatePerSecond),
                Integer.toString(defaultBurstCapacity),
                Integer.toString(defaultReentryWindowSeconds),
                MODE_EVENT_CHANNEL
        );
        return parseSnapshot(courseId, response);
    }

    @Override
    public WaitingRoomJoin issue(long courseId) {
        String response = redisTemplate.execute(
                ISSUE_SCRIPT,
                List.of(
                        stateKey(courseId),
                        fenceKey(courseId),
                        activeCoursesKey(courseId),
                        shadowActiveCoursesKey(courseId)
                ),
                Long.toString(courseId)
        );
        if (response == null || "OFF".equals(response)) {
            throw new WaitingRoomStateChangedException(courseId);
        }
        rejectInvalidScriptState(response);
        String[] parts = split(response, 13);
        WaitingRoomSnapshot snapshot = parseSnapshot(courseId, parts, 0);
        return new WaitingRoomJoin(snapshot, positiveLong(parts[12], "queueNumber"));
    }

    @Override
    public WaitingRoomAdmissionAttempt tryAdmit(
            long courseId,
            long generation,
            long queueNumber
    ) {
        if (generation <= 0 || queueNumber <= 0
                || generation > WaitingRoomSnapshot.MAX_EXACT_REDIS_INTEGER
                || queueNumber > WaitingRoomSnapshot.MAX_EXACT_REDIS_INTEGER) {
            throw new IllegalArgumentException(
                    "generation and queueNumber are outside the supported range"
            );
        }
        long startedAtNanos = System.nanoTime();
        String response = redisTemplate.execute(
                ADMIT_SCRIPT,
                List.of(
                        stateKey(courseId),
                        admissionGrantKey(courseId, generation, queueNumber),
                        fenceKey(courseId),
                        activeCoursesKey(courseId),
                        shadowActiveCoursesKey(courseId)
                ),
                Long.toString(generation),
                Long.toString(queueNumber),
                Long.toString(courseId)
        );
        long elapsedNanos = Math.max(0, System.nanoTime() - startedAtNanos);
        return parseAdmissionAttempt(courseId, response, elapsedNanos);
    }

    WaitingRoomAdmissionAttempt parseAdmissionAttempt(
            long courseId,
            String response,
            long elapsedNanos
    ) {
        if (elapsedNanos < 0) {
            throw new IllegalArgumentException("elapsedNanos must not be negative");
        }
        if (response == null || "CHANGED".equals(response)) {
            throw new WaitingRoomStateChangedException(courseId);
        }
        rejectInvalidScriptState(response);
        String[] parts = split(response, 15);
        boolean admitted = switch (parts[0]) {
            case "GRANTED", "ADMITTED" -> true;
            case "WAIT", "RETRY" -> false;
            default -> throw new IllegalStateException(
                    "Unexpected Redis waiting-room admission result"
            );
        };
        boolean newlyGranted = "GRANTED".equals(parts[0]);
        WaitingRoomSnapshot snapshot = parseSnapshot(courseId, parts, 1);
        Duration admissionTtl = null;
        if (admitted) {
            Optional<Duration> remaining = remainingAdmissionTtl(parts[13], elapsedNanos);
            if (remaining.isPresent()) {
                admissionTtl = remaining.get();
            } else {
                admitted = false;
                newlyGranted = false;
            }
        }
        java.time.Instant admissionIssuedAt = admitted ? instantMillis(parts[14]) : null;
        return new WaitingRoomAdmissionAttempt(
                snapshot,
                admitted,
                newlyGranted,
                admissionIssuedAt,
                admissionTtl
        );
    }

    @Override
    public WaitingRoomSnapshot tick(long courseId) {
        String response = redisTemplate.execute(
                TICK_SCRIPT,
                List.of(
                        stateKey(courseId),
                        activeCoursesKey(courseId),
                        fenceKey(courseId),
                        shadowActiveCoursesKey(courseId)
                ),
                Long.toString(courseId)
        );
        if (response == null || "OFF".equals(response)) {
            throw new WaitingRoomStateChangedException(courseId);
        }
        rejectInvalidScriptState(response);
        return parseSnapshot(courseId, response);
    }

    @Override
    public Optional<WaitingRoomSnapshot> resolveGate(long courseId) {
        String response = redisTemplate.execute(
                RESOLVE_GATE_SCRIPT,
                List.of(
                        stateKey(courseId),
                        fenceKey(courseId),
                        activeCoursesKey(courseId),
                        shadowActiveCoursesKey(courseId)
                ),
                Long.toString(courseId)
        );
        if (response == null) {
            throw new IllegalStateException("Redis waiting-room gate read returned no state");
        }
        if ("MISSING".equals(response)) {
            return Optional.empty();
        }
        rejectInvalidScriptState(response);
        return Optional.of(parseFullSnapshot(courseId, response));
    }

    @Override
    public Optional<WaitingRoomSnapshot> find(long courseId) {
        String response = redisTemplate.execute(
                FIND_SCRIPT,
                List.of(
                        stateKey(courseId),
                        fenceKey(courseId),
                        activeCoursesKey(courseId),
                        shadowActiveCoursesKey(courseId)
                ),
                Long.toString(courseId)
        );
        if (response == null) {
            throw new IllegalStateException("Redis waiting-room read returned no state");
        }
        if ("MISSING".equals(response)) {
            return Optional.empty();
        }
        rejectInvalidScriptState(response);
        return Optional.of(parseFullSnapshot(courseId, response));
    }

    @Override
    public Map<Long, WaitingRoomSnapshot> findAll(Set<Long> courseIds) {
        if (courseIds.isEmpty()) {
            return Map.of();
        }
        List<Long> orderedIds = courseIds.stream()
                .sorted(Comparator.naturalOrder())
                .toList();
        Map<Long, WaitingRoomSnapshot> snapshots = new HashMap<>();
        byte[] findScript = FIND_SCRIPT.getScriptAsString().getBytes(StandardCharsets.UTF_8);
        for (int offset = 0; offset < orderedIds.size(); offset += 512) {
            List<Long> chunk = new ArrayList<>(orderedIds.subList(
                    offset,
                    Math.min(offset + 512, orderedIds.size())
            ));
            List<Object> results = redisTemplate.executePipelined(
                    (RedisCallback<Object>) connection -> {
                        for (long courseId : chunk) {
                            connection.scriptingCommands().eval(
                                    findScript,
                                    ReturnType.VALUE,
                                    4,
                                    redisTemplate.getStringSerializer().serialize(stateKey(courseId)),
                                    redisTemplate.getStringSerializer().serialize(fenceKey(courseId)),
                                    redisTemplate.getStringSerializer().serialize(
                                            activeCoursesKey(courseId)
                                    ),
                                    redisTemplate.getStringSerializer().serialize(
                                            shadowActiveCoursesKey(courseId)
                                    ),
                                    redisTemplate.getStringSerializer().serialize(
                                            Long.toString(courseId)
                                    )
                            );
                        }
                        return null;
                    }
            );
            if (results.size() != chunk.size()) {
                throw new IllegalStateException("Unexpected Redis waiting-room batch size");
            }
            for (int index = 0; index < chunk.size(); index++) {
                Object result = results.get(index);
                String response;
                if (result instanceof String text) {
                    response = text;
                } else if (result instanceof byte[] bytes) {
                    response = new String(bytes, StandardCharsets.UTF_8);
                } else {
                    throw new IllegalStateException("Unexpected Redis waiting-room batch response");
                }
                if ("MISSING".equals(response)) {
                    continue;
                }
                try {
                    rejectInvalidScriptState(response);
                    snapshots.put(chunk.get(index), parseFullSnapshot(
                            chunk.get(index),
                            response
                    ));
                } catch (RuntimeException exception) {
                    log.error(
                            "Ignored invalid Redis waiting-room state during batch read, courseId={}",
                            chunk.get(index),
                            exception
                    );
                    // The missing entry makes the reconciliation unhealthy while valid peers progress.
                }
            }
        }
        return Map.copyOf(snapshots);
    }

    @Override
    public Set<Long> activeCourseIds() {
        List<Object> bucketMembers = redisTemplate.executePipelined((RedisCallback<Object>) connection -> {
            for (int bucket = 0; bucket < ACTIVE_BUCKET_COUNT; bucket++) {
                connection.setCommands().sMembers(
                        redisTemplate.getStringSerializer().serialize(activeCoursesKey(bucket))
                );
                connection.setCommands().sMembers(
                        redisTemplate.getStringSerializer().serialize(
                                shadowActiveCoursesKey(bucket)
                        )
                );
            }
            return null;
        });
        if (bucketMembers.size() != ACTIVE_BUCKET_COUNT * 2) {
            throw new IllegalStateException("Unexpected Redis active-course bucket count");
        }
        Set<Long> courseIds = new HashSet<>();
        for (Object bucketResult : bucketMembers) {
            if (!(bucketResult instanceof Set<?> members)) {
                throw new IllegalStateException("Unexpected Redis active-course bucket response");
            }
            for (Object member : members) {
                courseIds.add(positiveLong(String.valueOf(member), "courseId"));
            }
        }
        return Set.copyOf(courseIds);
    }

    private WaitingRoomSnapshot parseSnapshot(long courseId, String response) {
        if (response == null) {
            throw new IllegalStateException("Redis waiting-room script returned no state");
        }
        rejectInvalidScriptState(response);
        return parseSnapshot(courseId, split(response, 12), 0);
    }

    private WaitingRoomSnapshot parseFullSnapshot(long courseId, String response) {
        String[] parts = split(response, 15);
        WaitingRoomSnapshot snapshot = parseSnapshot(courseId, parts, 0);
        validateRuntimeState(snapshot, parts[12], parts[13], parts[14]);
        return snapshot;
    }

    private void validateRuntimeState(
            WaitingRoomSnapshot snapshot,
            String admissionCreditValue,
            String admissionRefillValue,
            String lastTickValue
    ) {
        long admissionCredit = nonNegativeLong(admissionCreditValue, "admissionCreditUnits");
        positiveLong(admissionRefillValue, "admissionRefillMicroseconds");
        positiveLong(lastTickValue, "lastTickSecond");
        long capacity = Math.multiplyExact(snapshot.burstCapacity(), 1_000_000L);
        if (admissionCredit > capacity) {
            throw new IllegalStateException("Redis waiting-room runtime state violates its bounds");
        }
    }

    private WaitingRoomSnapshot parseSnapshot(long courseId, String[] parts, int offset) {
        WaitingRoomMode mode = WaitingRoomMode.valueOf(parts[offset]);
        WaitingRoomMode automaticMode = WaitingRoomMode.valueOf(parts[offset + 1]);
        WaitingRoomManualOverride manualOverride = WaitingRoomManualOverride.valueOf(
                parts[offset + 2]
        );
        long generation = nonNegativeLong(parts[offset + 3], "generation");
        long policyRevision = nonNegativeLong(parts[offset + 4], "policyRevision");
        long issued = nonNegativeLong(parts[offset + 5], "issuedNumber");
        long serving = nonNegativeLong(parts[offset + 6], "servingNumber");
        int admissionRate = positiveInt(parts[offset + 7], "admissionRatePerSecond");
        int burstCapacity = positiveInt(parts[offset + 8], "burstCapacity");
        int reentryWindow = positiveInt(parts[offset + 9], "reentryWindowSeconds");
        validatePolicy(admissionRate, burstCapacity, reentryWindow);
        java.time.Instant activatedAt = instant(parts[offset + 10]);
        java.time.Instant updatedAt = instant(parts[offset + 11]);
        return new WaitingRoomSnapshot(
                courseId,
                mode,
                automaticMode,
                manualOverride,
                generation,
                policyRevision,
                issued,
                serving,
                admissionRate,
                burstCapacity,
                reentryWindow,
                activatedAt,
                updatedAt
        );
    }

    private String[] split(String response, int expectedSize) {
        String[] values = response.split("\\|", -1);
        if (values.length != expectedSize) {
            throw new IllegalStateException("Unexpected Redis waiting-room response shape");
        }
        return values;
    }

    private long positiveLong(String value, String field) {
        long parsed = nonNegativeLong(value, field);
        if (parsed == 0) {
            throw new IllegalStateException(field + " must be positive");
        }
        return parsed;
    }

    private long nonNegativeLong(String value, String field) {
        try {
            long parsed = Long.parseLong(value);
            if (parsed < 0 || parsed > WaitingRoomSnapshot.MAX_EXACT_REDIS_INTEGER) {
                throw new IllegalStateException(field + " is outside the supported range");
            }
            return parsed;
        } catch (NumberFormatException exception) {
            throw new IllegalStateException(field + " is not an integer", exception);
        }
    }

    private int positiveInt(String value, String field) {
        long parsed = positiveLong(value, field);
        if (parsed > Integer.MAX_VALUE) {
            throw new IllegalStateException(field + " exceeds integer range");
        }
        return (int) parsed;
    }

    private java.time.Instant instant(String epochSecond) {
        long value = nonNegativeLong(epochSecond, "timestamp");
        return value == 0 ? null : java.time.Instant.ofEpochSecond(value);
    }

    private java.time.Instant instantMillis(String epochMillis) {
        return java.time.Instant.ofEpochMilli(positiveLong(epochMillis, "admissionIssuedAtMillis"));
    }

    private Optional<Duration> remainingAdmissionTtl(
            String value,
            long elapsedNanos
    ) {
        long remainingMillis = positiveLong(value, "admissionTtlMillis");
        long maximumMillis = Math.multiplyExact(
                (long) WaitingRoomSnapshot.MAX_REENTRY_WINDOW_SECONDS,
                1_000L
        );
        if (remainingMillis > maximumMillis) {
            throw new IllegalStateException("admissionTtlMillis exceeds the configured window");
        }
        long elapsedMillis = Math.ceilDiv(elapsedNanos, TimeUnit.MILLISECONDS.toNanos(1));
        long conservativeMillis = remainingMillis - elapsedMillis;
        if (conservativeMillis <= 0) {
            return Optional.empty();
        }
        return Optional.of(Duration.ofMillis(conservativeMillis));
    }

    private void rejectInvalidScriptState(String response) {
        if ("INVALID".equals(response)) {
            throw new IllegalStateException("Redis waiting-room state violates its invariants");
        }
    }

    private void validatePolicy(
            int admissionRatePerSecond,
            int burstCapacity,
            int reentryWindowSeconds
    ) {
        if (admissionRatePerSecond <= 0
                || admissionRatePerSecond > WaitingRoomSnapshot.MAX_ADMISSION_RATE_PER_SECOND
                || burstCapacity <= 0
                || burstCapacity > WaitingRoomSnapshot.MAX_BURST_CAPACITY
                || reentryWindowSeconds <= 0
                || reentryWindowSeconds > WaitingRoomSnapshot.MAX_REENTRY_WINDOW_SECONDS) {
            throw new IllegalArgumentException("Waiting-room policy is outside the supported range");
        }
    }

    private String stateKey(long courseId) {
        if (courseId <= 0 || courseId > WaitingRoomSnapshot.MAX_EXACT_REDIS_INTEGER) {
            throw new IllegalArgumentException("courseId is outside the supported range");
        }
        return "liveklass:waiting-room:v2:{" + bucketTag(courseId)
                + "}:course:" + courseId + ":state";
    }

    private String activeCoursesKey(long courseId) {
        if (courseId <= 0 || courseId > WaitingRoomSnapshot.MAX_EXACT_REDIS_INTEGER) {
            throw new IllegalArgumentException("courseId is outside the supported range");
        }
        return activeCoursesKey(bucket(courseId));
    }

    private String shadowActiveCoursesKey(long courseId) {
        if (courseId <= 0 || courseId > WaitingRoomSnapshot.MAX_EXACT_REDIS_INTEGER) {
            throw new IllegalArgumentException("courseId is outside the supported range");
        }
        return shadowActiveCoursesKey(bucket(courseId));
    }

    private String fenceKey(long courseId) {
        if (courseId <= 0 || courseId > WaitingRoomSnapshot.MAX_EXACT_REDIS_INTEGER) {
            throw new IllegalArgumentException("courseId is outside the supported range");
        }
        return "liveklass:waiting-room:v2:{" + bucketTag(courseId)
                + "}:course:" + courseId + ":fence";
    }

    private String admissionGrantKey(long courseId, long generation, long queueNumber) {
        if (courseId <= 0 || generation <= 0 || queueNumber <= 0) {
            throw new IllegalArgumentException(
                    "courseId, generation and queueNumber must be positive"
            );
        }
        return "liveklass:waiting-room:v2:{" + bucketTag(courseId)
                + "}:course:" + courseId
                + ":grant:" + generation + ":" + queueNumber;
    }

    private String activeCoursesKey(int bucket) {
        if (bucket < 0 || bucket >= ACTIVE_BUCKET_COUNT) {
            throw new IllegalArgumentException("waiting-room bucket is outside the supported range");
        }
        return "liveklass:waiting-room:v2:{" + bucketTag(bucket) + "}:active-courses";
    }

    private String shadowActiveCoursesKey(int bucket) {
        if (bucket < 0 || bucket >= ACTIVE_BUCKET_COUNT) {
            throw new IllegalArgumentException("waiting-room bucket is outside the supported range");
        }
        return "liveklass:waiting-room:v2:{" + bucketTag(bucket)
                + "}:active-courses-shadow";
    }

    private String bucketTag(long courseId) {
        return bucketTag(bucket(courseId));
    }

    private String bucketTag(int bucket) {
        return "b%03d".formatted(bucket);
    }

    private int bucket(long courseId) {
        return Math.floorMod(courseId, ACTIVE_BUCKET_COUNT);
    }

}
