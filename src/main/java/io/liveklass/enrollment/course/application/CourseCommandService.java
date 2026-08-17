package io.liveklass.enrollment.course.application;

import io.liveklass.enrollment.common.error.ErrorCode;
import io.liveklass.enrollment.common.error.ServiceException;
import io.liveklass.enrollment.common.time.MySqlDateTime6;
import io.liveklass.enrollment.common.time.TransactionTimeProvider;
import io.liveklass.enrollment.course.application.port.CourseCreationGuard;
import io.liveklass.enrollment.course.application.port.CourseRepository;
import io.liveklass.enrollment.course.domain.Course;
import io.liveklass.enrollment.course.domain.CourseStatus;
import io.liveklass.enrollment.course.domain.Money;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CourseCommandService {

    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{8,64}");

    private final CourseRepository courseRepository;
    private final CourseCreationGuard creationGuard;
    private final TransactionTimeProvider timeProvider;

    public CourseCommandService(
            CourseRepository courseRepository,
            CourseCreationGuard creationGuard,
            TransactionTimeProvider timeProvider
    ) {
        this.courseRepository = courseRepository;
        this.creationGuard = creationGuard;
        this.timeProvider = timeProvider;
    }

    @Transactional
    public CreateResult create(long creatorId, String idempotencyKey, CreateCommand command) {
        validateIdempotencyKey(idempotencyKey);
        String requestHash = command.fingerprint();
        Instant claimTime = timeProvider.now();
        CourseCreationGuard.Claim claim = creationGuard.claim(
                creatorId,
                idempotencyKey,
                requestHash,
                claimTime
        );

        if (!claim.requestHash().equals(requestHash)) {
            throw new ServiceException(
                    ErrorCode.IDEMPOTENCY_KEY_REUSED,
                    "The Idempotency-Key was already used with a different request"
            );
        }

        if (claim.courseId() != null) {
            Course existing = courseRepository.findById(claim.courseId())
                    .orElseThrow(() -> new IllegalStateException(
                            "Completed course creation request points to no Course"));
            return new CreateResult(existing, false);
        }

        Instant now = timeProvider.now();
        Course course = Course.create(
                creatorId,
                command.title(),
                command.description(),
                command.price(),
                command.capacity(),
                command.startsAt(),
                command.endsAt(),
                now
        );
        Course saved = courseRepository.saveAndFlush(course);
        creationGuard.complete(creatorId, idempotencyKey, saved.id(), now);
        return new CreateResult(saved, true);
    }

    @Transactional
    public Course open(long courseId, long actorId) {
        Course course = lockedCourse(courseId);
        assertOwner(course, actorId);
        if (course.status() == CourseStatus.CLOSED) {
            throw invalidState("A CLOSED class cannot be reopened");
        }
        course.open(timeProvider.now());
        return course;
    }

    @Transactional
    public Course close(long courseId, long actorId) {
        Course course = lockedCourse(courseId);
        assertOwner(course, actorId);
        if (course.status() == CourseStatus.DRAFT) {
            throw invalidState("A DRAFT class must be opened before it can be closed");
        }
        course.close(timeProvider.now());
        return course;
    }

    private Course lockedCourse(long courseId) {
        return courseRepository.findByIdForUpdate(courseId)
                .orElseThrow(() -> new ServiceException(
                        ErrorCode.CLASS_NOT_FOUND,
                        "The class does not exist"
                ));
    }

    private void assertOwner(Course course, long actorId) {
        if (!course.isOwnedBy(actorId)) {
            throw new ServiceException(
                    ErrorCode.NOT_CLASS_OWNER,
                    "Only the class creator can change its recruitment state"
            );
        }
    }

    private void validateIdempotencyKey(String key) {
        if (key == null || !IDEMPOTENCY_KEY.matcher(key).matches()) {
            throw new ServiceException(
                    ErrorCode.INVALID_REQUEST,
                    "Idempotency-Key must be an 8 to 64 character ASCII token"
            );
        }
    }

    private ServiceException invalidState(String detail) {
        return new ServiceException(ErrorCode.INVALID_STATE, detail);
    }

    public record CreateResult(Course course, boolean created) {
    }

    public record CreateCommand(
            String title,
            String description,
            Money price,
            int capacity,
            Instant startsAt,
            Instant endsAt
    ) {

        public CreateCommand {
            title = normalize(title, "title");
            description = normalize(description, "description");
            price = Objects.requireNonNull(price, "price must not be null");
            startsAt = persistentInstant(startsAt, "startsAt");
            endsAt = persistentInstant(endsAt, "endsAt");
            if (!startsAt.isBefore(endsAt)) {
                throw new ServiceException(
                        ErrorCode.INVALID_REQUEST,
                        "startsAt must be before endsAt at microsecond precision"
                );
            }
        }

        String fingerprint() {
            String canonical = component(title)
                    + component(description)
                    + component(price.amount().toPlainString())
                    + component(price.currencyCode())
                    + component(Integer.toString(capacity))
                    + component(startsAt.toString())
                    + component(endsAt.toString());
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256")
                        .digest(canonical.getBytes(StandardCharsets.UTF_8));
                return HexFormat.of().formatHex(digest);
            } catch (NoSuchAlgorithmException exception) {
                throw new IllegalStateException("SHA-256 is unavailable", exception);
            }
        }

        private static String component(String value) {
            return value.length() + ":" + value;
        }

        private static String normalize(String value, String field) {
            return Objects.requireNonNull(value, field + " must not be null").trim();
        }

        private static Instant persistentInstant(Instant value, String field) {
            try {
                return MySqlDateTime6.normalize(value, field);
            } catch (IllegalArgumentException exception) {
                throw new ServiceException(ErrorCode.INVALID_REQUEST, exception.getMessage());
            }
        }
    }
}
