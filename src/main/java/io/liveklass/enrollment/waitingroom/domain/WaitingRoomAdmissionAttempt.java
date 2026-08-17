package io.liveklass.enrollment.waitingroom.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

public record WaitingRoomAdmissionAttempt(
        WaitingRoomSnapshot snapshot,
        boolean admitted,
        boolean newlyGranted,
        Instant admissionIssuedAt,
        Duration admissionTtl
) {

    public WaitingRoomAdmissionAttempt {
        snapshot = Objects.requireNonNull(snapshot, "snapshot must not be null");
        if (snapshot.mode() != WaitingRoomMode.ON) {
            throw new IllegalArgumentException("An admission attempt requires an active waiting room");
        }
        if (admitted != (admissionIssuedAt != null)
                || admitted != (admissionTtl != null)) {
            throw new IllegalArgumentException(
                    "Only an admitted attempt has Redis-issued admission timing"
            );
        }
        if (admissionTtl != null
                && (admissionTtl.isZero()
                || admissionTtl.isNegative()
                || admissionTtl.compareTo(Duration.ofSeconds(
                        WaitingRoomSnapshot.MAX_REENTRY_WINDOW_SECONDS
                )) > 0)) {
            throw new IllegalArgumentException("Admission TTL is outside the configured window");
        }
        if (newlyGranted && !admitted) {
            throw new IllegalArgumentException("A new grant must be admitted");
        }
    }
}
