package io.liveklass.enrollment.waitingroom.application;

import io.liveklass.enrollment.waitingroom.domain.WaitingRoomMode;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomSnapshot;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

@Component
public class WaitingRoomRegistry {

    private final Map<Long, WaitingRoomSnapshot> activeRooms = new ConcurrentHashMap<>();
    private final Map<Long, WaitingRoomSnapshot> latestStates = new ConcurrentHashMap<>();
    private final Map<Long, GateObservation> gateObservations = new ConcurrentHashMap<>();
    private final Map<Long, Instant> quarantinedCourses = new ConcurrentHashMap<>();
    private final Map<Long, Long> courseEpochs = new ConcurrentHashMap<>();
    private final Object mutationMonitor = new Object();
    private volatile Instant lastSuccessfulSync;
    private volatile Instant lastFailure;
    private long failureVersion;

    public Optional<WaitingRoomSnapshot> activeSnapshot(long courseId) {
        synchronized (mutationMonitor) {
            if (quarantinedCourses.containsKey(courseId)) {
                return Optional.empty();
            }
            return Optional.ofNullable(activeRooms.get(courseId));
        }
    }

    public Optional<WaitingRoomSnapshot> knownSnapshot(long courseId) {
        return Optional.ofNullable(latestStates.get(courseId));
    }

    public boolean apply(WaitingRoomSnapshot snapshot, long expectedEpoch) {
        Objects.requireNonNull(snapshot, "snapshot must not be null");
        if (expectedEpoch < 0) {
            throw new IllegalArgumentException("expectedEpoch must not be negative");
        }
        if (!observeAuthoritativeGate(snapshot)) {
            return false;
        }
        synchronized (mutationMonitor) {
            WaitingRoomSnapshot current = latestStates.get(snapshot.courseId());
            boolean authoritativeForRecovery = isAtLeastAsRecent(current, snapshot);
            WaitingRoomSnapshot merged = merge(current, snapshot);
            latestStates.put(merged.courseId(), merged);
            long currentEpoch = courseEpochs.getOrDefault(snapshot.courseId(), 0L);
            if (currentEpoch == expectedEpoch && authoritativeForRecovery) {
                quarantinedCourses.remove(snapshot.courseId());
                courseEpochs.put(snapshot.courseId(), Math.incrementExact(currentEpoch));
            }
            if (merged.mode() == WaitingRoomMode.ON
                    && !quarantinedCourses.containsKey(merged.courseId())) {
                activeRooms.put(merged.courseId(), merged);
            } else {
                activeRooms.remove(merged.courseId());
            }
        }
        return true;
    }

    public boolean observeAuthoritativeGate(WaitingRoomSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot must not be null");
        GateObservation current = gateObservations.get(snapshot.courseId());
        if (current != null
                && !current.uncertain()
                && sameControlFingerprint(snapshot, current.highWatermark())) {
            return true;
        }
        AtomicBoolean accepted = new AtomicBoolean();
        gateObservations.compute(snapshot.courseId(), (courseId, observedState) -> {
            WaitingRoomSnapshot highWatermark = observedState == null
                    ? null
                    : observedState.highWatermark();
            if (highWatermark != null && isControlRegression(snapshot, highWatermark)) {
                return observedState;
            }
            accepted.set(true);
            WaitingRoomSnapshot observed = highWatermark != null
                    && sameControlFingerprint(snapshot, highWatermark)
                    ? highWatermark
                    : snapshot;
            return new GateObservation(observed, false);
        });
        return accepted.get();
    }

    public void markGateUncertain(long courseId) {
        if (courseId <= 0) {
            throw new IllegalArgumentException("courseId must be positive");
        }
        gateObservations.compute(
                courseId,
                (ignored, current) -> new GateObservation(
                        current == null ? null : current.highWatermark(),
                        true
                )
        );
    }

    public boolean hasGateObservation(long courseId) {
        return gateObservations.containsKey(courseId);
    }

    public long captureEpoch(long courseId) {
        synchronized (mutationMonitor) {
            return courseEpochs.getOrDefault(courseId, 0L);
        }
    }

    public Map<Long, Long> captureEpochs(Set<Long> courseIds) {
        synchronized (mutationMonitor) {
            Map<Long, Long> epochs = new HashMap<>();
            for (long courseId : courseIds) {
                epochs.put(courseId, courseEpochs.getOrDefault(courseId, 0L));
            }
            return Map.copyOf(epochs);
        }
    }

    public AdminStateDecision adminStateDecision(
            long courseId,
            Instant now,
            Duration expectedSyncInterval
    ) {
        synchronized (mutationMonitor) {
            if (quarantinedCourses.containsKey(courseId)) {
                return AdminStateDecision.unknown();
            }
            WaitingRoomSnapshot snapshot = latestStates.get(courseId);
            if (snapshot != null && snapshot.mode() == WaitingRoomMode.ON) {
                return AdminStateDecision.known(snapshot);
            }
            if (!healthLocked(now, expectedSyncInterval).available()) {
                return AdminStateDecision.unknown();
            }
            return new AdminStateDecision(Optional.ofNullable(snapshot), true);
        }
    }

    public void clear() {
        synchronized (mutationMonitor) {
            activeRooms.clear();
            latestStates.clear();
            gateObservations.clear();
            quarantinedCourses.clear();
            courseEpochs.clear();
            lastSuccessfulSync = null;
            lastFailure = null;
            failureVersion = 0;
        }
    }

    public long failureVersion() {
        synchronized (mutationMonitor) {
            return failureVersion;
        }
    }

    public boolean markSuccessfulSync(Instant now, long expectedFailureVersion) {
        synchronized (mutationMonitor) {
            if (failureVersion != expectedFailureVersion) {
                return false;
            }
            lastSuccessfulSync = now;
            lastFailure = null;
            return true;
        }
    }

    public void markFailure(Instant now) {
        synchronized (mutationMonitor) {
            failureVersion++;
            lastFailure = now;
        }
    }

    void quarantine(long courseId, Instant now) {
        if (courseId <= 0) {
            throw new IllegalArgumentException("courseId must be positive");
        }
        synchronized (mutationMonitor) {
            long currentEpoch = courseEpochs.getOrDefault(courseId, 0L);
            quarantineLocked(courseId, currentEpoch, now);
        }
    }

    public boolean quarantine(long courseId, long expectedEpoch, Instant now) {
        if (courseId <= 0) {
            throw new IllegalArgumentException("courseId must be positive");
        }
        if (expectedEpoch < 0) {
            throw new IllegalArgumentException("expectedEpoch must not be negative");
        }
        synchronized (mutationMonitor) {
            long currentEpoch = courseEpochs.getOrDefault(courseId, 0L);
            if (currentEpoch != expectedEpoch) {
                return false;
            }
            quarantineLocked(courseId, currentEpoch, now);
            return true;
        }
    }

    private void quarantineLocked(long courseId, long currentEpoch, Instant now) {
        courseEpochs.put(courseId, Math.incrementExact(currentEpoch));
        quarantinedCourses.put(courseId, Objects.requireNonNull(now));
        activeRooms.remove(courseId);
    }

    public boolean isQuarantined(long courseId) {
        return quarantinedCourses.containsKey(courseId);
    }

    public boolean isInitialized() {
        return lastSuccessfulSync != null;
    }

    public double successfulSyncAgeSeconds(Instant now) {
        Instant successful = lastSuccessfulSync;
        if (successful == null) {
            return Double.NaN;
        }
        return Duration.between(successful, now).toMillis() / 1_000.0;
    }

    public int activeRoomCount() {
        return activeRooms.size();
    }

    public Set<Long> activeCourseIds() {
        return Set.copyOf(activeRooms.keySet());
    }

    private WaitingRoomSnapshot merge(
            WaitingRoomSnapshot current,
            WaitingRoomSnapshot incoming
    ) {
        if (current == null) {
            return incoming;
        }
        int revisionOrder = Long.compare(incoming.policyRevision(), current.policyRevision());
        if (revisionOrder > 0) {
            return incoming;
        }
        if (revisionOrder < 0) {
            return current;
        }
        if (incoming.generation() > current.generation()) {
            return incoming;
        }
        if (incoming.generation() < current.generation()) {
            return current;
        }
        if (incoming.mode() != current.mode()) {
            return incoming.mode() == WaitingRoomMode.ON ? incoming : current;
        }
        if (incoming.mode() == WaitingRoomMode.OFF) {
            return incoming.updatedAt().isAfter(current.updatedAt()) ? incoming : current;
        }

        long issued = Math.max(current.issuedNumber(), incoming.issuedNumber());
        long serving = Math.max(current.servingNumber(), incoming.servingNumber());
        Instant updatedAt = current.updatedAt().isAfter(incoming.updatedAt())
                ? current.updatedAt()
                : incoming.updatedAt();
        if (issued == current.issuedNumber()
                && serving == current.servingNumber()
                && updatedAt.equals(current.updatedAt())) {
            return current;
        }
        return new WaitingRoomSnapshot(
                current.courseId(),
                current.mode(),
                current.automaticMode(),
                current.manualOverride(),
                current.generation(),
                current.policyRevision(),
                issued,
                serving,
                current.admissionRatePerSecond(),
                current.burstCapacity(),
                current.reentryWindowSeconds(),
                current.activatedAt(),
                updatedAt
        );
    }

    private boolean isControlRegression(
            WaitingRoomSnapshot incoming,
            WaitingRoomSnapshot highWatermark
    ) {
        if (incoming.policyRevision() < highWatermark.policyRevision()
                || incoming.generation() < highWatermark.generation()) {
            return true;
        }
        if (incoming.policyRevision() == highWatermark.policyRevision()
                && incoming.generation() != highWatermark.generation()) {
            return true;
        }
        if (incoming.policyRevision() == highWatermark.policyRevision()
                && !sameControlFingerprint(incoming, highWatermark)) {
            return true;
        }
        return incoming.generation() == highWatermark.generation()
                && highWatermark.mode() == WaitingRoomMode.OFF
                && incoming.mode() == WaitingRoomMode.ON;
    }

    private boolean sameControlFingerprint(
            WaitingRoomSnapshot left,
            WaitingRoomSnapshot right
    ) {
        return left.policyRevision() == right.policyRevision()
                && left.generation() == right.generation()
                && left.mode() == right.mode()
                && left.automaticMode() == right.automaticMode()
                && left.manualOverride() == right.manualOverride()
                && left.admissionRatePerSecond() == right.admissionRatePerSecond()
                && left.burstCapacity() == right.burstCapacity()
                && left.reentryWindowSeconds() == right.reentryWindowSeconds()
                && Objects.equals(left.activatedAt(), right.activatedAt());
    }

    private boolean isAtLeastAsRecent(
            WaitingRoomSnapshot current,
            WaitingRoomSnapshot incoming
    ) {
        if (current == null) {
            return true;
        }
        int revisionOrder = Long.compare(incoming.policyRevision(), current.policyRevision());
        if (revisionOrder != 0) {
            return revisionOrder > 0;
        }
        int generationOrder = Long.compare(incoming.generation(), current.generation());
        if (generationOrder != 0) {
            return generationOrder > 0;
        }
        if (incoming.mode() != current.mode()
                || incoming.automaticMode() != current.automaticMode()
                || incoming.manualOverride() != current.manualOverride()
                || incoming.admissionRatePerSecond() != current.admissionRatePerSecond()
                || incoming.burstCapacity() != current.burstCapacity()
                || incoming.reentryWindowSeconds() != current.reentryWindowSeconds()
                || !Objects.equals(incoming.activatedAt(), current.activatedAt())) {
            return false;
        }
        if (incoming.mode() == WaitingRoomMode.ON
                && (incoming.issuedNumber() < current.issuedNumber()
                || incoming.servingNumber() < current.servingNumber())) {
            return false;
        }
        return !incoming.updatedAt().isBefore(current.updatedAt());
    }

    public long totalNotYetEligibleCount() {
        return activeRooms.values().stream()
                .mapToLong(WaitingRoomSnapshot::notYetEligibleCount)
                .sum();
    }

    public RegistryHealth health(Instant now, Duration expectedSyncInterval) {
        synchronized (mutationMonitor) {
            return healthLocked(now, expectedSyncInterval);
        }
    }

    private RegistryHealth healthLocked(Instant now, Duration expectedSyncInterval) {
        Instant successful = lastSuccessfulSync;
        Duration successfulSyncAge = successful == null
                ? null
                : Duration.between(successful, now);
        boolean stale = successfulSyncAge == null
                || successfulSyncAge.isNegative()
                || successfulSyncAge.compareTo(expectedSyncInterval.multipliedBy(3)) > 0;
        Instant failure = lastFailure;
        boolean available = !stale && failure == null;
        return new RegistryHealth(available, stale, successful, failure, activeRooms.size());
    }

    public record AdminStateDecision(
            Optional<WaitingRoomSnapshot> snapshot,
            boolean stateKnown
    ) {

        public AdminStateDecision {
            snapshot = Objects.requireNonNull(snapshot, "snapshot must not be null");
            if (!stateKnown && snapshot.isPresent()) {
                throw new IllegalArgumentException("An unknown admin state cannot expose a snapshot");
            }
        }

        static AdminStateDecision known(WaitingRoomSnapshot snapshot) {
            return new AdminStateDecision(Optional.of(Objects.requireNonNull(snapshot)), true);
        }

        static AdminStateDecision unknown() {
            return new AdminStateDecision(Optional.empty(), false);
        }
    }

    private record GateObservation(
            WaitingRoomSnapshot highWatermark,
            boolean uncertain
    ) {
    }

    public record RegistryHealth(
            boolean available,
            boolean stale,
            Instant lastSuccessfulSync,
            Instant lastFailure,
            int activeRoomCount
    ) {
    }
}
