package io.liveklass.enrollment.course.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import io.liveklass.enrollment.common.pagination.CursorCodec;
import io.liveklass.enrollment.common.pagination.CursorPoint;
import io.liveklass.enrollment.common.time.MySqlDateTime6;
import io.liveklass.enrollment.support.MySqlIntegrationTest;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

class CourseApiIntegrationTest extends MySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CursorCodec cursorCodec;

    @Test
    void protectsCommandsButAllowsAnonymousPublicCatalogReads() throws Exception {
        mockMvc.perform(post("/api/v1/classes")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(courseJson("Protected class", "10.00")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));

        mockMvc.perform(get("/api/v1/classes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray());

        mockMvc.perform(get("/api/v1/classes").header("X-User-Id", "not-a-number"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_AUTHENTICATION"));
    }

    @Test
    void preservesStandardHttpFailureSemanticsInsteadOfReturningInternalErrors()
            throws Exception {
        mockMvc.perform(get("/assets/does-not-exist.js"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));

        mockMvc.perform(put("/api/v1/classes")
                        .header("X-User-Id", 100L))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().exists("Allow"))
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));

        mockMvc.perform(post("/api/v1/classes")
                        .header("X-User-Id", 100L)
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("{}"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"));

        mockMvc.perform(get("/api/v1/classes")
                        .accept(MediaType.APPLICATION_XML))
                .andExpect(status().isNotAcceptable())
                .andExpect(jsonPath("$.code").value("NOT_ACCEPTABLE"));
    }

    @Test
    void createsIdempotentlyAndRejectsKeyReuseWithAnotherPayload() throws Exception {
        long creatorId = 101L;
        String key = key();
        String request = courseJson("Idempotent class", "19.90");

        MvcResult first = mockMvc.perform(post("/api/v1/classes")
                        .header("X-User-Id", creatorId)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", org.hamcrest.Matchers.matchesPattern(
                        "/api/v1/classes/[0-9]+")))
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.price.amount").value("19.90"))
                .andReturn();

        long firstId = number(first, "$.id");

        MvcResult replay = mockMvc.perform(post("/api/v1/classes")
                        .header("X-User-Id", creatorId)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(number(replay, "$.id")).isEqualTo(firstId);

        mockMvc.perform(post("/api/v1/classes")
                        .header("X-User-Id", creatorId)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(courseJson("Different payload", "19.90")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
    }

    @Test
    void hidesDraftsAndEnforcesCreatorStateAuthority() throws Exception {
        long creatorId = 202L;
        long classId = createClass(creatorId, "Private draft", "0.00");

        mockMvc.perform(get("/api/v1/classes/{classId}", classId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CLASS_NOT_FOUND"));

        mockMvc.perform(get("/api/v1/classes/{classId}", classId)
                        .header("X-User-Id", creatorId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.enrollmentAvailability").value("NOT_OPEN"));

        mockMvc.perform(post("/api/v1/classes/{classId}/open", classId)
                        .header("X-User-Id", creatorId + 1))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("NOT_CLASS_OWNER"));

        mockMvc.perform(post("/api/v1/classes/{classId}/open", classId)
                        .header("X-User-Id", creatorId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OPEN"));

        mockMvc.perform(get("/api/v1/classes/{classId}", classId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.remainingCount").value(2))
                .andExpect(jsonPath("$.enrollmentAvailability").value("AVAILABLE"));

        mockMvc.perform(post("/api/v1/classes/{classId}/close", classId)
                        .header("X-User-Id", creatorId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"))
                .andExpect(jsonPath("$.enrollmentAvailability").value("CLOSED"));
    }

    @Test
    void providesStableCursorPagination() throws Exception {
        long creatorId = 303L;
        long first = createClass(creatorId, "Cursor one", "10.00");
        long second = createClass(creatorId, "Cursor two", "10.00");
        open(creatorId, first);
        open(creatorId, second);
        Timestamp sameCreatedAt = Timestamp.from(Instant.parse("2099-01-01T00:00:00Z"));
        jdbcTemplate.update(
                "UPDATE course SET created_at = ?, updated_at = ? WHERE id IN (?, ?)",
                sameCreatedAt,
                sameCreatedAt,
                first,
                second
        );

        MvcResult firstPage = mockMvc.perform(get("/api/v1/classes")
                        .param("size", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andReturn();
        String cursor = JsonPath.read(firstPage.getResponse().getContentAsString(), "$.nextCursor");
        long firstPageId = number(firstPage, "$.items[0].id");

        MvcResult secondPage = mockMvc.perform(get("/api/v1/classes")
                        .param("size", "1")
                        .param("cursor", cursor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andReturn();

        assertThat(firstPageId).isEqualTo(Math.max(first, second));
        assertThat(number(secondPage, "$.items[0].id")).isEqualTo(Math.min(first, second));
    }

    @Test
    void reportsDomainPriceBoundaryViolationsAsBadRequests() throws Exception {
        long creatorId = 404L;

        mockMvc.perform(post("/api/v1/classes")
                        .header("X-User-Id", creatorId)
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(courseJsonWithPrice("Unknown currency", "10.00", "ZZZ")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mockMvc.perform(post("/api/v1/classes")
                        .header("X-User-Id", creatorId)
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(courseJsonWithPrice("Amount overflow", "1000000000.01", "USD")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mockMvc.perform(post("/api/v1/classes")
                        .header("X-User-Id", creatorId)
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(courseJsonWithPrice("Minor unit mismatch", "10.10", "JPY")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void enforcesDatabasePrecisionAndMySqlPeriodRange() throws Exception {
        long creatorId = 405L;
        Integer before = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM course WHERE creator_id = ?",
                Integer.class,
                creatorId
        );

        List<String[]> invalidPeriods = List.of(
                new String[]{
                        "2026-09-01T00:00:00.000000100Z",
                        "2026-09-01T00:00:00.000000900Z"
                },
                new String[]{
                        "1582-10-14T23:59:59.999999Z",
                        "1582-10-15T00:00:00.000001Z"
                },
                new String[]{
                        "9999-12-31T23:59:59.999998Z",
                        "+10000-01-01T00:00:00Z"
                }
        );

        for (int index = 0; index < invalidPeriods.size(); index++) {
            String[] period = invalidPeriods.get(index);
            mockMvc.perform(post("/api/v1/classes")
                            .header("X-User-Id", creatorId)
                            .header("Idempotency-Key", key())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(courseJsonWithPeriod(
                                    "Invalid period " + index,
                                    period[0],
                                    period[1]
                            )))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }

        Integer after = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM course WHERE creator_id = ?",
                Integer.class,
                creatorId
        );
        assertThat(after).isEqualTo(before);

        mockMvc.perform(post("/api/v1/classes")
                        .header("X-User-Id", creatorId)
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(courseJsonWithPeriod(
                                "Valid MySQL boundaries",
                                "1582-10-15T00:00:00Z",
                                "9999-12-31T23:59:59.999999Z"
                        )))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.startsAt").value("1582-10-15T00:00:00Z"))
                .andExpect(jsonPath("$.endsAt").value("9999-12-31T23:59:59.999999Z"));

        Integer afterBoundary = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM course WHERE creator_id = ?",
                Integer.class,
                creatorId
        );
        assertThat(afterBoundary).isEqualTo(before + 1);
    }

    @Test
    void rejectsNonCanonicalAndOutOfRangePublicCatalogCursors() throws Exception {
        List<String> invalidCursors = List.of(
                rawCursor(Instant.parse("2026-09-01T00:00:00Z").getEpochSecond(), 1, 1),
                rawCursor(Instant.parse("2026-09-01T00:00:00Z").getEpochSecond(), 1_000_000_000, 1),
                rawCursor(MySqlDateTime6.MAX.plusNanos(1_000).getEpochSecond(), 0, 1),
                "A".repeat(129)
        );

        for (String cursor : invalidCursors) {
            mockMvc.perform(get("/api/v1/classes").param("cursor", cursor))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
    }

    @Test
    void cursorCodecOnlyEmitsCanonicalPersistentPoints() {
        CursorPoint point = new CursorPoint(
                MySqlDateTime6.MAX,
                Long.MAX_VALUE
        );

        assertThat(cursorCodec.decode(cursorCodec.encode(point))).isEqualTo(point);
        assertThatThrownBy(() -> cursorCodec.encode(new CursorPoint(
                Instant.parse("2026-09-01T00:00:00.000000001Z"),
                42L
        ))).isInstanceOf(IllegalArgumentException.class);
    }

    private long createClass(long creatorId, String title, String amount) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/classes")
                        .header("X-User-Id", creatorId)
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(courseJson(title, amount)))
                .andExpect(status().isCreated())
                .andReturn();
        return number(result, "$.id");
    }

    private void open(long creatorId, long classId) throws Exception {
        mockMvc.perform(post("/api/v1/classes/{classId}/open", classId)
                        .header("X-User-Id", creatorId))
                .andExpect(status().isOk());
    }

    private long number(MvcResult result, String path) throws Exception {
        Number value = JsonPath.read(result.getResponse().getContentAsString(), path);
        return value.longValue();
    }

    private String key() {
        return "course-" + UUID.randomUUID();
    }

    private String courseJson(String title, String amount) {
        return courseJsonWithPrice(title, amount, "USD");
    }

    private String courseJsonWithPrice(String title, String amount, String currency) {
        return """
                {
                  "title": "%s",
                  "description": "A precise integration test class",
                  "price": {"amount": "%s", "currency": "%s"},
                  "capacity": 2,
                  "startsAt": "2026-09-01T00:00:00Z",
                  "endsAt": "2026-09-02T00:00:00Z"
                }
                """.formatted(title, amount, currency);
    }

    private String courseJsonWithPeriod(String title, String startsAt, String endsAt) {
        return """
                {
                  "title": "%s",
                  "description": "A precise integration test class",
                  "price": {"amount": "10.00", "currency": "USD"},
                  "capacity": 2,
                  "startsAt": "%s",
                  "endsAt": "%s"
                }
                """.formatted(title, startsAt, endsAt);
    }

    private String rawCursor(long epochSecond, int nano, long id) {
        String value = epochSecond + ":" + nano + ":" + id;
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.getBytes(StandardCharsets.US_ASCII));
    }
}
