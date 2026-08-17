package io.liveklass.enrollment.enrollment.api;

import io.liveklass.enrollment.common.error.ErrorCode;
import io.liveklass.enrollment.common.error.ServiceException;
import io.liveklass.enrollment.common.security.AuthenticatedUser;
import io.liveklass.enrollment.enrollment.api.EnrollmentApiModels.EnrollmentListResponse;
import io.liveklass.enrollment.enrollment.api.EnrollmentApiModels.EnrollmentResponse;
import io.liveklass.enrollment.enrollment.application.EnrollmentCommandResult;
import io.liveklass.enrollment.enrollment.application.EnrollmentCommandResult.Outcome;
import io.liveklass.enrollment.enrollment.application.EnrollmentCommandService;
import io.liveklass.enrollment.enrollment.application.EnrollmentQueryService;
import io.liveklass.enrollment.enrollment.domain.EnrollmentStatus;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/v1")
public class EnrollmentController {

    private final EnrollmentCommandService commandService;
    private final EnrollmentQueryService queryService;

    public EnrollmentController(
            EnrollmentCommandService commandService,
            EnrollmentQueryService queryService
    ) {
        this.commandService = commandService;
        this.queryService = queryService;
    }

    @PostMapping("/classes/{classId}/enrollments")
    ResponseEntity<EnrollmentResponse> enroll(
            @PathVariable long classId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        EnrollmentCommandResult result = commandService.enroll(classId, user.id());
        EnrollmentResponse response = EnrollmentResponse.from(
                result.enrollment(),
                result.observedAt()
        );
        if (result.outcome() == Outcome.EXPIRED) {
            throw expired(response);
        }
        HttpStatus status = result.outcome() == Outcome.CREATED
                ? HttpStatus.CREATED
                : HttpStatus.OK;
        return ResponseEntity.status(status)
                .location(enrollmentLocation(result.enrollment().id()))
                .body(response);
    }

    @GetMapping("/classes/{classId}/enrollments")
    EnrollmentListResponse listForCreator(
            @PathVariable long classId,
            @AuthenticationPrincipal AuthenticatedUser user,
            @RequestParam(required = false) EnrollmentStatus status,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size
    ) {
        EnrollmentQueryService.ObservedSlice result = queryService.listForCreator(
                classId,
                user.id(),
                status,
                cursor,
                size
        );
        return listResponse(result);
    }

    @PostMapping("/classes/{classId}/enrollments/{enrollmentId}/confirm")
    EnrollmentResponse confirm(
            @PathVariable long classId,
            @PathVariable long enrollmentId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        EnrollmentCommandResult result = commandService.confirm(
                classId,
                enrollmentId,
                user.id()
        );
        EnrollmentResponse response = EnrollmentResponse.from(
                result.enrollment(),
                result.observedAt()
        );
        if (result.outcome() == Outcome.EXPIRED) {
            throw expired(response);
        }
        return response;
    }

    @PostMapping("/classes/{classId}/enrollments/{enrollmentId}/cancel")
    EnrollmentResponse cancel(
            @PathVariable long classId,
            @PathVariable long enrollmentId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        EnrollmentCommandResult result = commandService.cancel(
                classId,
                enrollmentId,
                user.id()
        );
        return EnrollmentResponse.from(result.enrollment(), result.observedAt());
    }

    @GetMapping("/me/enrollments")
    EnrollmentListResponse list(
            @AuthenticationPrincipal AuthenticatedUser user,
            @RequestParam(required = false) EnrollmentStatus status,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size
    ) {
        EnrollmentQueryService.ObservedSlice result = queryService.list(
                user.id(),
                status,
                cursor,
                size
        );
        return listResponse(result);
    }

    @GetMapping("/me/enrollments/{enrollmentId}")
    EnrollmentResponse get(
            @PathVariable long enrollmentId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        EnrollmentQueryService.ObservedEnrollment result = queryService.get(
                enrollmentId,
                user.id()
        );
        return EnrollmentResponse.from(result.enrollment(), result.observedAt());
    }

    private ServiceException expired(EnrollmentResponse response) {
        return new ServiceException(
                ErrorCode.HOLD_EXPIRED,
                "The payment hold expired before confirmation",
                Map.of("enrollment", response)
        );
    }

    private URI enrollmentLocation(long enrollmentId) {
        return URI.create("/api/v1/me/enrollments/" + enrollmentId);
    }

    private EnrollmentListResponse listResponse(EnrollmentQueryService.ObservedSlice result) {
        List<EnrollmentResponse> items = result.items().stream()
                .map(enrollment -> EnrollmentResponse.from(enrollment, result.observedAt()))
                .toList();
        return new EnrollmentListResponse(items, result.nextCursor(), result.hasNext());
    }
}
