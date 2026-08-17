package io.liveklass.enrollment.waitingroom.application;

import io.liveklass.enrollment.common.config.LiveklassProperties;
import io.liveklass.enrollment.common.error.ErrorCode;
import io.liveklass.enrollment.common.error.ServiceException;
import io.liveklass.enrollment.common.pagination.CursorSlice;
import io.liveklass.enrollment.course.application.CourseQueryService;
import io.liveklass.enrollment.course.domain.Course;
import io.liveklass.enrollment.course.domain.CourseStatus;
import io.liveklass.enrollment.waitingroom.application.port.WaitingRoomStore;
import io.liveklass.enrollment.waitingroom.application.port.WaitingRoomStore.WaitingRoomStateChangedException;
import io.liveklass.enrollment.waitingroom.application.WaitingRoomRegistry.AdminStateDecision;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomAdmissionAttempt;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomJoin;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomManualOverride;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomMode;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomSnapshot;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

@Service
public class WaitingRoomService {

    private static final Logger log = LoggerFactory.getLogger(WaitingRoomService.class);

    private final WaitingRoomStore store;
    private final WaitingRoomRegistry registry;
    private final CourseQueryService courseQueryService;
    private final LiveklassProperties properties;
    private final Clock clock;
    private final Counter ticketsIssued;
    private final Counter admissions;
    private final Counter admissionThrottled;
    private final Counter waitingResponses;
    private final Counter storeFailures;
    private final Counter policyChanges;
    private final Timer reconciliationTimer;

    public WaitingRoomService(
            WaitingRoomStore store,
            WaitingRoomRegistry registry,
            CourseQueryService courseQueryService,
            LiveklassProperties properties,
            Clock waitingRoomClock,
            MeterRegistry meterRegistry
    ) {
        this.store = store;
        this.registry = registry;
        this.courseQueryService = courseQueryService;
        this.properties = properties;
        this.clock = waitingRoomClock;
        this.ticketsIssued = meterRegistry.counter("liveklass.waiting_room.tickets.issued");
        this.admissions = meterRegistry.counter("liveklass.waiting_room.admissions");
        this.admissionThrottled = meterRegistry.counter(
                "liveklass.waiting_room.admissions.throttled"
        );
        this.waitingResponses = meterRegistry.counter("liveklass.waiting_room.responses.waiting");
        this.storeFailures = meterRegistry.counter("liveklass.waiting_room.store.failures");
        this.policyChanges = meterRegistry.counter("liveklass.waiting_room.policy.changes");
        this.reconciliationTimer = meterRegistry.timer(
                "liveklass.waiting_room.registry.reconciliation.duration"
        );
        Gauge.builder(
                        "liveklass.waiting_room.rooms.active",
                        registry,
                        WaitingRoomRegistry::activeRoomCount
                )
                .description("Waiting rooms currently active in the local mode cache")
                .tag("scope", "local_snapshot")
                .register(meterRegistry);
        Gauge.builder(
                        "liveklass.waiting_room.users.not_yet_eligible",
                        registry,
                        WaitingRoomRegistry::totalNotYetEligibleCount
                )
                .description("Tickets whose queue number has not reached the serving watermark")
                .tag("scope", "local_snapshot")
                .register(meterRegistry);
        Gauge.builder(
                        "liveklass.waiting_room.registry.sync.age",
                        registry,
                        value -> value.successfulSyncAgeSeconds(clock.instant())
                )
                .baseUnit("seconds")
                .description("Age of the last complete Redis waiting-room reconciliation")
                .tag("scope", "local_instance")
                .register(meterRegistry);
    }

    public Optional<WaitingRoomSnapshot> activeSnapshot(long courseId) {
        if (!properties.getWaitingRoom().isEnabled()) {
            return Optional.empty();
        }
        Optional<WaitingRoomSnapshot> authoritative;
        try {
            authoritative = store.resolveGate(courseId);
        } catch (RuntimeException exception) {
            throw gateUnavailable(courseId, exception);
        }
        if (authoritative.isEmpty()) {
            if (registry.hasGateObservation(courseId) || registry.isQuarantined(courseId)) {
                storeFailures.increment();
                log.error(
                        "Authoritative waiting-room state disappeared for a known courseId={}",
                        courseId
                );
                throw courseUnavailable(
                        courseId,
                        "The waiting-room state for this class disappeared"
                );
            }
            return Optional.empty();
        }
        WaitingRoomSnapshot snapshot = authoritative.get();
        if (!registry.observeAuthoritativeGate(snapshot)) {
            storeFailures.increment();
            log.error(
                    "Authoritative waiting-room state regressed below the local high-watermark, courseId={}",
                    courseId
            );
            throw courseUnavailable(
                    courseId,
                    "The waiting-room state for this class regressed"
            );
        }
        return snapshot.mode() == WaitingRoomMode.ON
                ? Optional.of(snapshot)
                : Optional.empty();
    }

    public AdminStateDecision adminStateDecision(long courseId) {
        if (!properties.getWaitingRoom().isEnabled()) {
            return new AdminStateDecision(Optional.empty(), true);
        }
        return registry.adminStateDecision(
                courseId,
                clock.instant(),
                properties.getWaitingRoom().getModeSyncInterval()
        );
    }

    public Optional<WaitingRoomJoin> issueIfStillActive(long courseId) {
        long courseEpoch = registry.captureEpoch(courseId);
        try {
            WaitingRoomJoin join = store.issue(courseId);
            applyMutationSnapshot(join.snapshot(), courseEpoch);
            ticketsIssued.increment();
            return Optional.of(join);
        } catch (WaitingRoomStateChangedException exception) {
            throw resolveIssueRace(courseId);
        } catch (RuntimeException exception) {
            throw unavailable(courseId, "issue a queue ticket", exception, courseEpoch);
        }
    }

    public WaitingRoomAdmissionAttempt tryAdmit(
            long courseId,
            long generation,
            long queueNumber
    ) {
        long courseEpoch = registry.captureEpoch(courseId);
        try {
            WaitingRoomAdmissionAttempt attempt = store.tryAdmit(
                    courseId,
                    generation,
                    queueNumber
            );
            applyMutationSnapshot(attempt.snapshot(), courseEpoch);
            if (attempt.newlyGranted()) {
                admissions.increment();
            } else if (!attempt.admitted()) {
                admissionThrottled.increment();
            }
            return attempt;
        } catch (WaitingRoomStateChangedException exception) {
            throw resolveStateRace(
                    courseId,
                    "The waiting-room mode changed while admission was being granted"
            );
        } catch (RuntimeException exception) {
            throw unavailable(courseId, "grant admission", exception, courseEpoch);
        }
    }

    public ChangeResult setManualOverride(
            long courseId,
            long actorId,
            WaitingRoomManualOverride manualOverride,
            int admissionRatePerSecond,
            int burstCapacity,
            int reentryWindowSeconds
    ) {
        requireEnabled();
        Course course = courseQueryService.getOwned(courseId, actorId);
        if (manualOverride != WaitingRoomManualOverride.FORCE_OFF
                && course.status() != CourseStatus.OPEN) {
            throw new ServiceException(
                    ErrorCode.INVALID_STATE,
                    "An active or automatic waiting room requires an OPEN class"
            );
        }
        long courseEpoch = registry.captureEpoch(courseId);
        try {
            WaitingRoomSnapshot snapshot = store.setManualOverride(
                    courseId,
                    manualOverride,
                    admissionRatePerSecond,
                    burstCapacity,
                    reentryWindowSeconds
            );
            applyMutationSnapshot(snapshot, courseEpoch);
            policyChanges.increment();
            return new ChangeResult(course, snapshot);
        } catch (RuntimeException exception) {
            throw unavailable(
                    courseId,
                    "change the manual waiting-room override",
                    exception,
                    courseEpoch
            );
        }
    }

    public ChangeResult setAutomaticMode(
            long courseId,
            long actorId,
            WaitingRoomMode automaticMode
    ) {
        requireEnabled();
        Course course = courseQueryService.getOwned(courseId, actorId);
        if (automaticMode == WaitingRoomMode.ON && course.status() != CourseStatus.OPEN) {
            throw new ServiceException(
                    ErrorCode.INVALID_STATE,
                    "An automatic waiting room can only be enabled for an OPEN class"
            );
        }
        LiveklassProperties.WaitingRoom configuration = properties.getWaitingRoom();
        int reentryWindowSeconds = Math.toIntExact(
                configuration.getReentryWindowDuration().toSeconds()
        );
        long courseEpoch = registry.captureEpoch(courseId);
        try {
            WaitingRoomSnapshot snapshot = store.setAutomaticMode(
                    courseId,
                    automaticMode,
                    configuration.getDefaultAdmissionRatePerSecond(),
                    configuration.getDefaultBurstCapacity(),
                    reentryWindowSeconds
            );
            applyMutationSnapshot(snapshot, courseEpoch);
            policyChanges.increment();
            return new ChangeResult(course, snapshot);
        } catch (RuntimeException exception) {
            throw unavailable(
                    courseId,
                    "change the automatic waiting-room mode",
                    exception,
                    courseEpoch
            );
        }
    }

    public CursorSlice<Course> listOwnedCourses(
            long actorId,
            String encodedCursor,
            int size
    ) {
        return courseQueryService.listOwned(actorId, encodedCursor, size);
    }

    public WaitingRoomRegistry.RegistryHealth registryHealth() {
        return registry.health(
                clock.instant(),
                properties.getWaitingRoom().getModeSyncInterval()
        );
    }

    public void recordWaitingResponse() {
        waitingResponses.increment();
    }

    public void reconcileModes() {
        if (!properties.getWaitingRoom().isEnabled()) {
            return;
        }
        reconciliationTimer.record(this::doReconcileModes);
    }

    private void doReconcileModes() {
        Instant now = clock.instant();
        long failureVersion = registry.failureVersion();
        try {
            Set<Long> activeCourseIds = store.activeCourseIds();
            Set<Long> candidates = new HashSet<>(activeCourseIds);
            candidates.addAll(registry.activeCourseIds());
            Map<Long, Long> courseEpochs = registry.captureEpochs(candidates);
            Map<Long, WaitingRoomSnapshot> snapshots = store.findAll(candidates);
            for (long courseId : candidates) {
                WaitingRoomSnapshot snapshot = snapshots.get(courseId);
                if (snapshot == null) {
                    registry.quarantine(courseId, courseEpochs.get(courseId), now);
                    storeFailures.increment();
                    log.error(
                            "Waiting-room state is missing or invalid during reconciliation, courseId={}",
                            courseId
                    );
                    continue;
                }
                registry.apply(snapshot, courseEpochs.get(courseId));
            }
            registry.markSuccessfulSync(clock.instant(), failureVersion);
        } catch (RuntimeException exception) {
            registry.markFailure(now);
            storeFailures.increment();
            log.error("Waiting-room refresh failed", exception);
        }
    }

    public void tickActiveRooms() {
        if (!properties.getWaitingRoom().isEnabled()) {
            return;
        }
        Instant now = clock.instant();
        for (long courseId : registry.activeCourseIds()) {
            if (tickOne(courseId, now) == TickResult.ABORT_BACKEND_FAILURE) {
                break;
            }
        }
    }

    public Optional<WaitingRoomSnapshot> tickNow(long courseId) {
        Instant now = clock.instant();
        long courseEpoch = registry.captureEpoch(courseId);
        try {
            WaitingRoomSnapshot snapshot = store.tick(courseId);
            applyMutationSnapshot(snapshot, courseEpoch);
            return registry.activeSnapshot(courseId);
        } catch (WaitingRoomStateChangedException exception) {
            TickResult result = refreshAfterStateChange(courseId, now);
            if (result == TickResult.ABORT_BACKEND_FAILURE) {
                return Optional.empty();
            }
            return registry.activeSnapshot(courseId);
        } catch (DataAccessException exception) {
            markBackendFailure(now, courseId, "tick", exception);
            return Optional.empty();
        } catch (RuntimeException exception) {
            if (isBackendFailure(exception)) {
                markBackendFailure(now, courseId, "tick", exception);
                return Optional.empty();
            }
            registry.quarantine(courseId, courseEpoch, now);
            storeFailures.increment();
            log.error("Waiting-room tick state is invalid, courseId={}", courseId, exception);
            return Optional.empty();
        }
    }

    public LiveklassProperties.WaitingRoom configuration() {
        return properties.getWaitingRoom();
    }

    private TickResult tickOne(long courseId, Instant now) {
        long courseEpoch = registry.captureEpoch(courseId);
        try {
            WaitingRoomSnapshot snapshot = store.tick(courseId);
            applyMutationSnapshot(snapshot, courseEpoch);
            return TickResult.CONTINUE;
        } catch (WaitingRoomStateChangedException exception) {
            return refreshAfterStateChange(courseId, now);
        } catch (DataAccessException exception) {
            markBackendFailure(now, courseId, "tick", exception);
            return TickResult.ABORT_BACKEND_FAILURE;
        } catch (RuntimeException exception) {
            if (isBackendFailure(exception)) {
                markBackendFailure(now, courseId, "tick", exception);
                return TickResult.ABORT_BACKEND_FAILURE;
            }
            registry.quarantine(courseId, courseEpoch, now);
            storeFailures.increment();
            log.error("Waiting-room tick state is invalid, courseId={}", courseId, exception);
            return TickResult.CONTINUE;
        }
    }

    private TickResult refreshAfterStateChange(long courseId, Instant now) {
        long courseEpoch = registry.captureEpoch(courseId);
        try {
            Optional<WaitingRoomSnapshot> snapshot = store.find(courseId);
            if (snapshot.isPresent()) {
                registry.apply(snapshot.get(), courseEpoch);
            } else {
                registry.quarantine(courseId, courseEpoch, now);
                storeFailures.increment();
                log.error("Waiting-room state disappeared, courseId={}", courseId);
                return TickResult.CONTINUE;
            }
            return TickResult.CONTINUE;
        } catch (DataAccessException exception) {
            markBackendFailure(now, courseId, "reconcile a mode change", exception);
            return TickResult.ABORT_BACKEND_FAILURE;
        } catch (RuntimeException exception) {
            if (isBackendFailure(exception)) {
                markBackendFailure(now, courseId, "reconcile a mode change", exception);
                return TickResult.ABORT_BACKEND_FAILURE;
            }
            registry.quarantine(courseId, courseEpoch, now);
            storeFailures.increment();
            log.error("Waiting-room mode state is invalid, courseId={}", courseId, exception);
            return TickResult.CONTINUE;
        }
    }

    private ServiceException resolveIssueRace(long courseId) {
        return resolveStateRace(
                courseId,
                "The waiting-room mode changed while the ticket was being issued"
        );
    }

    private ServiceException resolveStateRace(long courseId, String message) {
        long courseEpoch = registry.captureEpoch(courseId);
        try {
            WaitingRoomSnapshot snapshot = store.find(courseId).orElseThrow(() ->
                    new IllegalStateException("Waiting-room state disappeared")
            );
            registry.apply(snapshot, courseEpoch);
            return new ServiceException(
                    ErrorCode.WAITING_ROOM_UNAVAILABLE,
                    message,
                    Map.of("courseId", courseId),
                    1
            );
        } catch (RuntimeException exception) {
            return unavailable(
                    courseId,
                    "reconcile a queue ticket race",
                    exception,
                    courseEpoch
            );
        }
    }

    private ServiceException unavailable(
            long courseId,
            String action,
            RuntimeException cause,
            long courseEpoch
    ) {
        Instant now = clock.instant();
        if (isBackendFailure(cause)) {
            registry.markFailure(now);
        } else {
            registry.quarantine(courseId, courseEpoch, now);
        }
        storeFailures.increment();
        log.error("Could not {} for courseId={}", action, courseId, cause);
        return new ServiceException(
                ErrorCode.WAITING_ROOM_UNAVAILABLE,
                "The waiting room cannot safely admit this request",
                Map.of("courseId", courseId),
                1
        );
    }

    private ServiceException gateUnavailable(long courseId, RuntimeException cause) {
        Instant now = clock.instant();
        if (isBackendFailure(cause)) {
            registry.markFailure(now);
        } else {
            registry.markGateUncertain(courseId);
        }
        storeFailures.increment();
        log.error("Could not resolve the authoritative waiting-room gate for courseId={}", courseId, cause);
        return new ServiceException(
                ErrorCode.WAITING_ROOM_UNAVAILABLE,
                "The waiting room cannot safely decide whether this request is gated",
                Map.of("courseId", courseId),
                1
        );
    }

    private void applyMutationSnapshot(WaitingRoomSnapshot snapshot, long courseEpoch) {
        if (!registry.apply(snapshot, courseEpoch)) {
            throw new IllegalStateException(
                    "Redis waiting-room mutation regressed below the observed control state"
            );
        }
    }

    private void markBackendFailure(
            Instant now,
            long courseId,
            String action,
            RuntimeException cause
    ) {
        registry.markFailure(now);
        storeFailures.increment();
        log.error("Could not {} waiting room for courseId={}", action, courseId, cause);
    }

    private boolean isBackendFailure(Throwable cause) {
        Throwable current = cause;
        while (current != null) {
            if (current instanceof DataAccessException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private ServiceException courseUnavailable(long courseId, String message) {
        return new ServiceException(
                ErrorCode.WAITING_ROOM_UNAVAILABLE,
                message,
                Map.of("courseId", courseId),
                1
        );
    }

    private void requireEnabled() {
        if (!properties.getWaitingRoom().isEnabled()) {
            throw new ServiceException(
                    ErrorCode.INVALID_STATE,
                    "The waiting-room feature is disabled in this environment"
            );
        }
    }

    public record ChangeResult(Course course, WaitingRoomSnapshot snapshot) {
    }

    private enum TickResult {
        CONTINUE,
        ABORT_BACKEND_FAILURE
    }
}
