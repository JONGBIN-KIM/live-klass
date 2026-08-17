package io.liveklass.enrollment.waitingroom.domain;

import java.time.Instant;
import java.util.Objects;

public record WaitingRoomSnapshot(
        long courseId,
        WaitingRoomMode mode,
        WaitingRoomMode automaticMode,
        WaitingRoomManualOverride manualOverride,
        long generation,
        long policyRevision,
        long issuedNumber,
        long servingNumber,
        int admissionRatePerSecond,
        int burstCapacity,
        int reentryWindowSeconds,
        Instant activatedAt,
        Instant updatedAt
) {

    public static final int MAX_ADMISSION_RATE_PER_SECOND = 1_000_000;
    public static final int MAX_BURST_CAPACITY = 1_000_000;
    public static final int MAX_REENTRY_WINDOW_SECONDS = 3_600;
    public static final long MAX_EXACT_REDIS_INTEGER = 9_007_199_254_740_991L;

    public WaitingRoomSnapshot {
        mode = Objects.requireNonNull(mode, "mode must not be null");
        automaticMode = Objects.requireNonNull(
                automaticMode,
                "automaticMode must not be null"
        );
        manualOverride = Objects.requireNonNull(
                manualOverride,
                "manualOverride must not be null"
        );
        if (mode != manualOverride.resolve(automaticMode)) {
            throw new IllegalArgumentException(
                    "mode must match the automatic mode and manual override"
            );
        }
        if (courseId <= 0 || generation < 0 || policyRevision < 0
                || issuedNumber < 0 || servingNumber < 0
                || generation > MAX_EXACT_REDIS_INTEGER
                || policyRevision > MAX_EXACT_REDIS_INTEGER
                || issuedNumber > MAX_EXACT_REDIS_INTEGER
                || servingNumber > MAX_EXACT_REDIS_INTEGER) {
            throw new IllegalArgumentException(
                    "Waiting-room identifiers and counters are outside the supported range"
            );
        }
        if (servingNumber > issuedNumber) {
            throw new IllegalArgumentException("servingNumber must not exceed issuedNumber");
        }
        if (admissionRatePerSecond <= 0
                || admissionRatePerSecond > MAX_ADMISSION_RATE_PER_SECOND
                || burstCapacity <= 0
                || burstCapacity > MAX_BURST_CAPACITY
                || reentryWindowSeconds <= 0
                || reentryWindowSeconds > MAX_REENTRY_WINDOW_SECONDS) {
            throw new IllegalArgumentException("Waiting-room policy values are outside the supported range");
        }
        if (updatedAt == null) {
            throw new IllegalArgumentException("updatedAt must be present");
        }
        if (mode == WaitingRoomMode.ON
                && (generation == 0 || policyRevision == 0 || activatedAt == null)) {
            throw new IllegalArgumentException(
                    "An active waiting room needs a generation, revision and activation time"
            );
        }
        if (activatedAt != null && activatedAt.isAfter(updatedAt)) {
            throw new IllegalArgumentException("updatedAt must not precede activatedAt");
        }
    }

    public long notYetEligibleCount() {
        return issuedNumber - servingNumber;
    }

    public double admissionsPerSecond() {
        return admissionRatePerSecond;
    }
}
