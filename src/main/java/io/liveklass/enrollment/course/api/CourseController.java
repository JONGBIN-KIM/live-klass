package io.liveklass.enrollment.course.api;

import io.liveklass.enrollment.common.pagination.CursorSlice;
import io.liveklass.enrollment.common.security.AuthenticatedUser;
import io.liveklass.enrollment.course.api.CourseApiModels.CourseListResponse;
import io.liveklass.enrollment.course.api.CourseApiModels.CourseResponse;
import io.liveklass.enrollment.course.api.CourseApiModels.CreateCourseRequest;
import io.liveklass.enrollment.course.application.CourseCommandService;
import io.liveklass.enrollment.course.application.CourseQueryService;
import io.liveklass.enrollment.course.domain.Course;
import io.liveklass.enrollment.course.domain.CourseStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.net.URI;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/v1/classes")
public class CourseController {

    private final CourseCommandService commandService;
    private final CourseQueryService queryService;

    public CourseController(
            CourseCommandService commandService,
            CourseQueryService queryService
    ) {
        this.commandService = commandService;
        this.queryService = queryService;
    }

    @PostMapping
    ResponseEntity<CourseResponse> create(
            @AuthenticationPrincipal AuthenticatedUser user,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateCourseRequest request
    ) {
        CourseCommandService.CreateResult result = commandService.create(
                user.id(),
                idempotencyKey,
                request.toCommand()
        );
        URI location = classLocation(result.course().id());
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status)
                .location(location)
                .body(CourseResponse.from(result.course()));
    }

    @PostMapping("/{classId}/open")
    CourseResponse open(
            @PathVariable long classId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return CourseResponse.from(commandService.open(classId, user.id()));
    }

    @PostMapping("/{classId}/close")
    CourseResponse close(
            @PathVariable long classId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return CourseResponse.from(commandService.close(classId, user.id()));
    }

    @GetMapping
    CourseListResponse list(
            @RequestParam(required = false) CourseStatus status,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        CursorSlice<Course> result = queryService.list(
                status,
                user == null ? null : user.id(),
                cursor,
                size
        );
        List<CourseResponse> items = result.items().stream()
                .map(CourseResponse::from)
                .toList();
        return new CourseListResponse(items, result.nextCursor(), result.hasNext());
    }

    @GetMapping("/{classId}")
    CourseResponse get(
            @PathVariable long classId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        Course course = queryService.getVisible(classId, user == null ? null : user.id());
        return CourseResponse.from(course);
    }

    private URI classLocation(long courseId) {
        return URI.create("/api/v1/classes/" + courseId);
    }
}
