package io.liveklass.enrollment.course.domain;

import io.liveklass.enrollment.common.time.MySqlDateTime6;
import jakarta.persistence.Column;
import jakarta.persistence.Embedded;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.Objects;

@Entity
@Table(name = "course")
public class Course {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "creator_id", nullable = false)
    private long creatorId;

    @Column(nullable = false, length = 100)
    private String title;

    @Column(nullable = false, length = 2000)
    private String description;

    @Embedded
    private Money price;

    @Column(nullable = false)
    private int capacity;

    @Column(name = "occupied_count", nullable = false)
    private int occupiedCount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private CourseStatus status;

    @Column(name = "starts_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant startsAt;

    @Column(name = "ends_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant endsAt;

    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant updatedAt;

    @Version
    @Column(nullable = false)
    private long version;

    protected Course() {
    }

    private Course(
            long creatorId,
            String title,
            String description,
            Money price,
            int capacity,
            Instant startsAt,
            Instant endsAt,
            Instant now
    ) {
        this.creatorId = creatorId;
        this.title = title;
        this.description = description;
        this.price = price;
        this.capacity = capacity;
        this.occupiedCount = 0;
        this.status = CourseStatus.DRAFT;
        this.startsAt = startsAt;
        this.endsAt = endsAt;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public static Course create(
            long creatorId,
            String title,
            String description,
            Money price,
            int capacity,
            Instant startsAt,
            Instant endsAt,
            Instant now
    ) {
        if (creatorId <= 0) {
            throw new IllegalArgumentException("creatorId must be positive");
        }
        String normalizedTitle = requireText(title, 100, "title");
        String normalizedDescription = requireText(description, 2000, "description");
        Objects.requireNonNull(price, "price must not be null");
        if (capacity < 1 || capacity > 100_000) {
            throw new IllegalArgumentException("capacity must be between 1 and 100000");
        }
        Instant normalizedStart = MySqlDateTime6.normalize(startsAt, "startsAt");
        Instant normalizedEnd = MySqlDateTime6.normalize(endsAt, "endsAt");
        Instant normalizedNow = MySqlDateTime6.normalize(now, "now");
        if (!normalizedStart.isBefore(normalizedEnd)) {
            throw new IllegalArgumentException("startsAt must be before endsAt");
        }
        return new Course(
                creatorId,
                normalizedTitle,
                normalizedDescription,
                price,
                capacity,
                normalizedStart,
                normalizedEnd,
                normalizedNow
        );
    }

    public boolean open(Instant now) {
        if (status == CourseStatus.OPEN) {
            return false;
        }
        if (status != CourseStatus.DRAFT) {
            throw new IllegalStateException("Only a DRAFT class can be opened");
        }
        status = CourseStatus.OPEN;
        updatedAt = MySqlDateTime6.normalize(now, "now");
        return true;
    }

    public boolean close(Instant now) {
        if (status == CourseStatus.CLOSED) {
            return false;
        }
        if (status != CourseStatus.OPEN) {
            throw new IllegalStateException("Only an OPEN class can be closed");
        }
        status = CourseStatus.CLOSED;
        updatedAt = MySqlDateTime6.normalize(now, "now");
        return true;
    }

    public void reserveSeat(Instant now) {
        if (status != CourseStatus.OPEN) {
            throw new IllegalStateException("Only an OPEN class accepts new enrollments");
        }
        if (occupiedCount >= capacity) {
            throw new IllegalStateException("Class is sold out");
        }
        occupiedCount++;
        updatedAt = MySqlDateTime6.normalize(now, "now");
    }

    public void releaseSeat(Instant now) {
        if (occupiedCount <= 0) {
            throw new IllegalStateException("No occupied seat can be released");
        }
        occupiedCount--;
        updatedAt = MySqlDateTime6.normalize(now, "now");
    }

    public boolean isOwnedBy(long userId) {
        return creatorId == userId;
    }

    public boolean isSoldOut() {
        return occupiedCount >= capacity;
    }

    public Long id() {
        return id;
    }

    public long creatorId() {
        return creatorId;
    }

    public String title() {
        return title;
    }

    public String description() {
        return description;
    }

    public Money price() {
        return price;
    }

    public int capacity() {
        return capacity;
    }

    public int occupiedCount() {
        return occupiedCount;
    }

    public int remainingCount() {
        return capacity - occupiedCount;
    }

    public CourseStatus status() {
        return status;
    }

    public Instant startsAt() {
        return startsAt;
    }

    public Instant endsAt() {
        return endsAt;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public Instant updatedAt() {
        return updatedAt;
    }

    private static String requireText(String value, int maxLength, String field) {
        if (value == null) {
            throw new IllegalArgumentException(field + " must not be null");
        }
        String normalized = value.trim();
        if (normalized.isEmpty() || normalized.length() > maxLength) {
            throw new IllegalArgumentException(field + " length is invalid");
        }
        return normalized;
    }
}
