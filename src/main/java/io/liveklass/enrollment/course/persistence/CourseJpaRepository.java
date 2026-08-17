package io.liveklass.enrollment.course.persistence;

import io.liveklass.enrollment.course.domain.Course;
import io.liveklass.enrollment.course.domain.CourseStatus;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface CourseJpaRepository extends JpaRepository<Course, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from Course c where c.id = :courseId")
    Optional<Course> findByIdForUpdate(@Param("courseId") long courseId);

    List<Course> findByStatusOrderByCreatedAtDescIdDesc(CourseStatus status, Pageable pageable);

    @Query("""
            select c from Course c
             where c.status = :status
               and (c.createdAt < :createdAt or (c.createdAt = :createdAt and c.id < :id))
             order by c.createdAt desc, c.id desc
            """)
    List<Course> findPublicAfter(
            @Param("status") CourseStatus status,
            @Param("createdAt") Instant createdAt,
            @Param("id") long id,
            Pageable pageable
    );

    List<Course> findByCreatorIdAndStatusOrderByCreatedAtDescIdDesc(
            long creatorId,
            CourseStatus status,
            Pageable pageable
    );

    List<Course> findByCreatorIdOrderByCreatedAtDescIdDesc(long creatorId, Pageable pageable);

    @Query("""
            select c from Course c
             where c.creatorId = :creatorId
               and (c.createdAt < :createdAt or (c.createdAt = :createdAt and c.id < :id))
             order by c.createdAt desc, c.id desc
            """)
    List<Course> findOwnedAfter(
            @Param("creatorId") long creatorId,
            @Param("createdAt") Instant createdAt,
            @Param("id") long id,
            Pageable pageable
    );

    @Query("""
            select c from Course c
             where c.creatorId = :creatorId
               and c.status = io.liveklass.enrollment.course.domain.CourseStatus.DRAFT
               and (c.createdAt < :createdAt or (c.createdAt = :createdAt and c.id < :id))
             order by c.createdAt desc, c.id desc
            """)
    List<Course> findDraftsAfter(
            @Param("creatorId") long creatorId,
            @Param("createdAt") Instant createdAt,
            @Param("id") long id,
            Pageable pageable
    );
}
