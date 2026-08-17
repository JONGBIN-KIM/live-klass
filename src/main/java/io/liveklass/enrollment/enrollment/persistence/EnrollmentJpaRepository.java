package io.liveklass.enrollment.enrollment.persistence;

import io.liveklass.enrollment.enrollment.domain.Enrollment;
import io.liveklass.enrollment.enrollment.domain.EnrollmentStatus;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface EnrollmentJpaRepository extends JpaRepository<Enrollment, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from Enrollment e where e.courseId = :courseId and e.userId = :userId")
    Optional<Enrollment> findByCourseAndUserForUpdate(
            @Param("courseId") long courseId,
            @Param("userId") long userId
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from Enrollment e where e.courseId = :courseId and e.id = :enrollmentId")
    Optional<Enrollment> findByCourseAndIdForUpdate(
            @Param("courseId") long courseId,
            @Param("enrollmentId") long enrollmentId
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select e from Enrollment e
             where e.courseId = :courseId
               and e.status = io.liveklass.enrollment.enrollment.domain.EnrollmentStatus.PENDING
               and e.holdExpiresAt <= :now
             order by e.holdExpiresAt asc, e.id asc
            """)
    List<Enrollment> findExpiredByCourseForUpdate(
            @Param("courseId") long courseId,
            @Param("now") Instant now,
            Pageable pageable
    );

    Optional<Enrollment> findByIdAndUserId(long enrollmentId, long userId);

    List<Enrollment> findByUserIdOrderByCreatedAtDescIdDesc(long userId, Pageable pageable);

    List<Enrollment> findByUserIdAndStatusOrderByCreatedAtDescIdDesc(
            long userId,
            EnrollmentStatus status,
            Pageable pageable
    );

    @Query("""
            select e from Enrollment e
             where e.userId = :userId
               and (e.createdAt < :createdAt or (e.createdAt = :createdAt and e.id < :id))
             order by e.createdAt desc, e.id desc
            """)
    List<Enrollment> findUserAfter(
            @Param("userId") long userId,
            @Param("createdAt") Instant createdAt,
            @Param("id") long id,
            Pageable pageable
    );

    @Query("""
            select e from Enrollment e
             where e.userId = :userId
               and e.status = :status
               and (e.createdAt < :createdAt or (e.createdAt = :createdAt and e.id < :id))
             order by e.createdAt desc, e.id desc
            """)
    List<Enrollment> findUserByStatusAfter(
            @Param("userId") long userId,
            @Param("status") EnrollmentStatus status,
            @Param("createdAt") Instant createdAt,
            @Param("id") long id,
            Pageable pageable
    );

    List<Enrollment> findByCourseIdOrderByCreatedAtDescIdDesc(
            long courseId,
            Pageable pageable
    );

    List<Enrollment> findByCourseIdAndStatusOrderByCreatedAtDescIdDesc(
            long courseId,
            EnrollmentStatus status,
            Pageable pageable
    );

    @Query("""
            select e from Enrollment e
             where e.courseId = :courseId
               and (e.createdAt < :createdAt or (e.createdAt = :createdAt and e.id < :id))
             order by e.createdAt desc, e.id desc
            """)
    List<Enrollment> findCourseAfter(
            @Param("courseId") long courseId,
            @Param("createdAt") Instant createdAt,
            @Param("id") long id,
            Pageable pageable
    );

    @Query("""
            select e from Enrollment e
             where e.courseId = :courseId
               and e.status = :status
               and (e.createdAt < :createdAt or (e.createdAt = :createdAt and e.id < :id))
             order by e.createdAt desc, e.id desc
            """)
    List<Enrollment> findCourseByStatusAfter(
            @Param("courseId") long courseId,
            @Param("status") EnrollmentStatus status,
            @Param("createdAt") Instant createdAt,
            @Param("id") long id,
            Pageable pageable
    );
}
