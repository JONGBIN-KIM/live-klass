package io.liveklass.enrollment.waitingroom.application.port;

import io.liveklass.enrollment.waitingroom.domain.WaitingRoomJoin;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomAdmissionAttempt;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomManualOverride;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomMode;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomSnapshot;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public interface WaitingRoomStore {

    WaitingRoomSnapshot setManualOverride(
            long courseId,
            WaitingRoomManualOverride manualOverride,
            int admissionRatePerSecond,
            int burstCapacity,
            int reentryWindowSeconds
    );

    WaitingRoomSnapshot setAutomaticMode(
            long courseId,
            WaitingRoomMode automaticMode,
            int defaultAdmissionRatePerSecond,
            int defaultBurstCapacity,
            int defaultReentryWindowSeconds
    );

    WaitingRoomJoin issue(long courseId);

    WaitingRoomAdmissionAttempt tryAdmit(
            long courseId,
            long generation,
            long queueNumber
    );

    WaitingRoomSnapshot tick(long courseId);

    Optional<WaitingRoomSnapshot> resolveGate(long courseId);

    Optional<WaitingRoomSnapshot> find(long courseId);

    Map<Long, WaitingRoomSnapshot> findAll(Set<Long> courseIds);

    Set<Long> activeCourseIds();

    final class WaitingRoomStateChangedException extends RuntimeException {

        public WaitingRoomStateChangedException(long courseId) {
            super("Waiting room is no longer active for course " + courseId);
        }
    }
}
