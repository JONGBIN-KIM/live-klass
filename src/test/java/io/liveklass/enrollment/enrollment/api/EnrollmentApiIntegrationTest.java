package io.liveklass.enrollment.enrollment.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import io.liveklass.enrollment.support.ControlledTimeIntegrationTest;
import io.liveklass.enrollment.support.ControlledTimeIntegrationTest.MutableTimeProvider;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

class EnrollmentApiIntegrationTest extends ControlledTimeIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MutableTimeProvider timeProvider;

    @BeforeEach
    void resetTime() {
        timeProvider.set(Instant.now().truncatedTo(ChronoUnit.MICROS));
    }

    @Test
    void runsThePaidEnrollmentLifecycleIdempotently() throws Exception {
        long creatorId = 1_001L;
        long studentId = 2_001L;
        long classId = createOpenClass(creatorId, "Paid lifecycle", "10.00", 2);

        MvcResult created = mockMvc.perform(post("/api/v1/classes/{classId}/enrollments", classId)
                        .header("X-User-Id", studentId))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", org.hamcrest.Matchers.matchesPattern(
                        "/api/v1/me/enrollments/[0-9]+")))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.holdExpired").value(false))
                .andReturn();
        long enrollmentId = number(created, "$.id");

        MvcResult replay = mockMvc.perform(post("/api/v1/classes/{classId}/enrollments", classId)
                        .header("X-User-Id", studentId))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(number(replay, "$.id")).isEqualTo(enrollmentId);

        mockMvc.perform(post(
                        "/api/v1/classes/{classId}/enrollments/{enrollmentId}/confirm",
                        classId,
                        enrollmentId
                ).header("X-User-Id", studentId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"));

        mockMvc.perform(post(
                        "/api/v1/classes/{classId}/enrollments/{enrollmentId}/cancel",
                        classId,
                        enrollmentId
                ).header("X-User-Id", studentId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.cancellationReason").value("USER_REQUEST"));

        mockMvc.perform(post(
                        "/api/v1/classes/{classId}/enrollments/{enrollmentId}/cancel",
                        classId,
                        enrollmentId
                ).header("X-User-Id", studentId))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/classes/{classId}", classId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.occupiedCount").value(0));
    }

    @Test
    void confirmsAFreeClassImmediately() throws Exception {
        long classId = createOpenClass(1_002L, "Free class", "0.00", 1);

        mockMvc.perform(post("/api/v1/classes/{classId}/enrollments", classId)
                        .header("X-User-Id", 2_002L))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.holdExpiresAt").doesNotExist())
                .andExpect(jsonPath("$.confirmedAt").isString());
    }

    @Test
    void allowsConfirmedCancellationOnlyBeforeTheSevenDayBoundary() throws Exception {
        long creatorId = 1_007L;
        long beforeBoundaryClass = createOpenClass(
                creatorId,
                "Cancellation before boundary",
                "10.00",
                1
        );
        long atBoundaryClass = createOpenClass(
                creatorId,
                "Cancellation at boundary",
                "10.00",
                1
        );
        long beforeBoundaryEnrollment = enroll(beforeBoundaryClass, 2_007L);
        long atBoundaryEnrollment = enroll(atBoundaryClass, 2_008L);
        confirm(beforeBoundaryClass, beforeBoundaryEnrollment, 2_007L);
        confirm(atBoundaryClass, atBoundaryEnrollment, 2_008L);
        Instant confirmedAt = timeProvider.now();

        timeProvider.advance(Duration.ofDays(7).minusNanos(1_000));
        mockMvc.perform(post(
                        "/api/v1/classes/{classId}/enrollments/{enrollmentId}/cancel",
                        beforeBoundaryClass,
                        beforeBoundaryEnrollment
                ).header("X-User-Id", 2_007L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        timeProvider.advance(Duration.ofNanos(1_000));
        mockMvc.perform(post(
                        "/api/v1/classes/{classId}/enrollments/{enrollmentId}/cancel",
                        atBoundaryClass,
                        atBoundaryEnrollment
                ).header("X-User-Id", 2_008L))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CANCELLATION_WINDOW_CLOSED"))
                .andExpect(jsonPath("$.cancellableUntil").value(
                        confirmedAt.plus(Duration.ofDays(7)).toString()
                ));

        mockMvc.perform(get("/api/v1/me/enrollments/{enrollmentId}", atBoundaryEnrollment)
                        .header("X-User-Id", 2_008L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"));
        mockMvc.perform(get("/api/v1/classes/{classId}", atBoundaryClass))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.occupiedCount").value(1));
    }

    @Test
    void letsOnlyTheCreatorPageAndFilterTheClassRoster() throws Exception {
        long creatorId = 1_008L;
        long classId = createOpenClass(creatorId, "Creator roster", "0.00", 4);
        long firstId = enroll(classId, 2_009L);
        long secondId = enroll(classId, 2_010L);
        long cancelledId = enroll(classId, 2_011L);
        mockMvc.perform(post(
                        "/api/v1/classes/{classId}/enrollments/{enrollmentId}/cancel",
                        classId,
                        cancelledId
                ).header("X-User-Id", 2_011L))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/classes/{classId}/enrollments", classId))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/classes/{classId}/enrollments", classId)
                        .header("X-User-Id", creatorId + 1))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("NOT_CLASS_OWNER"));

        MvcResult firstPage = mockMvc.perform(get(
                        "/api/v1/classes/{classId}/enrollments",
                        classId
                ).header("X-User-Id", creatorId).param("size", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.nextCursor").isString())
                .andReturn();
        long firstPageId = number(firstPage, "$.items[0].id");
        String cursor = JsonPath.read(firstPage.getResponse().getContentAsString(), "$.nextCursor");

        mockMvc.perform(get("/api/v1/classes/{classId}/enrollments", classId)
                        .header("X-User-Id", creatorId)
                        .param("size", "1")
                        .param("cursor", cursor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(
                        firstPageId == secondId ? firstId : secondId
                ));

        mockMvc.perform(get("/api/v1/classes/{classId}/enrollments", classId)
                        .header("X-User-Id", creatorId)
                        .param("status", "CANCELLED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(cancelledId))
                .andExpect(jsonPath("$.items[0].userId").value(2_011L));
    }

    @Test
    void protectsCapacityAndEnrollmentOwnership() throws Exception {
        long classId = createOpenClass(1_003L, "Last seat", "10.00", 1);
        MvcResult first = mockMvc.perform(post("/api/v1/classes/{classId}/enrollments", classId)
                        .header("X-User-Id", 2_003L))
                .andExpect(status().isCreated())
                .andReturn();
        long enrollmentId = number(first, "$.id");

        mockMvc.perform(post("/api/v1/classes/{classId}/enrollments", classId)
                        .header("X-User-Id", 2_004L))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOLD_OUT"));

        mockMvc.perform(get("/api/v1/classes/{classId}", classId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.remainingCount").value(0))
                .andExpect(jsonPath("$.enrollmentAvailability").value("SOLD_OUT"));

        mockMvc.perform(post(
                        "/api/v1/classes/{classId}/enrollments/{enrollmentId}/confirm",
                        classId,
                        enrollmentId
                ).header("X-User-Id", 2_004L))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ENROLLMENT_NOT_FOUND"));
    }

    @Test
    void commitsTimeoutMaterializationBeforeReturning422() throws Exception {
        long studentId = 2_005L;
        long classId = createOpenClass(1_005L, "Expiring hold", "10.00", 1);
        MvcResult created = mockMvc.perform(post("/api/v1/classes/{classId}/enrollments", classId)
                        .header("X-User-Id", studentId))
                .andExpect(status().isCreated())
                .andReturn();
        long enrollmentId = number(created, "$.id");

        timeProvider.advance(Duration.ofMinutes(10));

        mockMvc.perform(post(
                        "/api/v1/classes/{classId}/enrollments/{enrollmentId}/confirm",
                        classId,
                        enrollmentId
                ).header("X-User-Id", studentId))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("HOLD_EXPIRED"))
                .andExpect(jsonPath("$.enrollment.status").value("CANCELLED"))
                .andExpect(jsonPath("$.enrollment.cancellationReason").value("PAYMENT_TIMEOUT"));

        mockMvc.perform(get("/api/v1/me/enrollments/{enrollmentId}", enrollmentId)
                        .header("X-User-Id", studentId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
        mockMvc.perform(get("/api/v1/classes/{classId}", classId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.occupiedCount").value(0));
    }

    @Test
    void rejectsCraftedEnrollmentCursorsAsBadRequests() throws Exception {
        long epochSecond = Instant.parse("2027-01-01T00:00:00Z").getEpochSecond();
        List<String> invalidCursors = List.of(
                rawCursor(epochSecond, 999, 1),
                rawCursor(Instant.parse("1582-10-14T23:59:59.999999Z").getEpochSecond(), 999_999_000, 1),
                "A".repeat(129)
        );

        for (String cursor : invalidCursors) {
            mockMvc.perform(get("/api/v1/me/enrollments")
                            .header("X-User-Id", 2_006L)
                            .param("cursor", cursor))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
    }

    private long createOpenClass(
            long creatorId,
            String title,
            String amount,
            int capacity
    ) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/v1/classes")
                        .header("X-User-Id", creatorId)
                        .header("Idempotency-Key", "course-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(courseJson(title, amount, capacity)))
                .andExpect(status().isCreated())
                .andReturn();
        long classId = number(created, "$.id");
        mockMvc.perform(post("/api/v1/classes/{classId}/open", classId)
                        .header("X-User-Id", creatorId))
                .andExpect(status().isOk());
        return classId;
    }

    private long enroll(long classId, long studentId) throws Exception {
        MvcResult created = mockMvc.perform(post(
                        "/api/v1/classes/{classId}/enrollments",
                        classId
                ).header("X-User-Id", studentId))
                .andExpect(status().isCreated())
                .andReturn();
        return number(created, "$.id");
    }

    private void confirm(long classId, long enrollmentId, long studentId) throws Exception {
        mockMvc.perform(post(
                        "/api/v1/classes/{classId}/enrollments/{enrollmentId}/confirm",
                        classId,
                        enrollmentId
                ).header("X-User-Id", studentId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"));
    }

    private long number(MvcResult result, String path) throws Exception {
        Number value = JsonPath.read(result.getResponse().getContentAsString(), path);
        return value.longValue();
    }

    private String courseJson(String title, String amount, int capacity) {
        return """
                {
                  "title": "%s",
                  "description": "Enrollment integration behavior",
                  "price": {"amount": "%s", "currency": "USD"},
                  "capacity": %d,
                  "startsAt": "2027-01-01T00:00:00Z",
                  "endsAt": "2027-01-02T00:00:00Z"
                }
                """.formatted(title, amount, capacity);
    }

    private String rawCursor(long epochSecond, int nano, long id) {
        String value = epochSecond + ":" + nano + ":" + id;
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.getBytes(StandardCharsets.US_ASCII));
    }
}
