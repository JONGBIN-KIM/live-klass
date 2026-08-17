package io.liveklass.enrollment.waitingroom.api;

import io.liveklass.enrollment.course.domain.Course;
import io.liveklass.enrollment.course.domain.CourseStatus;
import io.liveklass.enrollment.waitingroom.application.WaitingRoomRegistry.RegistryHealth;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomManualOverride;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomMode;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomSnapshot;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;

public final class WaitingRoomAdminApiModels {

    private WaitingRoomAdminApiModels() {
    }

    public enum WaitingRoomAdminMode {
        UNKNOWN,
        OFF,
        ON;

        static WaitingRoomAdminMode from(WaitingRoomMode mode) {
            return valueOf(mode.name());
        }
    }

    public record ChangeManualOverrideRequest(
            @NotNull WaitingRoomManualOverride overrideMode,
            @Min(1) @Max(1_000_000) int admissionRatePerSecond,
            @Min(1) @Max(1_000_000) int burstCapacity,
            @Min(1) @Max(3_600) int reentryWindowSeconds
    ) {
    }

    public record ChangeAutomaticModeRequest(
            @NotNull WaitingRoomMode mode
    ) {
    }

    public record WaitingRoomAdminResponse(
            boolean featureEnabled,
            boolean storeAvailable,
            boolean stale,
            Instant observedAt,
            Instant lastSuccessfulSync,
            Instant lastFailure,
            int activeRoomCount,
            String summaryScope,
            List<WaitingRoomCourseResponse> items,
            String nextCursor,
            boolean hasNext
    ) {

        static WaitingRoomAdminResponse from(
                boolean featureEnabled,
                RegistryHealth health,
                Instant observedAt,
                List<WaitingRoomCourseResponse> items,
                String nextCursor,
                boolean hasNext
        ) {
            return new WaitingRoomAdminResponse(
                    featureEnabled,
                    health.available(),
                    health.stale(),
                    observedAt,
                    health.lastSuccessfulSync(),
                    health.lastFailure(),
                    Math.toIntExact(items.stream()
                            .filter(item -> item.mode() == WaitingRoomAdminMode.ON)
                            .count()),
                    "CURRENT_PAGE",
                    List.copyOf(items),
                    nextCursor,
                    hasNext
            );
        }
    }

    public record WaitingRoomCourseResponse(
            long courseId,
            String title,
            CourseStatus courseStatus,
            WaitingRoomAdminMode mode,
            boolean stateKnown,
            WaitingRoomMode automaticMode,
            WaitingRoomManualOverride manualOverride,
            Long generation,
            Long policyRevision,
            Long issuedNumber,
            Long servingNumber,
            Long notYetEligibleCount,
            Integer admissionRatePerSecond,
            Integer burstCapacity,
            Integer reentryWindowSeconds,
            Instant activatedAt,
            Instant updatedAt
    ) {

        static WaitingRoomCourseResponse from(
                Course course,
                WaitingRoomSnapshot snapshot,
                boolean stateKnown,
                int defaultAdmissionRatePerSecond,
                int defaultBurstCapacity,
                int defaultReentryWindowSeconds
        ) {
            if (!stateKnown) {
                return new WaitingRoomCourseResponse(
                        course.id(),
                        course.title(),
                        course.status(),
                        WaitingRoomAdminMode.UNKNOWN,
                        false,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null
                );
            }
            if (snapshot == null) {
                return new WaitingRoomCourseResponse(
                        course.id(),
                        course.title(),
                        course.status(),
                        WaitingRoomAdminMode.OFF,
                        true,
                        WaitingRoomMode.OFF,
                        WaitingRoomManualOverride.AUTO,
                        0L,
                        0L,
                        0L,
                        0L,
                        0L,
                        defaultAdmissionRatePerSecond,
                        defaultBurstCapacity,
                        defaultReentryWindowSeconds,
                        null,
                        null
                );
            }
            if (snapshot.mode() == WaitingRoomMode.OFF) {
                return new WaitingRoomCourseResponse(
                        course.id(),
                        course.title(),
                        course.status(),
                        WaitingRoomAdminMode.OFF,
                        true,
                        snapshot.automaticMode(),
                        snapshot.manualOverride(),
                        snapshot.generation(),
                        snapshot.policyRevision(),
                        0L,
                        0L,
                        0L,
                        snapshot.admissionRatePerSecond(),
                        snapshot.burstCapacity(),
                        snapshot.reentryWindowSeconds(),
                        null,
                        snapshot.updatedAt()
                );
            }
            return new WaitingRoomCourseResponse(
                    course.id(),
                    course.title(),
                    course.status(),
                    WaitingRoomAdminMode.from(snapshot.mode()),
                    true,
                    snapshot.automaticMode(),
                    snapshot.manualOverride(),
                    snapshot.generation(),
                    snapshot.policyRevision(),
                    snapshot.issuedNumber(),
                    snapshot.servingNumber(),
                    snapshot.notYetEligibleCount(),
                    snapshot.admissionRatePerSecond(),
                    snapshot.burstCapacity(),
                    snapshot.reentryWindowSeconds(),
                    snapshot.activatedAt(),
                    snapshot.updatedAt()
            );
        }
    }
}
