package io.liveklass.enrollment.waitingroom.api;

import io.liveklass.enrollment.common.config.LiveklassProperties;
import io.liveklass.enrollment.common.pagination.CursorSlice;
import io.liveklass.enrollment.common.security.AuthenticatedUser;
import io.liveklass.enrollment.course.domain.Course;
import io.liveklass.enrollment.waitingroom.api.WaitingRoomAdminApiModels.ChangeAutomaticModeRequest;
import io.liveklass.enrollment.waitingroom.api.WaitingRoomAdminApiModels.ChangeManualOverrideRequest;
import io.liveklass.enrollment.waitingroom.api.WaitingRoomAdminApiModels.WaitingRoomAdminResponse;
import io.liveklass.enrollment.waitingroom.api.WaitingRoomAdminApiModels.WaitingRoomCourseResponse;
import io.liveklass.enrollment.waitingroom.application.WaitingRoomRegistry.AdminStateDecision;
import io.liveklass.enrollment.waitingroom.application.WaitingRoomRegistry.RegistryHealth;
import io.liveklass.enrollment.waitingroom.application.WaitingRoomService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/v1/admin/waiting-rooms")
public class WaitingRoomAdminController {

    private final WaitingRoomService waitingRoomService;
    private final LiveklassProperties properties;
    private final Clock clock;

    public WaitingRoomAdminController(
            WaitingRoomService waitingRoomService,
            LiveklassProperties properties,
            Clock waitingRoomClock
    ) {
        this.waitingRoomService = waitingRoomService;
        this.properties = properties;
        this.clock = waitingRoomClock;
    }

    @GetMapping
    WaitingRoomAdminResponse list(
            @AuthenticationPrincipal AuthenticatedUser user,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "100") @Min(1) @Max(100) int size
    ) {
        CursorSlice<Course> courses = waitingRoomService.listOwnedCourses(
                user.id(),
                cursor,
                size
        );
        int defaultAdmissionRate = properties.getWaitingRoom()
                .getDefaultAdmissionRatePerSecond();
        int defaultBurstCapacity = properties.getWaitingRoom().getDefaultBurstCapacity();
        int defaultReentryWindowSeconds = Math.toIntExact(
                properties.getWaitingRoom().getReentryWindowDuration().toSeconds()
        );
        RegistryHealth health = waitingRoomService.registryHealth();
        List<WaitingRoomCourseResponse> items = courses.items().stream()
                .map(course -> {
                    AdminStateDecision state = waitingRoomService.adminStateDecision(
                            course.id()
                    );
                    return WaitingRoomCourseResponse.from(
                            course,
                            state.snapshot().orElse(null),
                            state.stateKnown(),
                            defaultAdmissionRate,
                            defaultBurstCapacity,
                            defaultReentryWindowSeconds
                    );
                })
                .toList();
        return WaitingRoomAdminResponse.from(
                properties.getWaitingRoom().isEnabled(),
                health,
                clock.instant(),
                items,
                courses.nextCursor(),
                courses.hasNext()
        );
    }

    @PutMapping("/{classId}")
    WaitingRoomCourseResponse changeManualOverride(
            @PathVariable long classId,
            @AuthenticationPrincipal AuthenticatedUser user,
            @Valid @RequestBody ChangeManualOverrideRequest request
    ) {
        int defaultAdmissionRate = properties.getWaitingRoom()
                .getDefaultAdmissionRatePerSecond();
        int defaultBurstCapacity = properties.getWaitingRoom().getDefaultBurstCapacity();
        int defaultReentryWindowSeconds = Math.toIntExact(
                properties.getWaitingRoom().getReentryWindowDuration().toSeconds()
        );
        WaitingRoomService.ChangeResult result = waitingRoomService.setManualOverride(
                classId,
                user.id(),
                request.overrideMode(),
                request.admissionRatePerSecond(),
                request.burstCapacity(),
                request.reentryWindowSeconds()
        );
        return WaitingRoomCourseResponse.from(
                result.course(),
                result.snapshot(),
                true,
                defaultAdmissionRate,
                defaultBurstCapacity,
                defaultReentryWindowSeconds
        );
    }

    @PutMapping("/{classId}/automatic-mode")
    WaitingRoomCourseResponse changeAutomaticMode(
            @PathVariable long classId,
            @AuthenticationPrincipal AuthenticatedUser user,
            @Valid @RequestBody ChangeAutomaticModeRequest request
    ) {
        int defaultAdmissionRate = properties.getWaitingRoom()
                .getDefaultAdmissionRatePerSecond();
        int defaultBurstCapacity = properties.getWaitingRoom().getDefaultBurstCapacity();
        int defaultReentryWindowSeconds = Math.toIntExact(
                properties.getWaitingRoom().getReentryWindowDuration().toSeconds()
        );
        WaitingRoomService.ChangeResult result = waitingRoomService.setAutomaticMode(
                classId,
                user.id(),
                request.mode()
        );
        return WaitingRoomCourseResponse.from(
                result.course(),
                result.snapshot(),
                true,
                defaultAdmissionRate,
                defaultBurstCapacity,
                defaultReentryWindowSeconds
        );
    }
}
