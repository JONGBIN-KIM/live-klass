package io.liveklass.enrollment.course.api;

import io.liveklass.enrollment.common.error.ErrorCode;
import io.liveklass.enrollment.common.error.ServiceException;
import io.liveklass.enrollment.common.time.MySqlDateTime6;
import io.liveklass.enrollment.course.application.CourseCommandService;
import io.liveklass.enrollment.course.domain.Course;
import io.liveklass.enrollment.course.domain.CourseStatus;
import io.liveklass.enrollment.course.domain.Money;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

public final class CourseApiModels {

    private CourseApiModels() {
    }

    public record CreateCourseRequest(
            @NotBlank @Size(max = 100) String title,
            @NotBlank @Size(max = 2000) String description,
            @NotNull @Valid PriceRequest price,
            @Min(1) @Max(100_000) int capacity,
            @NotNull OffsetDateTime startsAt,
            @NotNull OffsetDateTime endsAt
    ) {

        @AssertTrue(message = "course period must fit MySQL DATETIME(6) and remain positive at microsecond precision")
        public boolean isPeriodValid() {
            if (startsAt == null || endsAt == null) {
                return true;
            }

            Instant start = startsAt.toInstant();
            Instant end = endsAt.toInstant();
            if (!MySqlDateTime6.isRepresentable(start) || !MySqlDateTime6.isRepresentable(end)) {
                return false;
            }
            return MySqlDateTime6.normalize(start, "startsAt")
                    .isBefore(MySqlDateTime6.normalize(end, "endsAt"));
        }

        public CourseCommandService.CreateCommand toCommand() {
            return new CourseCommandService.CreateCommand(
                    title,
                    description,
                    price.toMoney(),
                    capacity,
                    startsAt.toInstant(),
                    endsAt.toInstant()
            );
        }
    }

    public record PriceRequest(
            @NotBlank
            @Pattern(regexp = "(?:0|[1-9][0-9]{0,9})(?:\\.[0-9]{1,2})?")
            String amount,
            @NotBlank
            @Pattern(regexp = "[A-Z]{3}")
            String currency
    ) {

        Money toMoney() {
            try {
                return Money.of(amount, currency);
            } catch (IllegalArgumentException exception) {
                throw new ServiceException(ErrorCode.INVALID_REQUEST, exception.getMessage());
            }
        }
    }

    public record PriceResponse(String amount, String currency) {

        static PriceResponse from(Money money) {
            return new PriceResponse(money.amount().toPlainString(), money.currencyCode());
        }
    }

    public enum EnrollmentAvailability {
        AVAILABLE,
        SOLD_OUT,
        CLOSED,
        NOT_OPEN;

        static EnrollmentAvailability from(Course course) {
            if (course.status() == CourseStatus.CLOSED) {
                return CLOSED;
            }
            if (course.status() != CourseStatus.OPEN) {
                return NOT_OPEN;
            }
            return course.remainingCount() == 0 ? SOLD_OUT : AVAILABLE;
        }
    }

    public record CourseResponse(
            long id,
            long creatorId,
            String title,
            String description,
            PriceResponse price,
            int capacity,
            int occupiedCount,
            int remainingCount,
            CourseStatus status,
            EnrollmentAvailability enrollmentAvailability,
            Instant startsAt,
            Instant endsAt,
            Instant createdAt,
            Instant updatedAt
    ) {

        public static CourseResponse from(Course course) {
            return new CourseResponse(
                    course.id(),
                    course.creatorId(),
                    course.title(),
                    course.description(),
                    PriceResponse.from(course.price()),
                    course.capacity(),
                    course.occupiedCount(),
                    course.remainingCount(),
                    course.status(),
                    EnrollmentAvailability.from(course),
                    course.startsAt(),
                    course.endsAt(),
                    course.createdAt(),
                    course.updatedAt()
            );
        }
    }

    public record CourseListResponse(
            List<CourseResponse> items,
            String nextCursor,
            boolean hasNext
    ) {
    }
}
