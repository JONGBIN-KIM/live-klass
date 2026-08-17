package io.liveklass.enrollment.waitingroom.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.awaitility.Awaitility.await;

import com.jayway.jsonpath.JsonPath;
import io.liveklass.enrollment.support.MySqlIntegrationTest;
import io.liveklass.enrollment.waitingroom.application.WaitingRoomRegistry;
import io.liveklass.enrollment.waitingroom.application.port.WaitingRoomStore;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomManualOverride;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomMode;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

class WaitingRoomApiIntegrationTest extends MySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private WaitingRoomStore store;

    @Autowired
    private WaitingRoomRegistry registry;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @BeforeEach
    void resetWaitingRoom() {
        try (RedisConnection connection = redisTemplate.getConnectionFactory().getConnection()) {
            connection.serverCommands().flushAll();
        }
        registry.clear();
        registry.markSuccessfulSync(Instant.now(), registry.failureVersion());
    }

    @Test
    void servesTheOperatorAndStorefrontApplicationsWithoutAuthentication() throws Exception {
        mockMvc.perform(get("/admin/waiting-room.html"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, "text/html"));
        mockMvc.perform(get("/store/course.html"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, "text/html"));
        mockMvc.perform(get("/assets/admin-waiting-room.js"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, org.hamcrest.Matchers.containsString(
                        "javascript"
                )));
    }

    @Test
    void gatesOnlyTheActiveCourseDetailAndAllowsConfiguredReentry() throws Exception {
        long ownerId = 81_001L;
        long classId = createOpenClass(ownerId, "Influencer launch");
        long otherClassId = createOpenClass(ownerId, "Ordinary catalog item");
        enable(ownerId, classId, 20, 20, 30);

        mockMvc.perform(get("/api/v1/classes"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("X-Waiting-Room"));

        MvcResult waiting = mockMvc.perform(get("/api/v1/classes/{classId}", classId)
                        .queryParam("utm_source", "influencer")
                        .secure(true))
                .andExpect(status().isAccepted())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store, private"))
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "1"))
                .andExpect(header().string("X-Waiting-Room", "waiting"))
                .andExpect(header().string(
                        HttpHeaders.SET_COOKIE,
                        org.hamcrest.Matchers.containsString("Secure")
                ))
                .andExpect(jsonPath("$.status").value("WAITING"))
                .andExpect(jsonPath("$.queueNumber").value(1))
                .andExpect(jsonPath("$.eligibilityReached").value(false))
                .andExpect(jsonPath("$.admissionWindowSeconds").value(30))
                .andReturn();
        String queuedCookie = cookieValue(waiting);
        assertThat(waiting.getResponse().getHeader(HttpHeaders.SET_COOKIE))
                .contains("Path=/api/v1/classes/" + classId)
                .contains("Max-Age=7200")
                .contains("Secure")
                .contains("HttpOnly")
                .contains("SameSite=Lax");

        mockMvc.perform(get("/api/v1/classes/{classId}", otherClassId))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("X-Waiting-Room"))
                .andExpect(jsonPath("$.id").value(otherClassId));

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            long courseEpoch = registry.captureEpoch(classId);
            registry.apply(store.tick(classId), courseEpoch);
            assertThat(registry.activeSnapshot(classId).orElseThrow().servingNumber())
                    .isGreaterThanOrEqualTo(1);
        });
        String stateKey = redisTemplate.keys("liveklass:waiting-room:*").stream()
                .filter(key -> key.endsWith(":course:" + classId + ":state"))
                .findFirst()
                .orElseThrow();
        redisTemplate.opsForHash().put(stateKey, "admission_credit_units", "0");
        redisTemplate.opsForHash().put(
                stateKey,
                "admission_refill_us",
                Long.toString(Math.multiplyExact(
                        Instant.now().plusSeconds(60).getEpochSecond(),
                        1_000_000L
                ))
        );
        MvcResult stillWaiting = mockMvc.perform(get("/api/v1/classes/{classId}", classId)
                        .secure(true)
                        .cookie(new Cookie("LK_WAITING_ROOM", queuedCookie)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.eligibilityReached").value(true))
                .andExpect(jsonPath("$.peopleAhead").value(0))
                .andReturn();
        assertThat(stillWaiting.getResponse().getHeader(HttpHeaders.SET_COOKIE))
                .contains("Max-Age=7200");
        redisTemplate.opsForHash().put(stateKey, "admission_credit_units", "1000000");
        MvcResult admitted = mockMvc.perform(get("/api/v1/classes/{classId}", classId)
                        .secure(true)
                        .cookie(new Cookie("LK_WAITING_ROOM", queuedCookie)))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Waiting-Room", "admitted"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store, private"))
                .andExpect(header().string(HttpHeaders.VARY, "Cookie, Accept"))
                .andExpect(jsonPath("$.id").value(classId))
                .andReturn();
        String admittedCookie = cookieValue(admitted);
        assertThat(admitted.getResponse().getHeader(HttpHeaders.SET_COOKIE))
                .contains("Path=/api/v1/classes/" + classId)
                .containsPattern("Max-Age=(29|30)")
                .contains("Secure")
                .contains("HttpOnly")
                .contains("SameSite=Lax");

        mockMvc.perform(get("/api/v1/classes/{classId}", classId)
                        .secure(true)
                        .cookie(new Cookie("LK_WAITING_ROOM", queuedCookie)))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Waiting-Room", "admitted"));

        mockMvc.perform(get("/api/v1/classes/{classId}", classId)
                        .secure(true)
                        .cookie(new Cookie("LK_WAITING_ROOM", admittedCookie)))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Waiting-Room", "admitted"));

        redisTemplate.opsForHash().delete(stateKey, "admission_rate_per_second");
        mockMvc.perform(get("/api/v1/classes/{classId}", classId)
                        .secure(true)
                        .cookie(new Cookie("LK_WAITING_ROOM", admittedCookie)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "1"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store, private"))
                .andExpect(header().string(HttpHeaders.VARY, "Cookie, Accept"));
    }

    @Test
    void rejectsTamperingAndInvalidatesOldTicketsAcrossGenerations() throws Exception {
        long ownerId = 81_002L;
        long classId = createOpenClass(ownerId, "Generation reset");
        enable(ownerId, classId, 20, 20, 30);

        MvcResult first = mockMvc.perform(get("/api/v1/classes/{classId}", classId))
                .andExpect(status().isAccepted())
                .andReturn();
        String original = cookieValue(first);
        long firstGeneration = JsonPath.read(
                first.getResponse().getContentAsString(),
                "$.generation"
        );

        mockMvc.perform(get("/api/v1/classes/{classId}", classId)
                        .cookie(new Cookie("LK_WAITING_ROOM", "x" + original)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.queueNumber").value(2));

        disable(ownerId, classId);
        enable(ownerId, classId, 20, 20, 30);
        mockMvc.perform(get("/api/v1/classes/{classId}", classId)
                .cookie(new Cookie("LK_WAITING_ROOM", original)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.generation").value(firstGeneration + 1))
                .andExpect(jsonPath("$.queueNumber").value(1));
    }

    @Test
    void requiresAuthenticationAndCourseOwnershipForOperations() throws Exception {
        long ownerId = 81_003L;
        long classId = createOpenClass(ownerId, "Owner control");
        String body = manualOverrideBody("FORCE_ON", 20, 20, 20);

        mockMvc.perform(get("/api/v1/admin/waiting-rooms"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));

        mockMvc.perform(put("/api/v1/admin/waiting-rooms/{classId}", classId)
                        .header("X-User-Id", ownerId + 1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("NOT_CLASS_OWNER"));

        enable(ownerId, classId, 20, 20, 30);
        mockMvc.perform(get("/api/v1/admin/waiting-rooms")
                        .header("X-User-Id", ownerId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.featureEnabled").value(true))
                .andExpect(jsonPath("$.summaryScope").value("CURRENT_PAGE"))
                .andExpect(jsonPath("$.items[0].courseId").value(classId))
                .andExpect(jsonPath("$.items[0].mode").value("ON"))
                .andExpect(jsonPath("$.items[0].admissionRatePerSecond").value(20.0));
    }

    @Test
    void disablingRestoresTheOriginalAnonymousDetailContract() throws Exception {
        long ownerId = 81_004L;
        long classId = createOpenClass(ownerId, "Disable bypass");

        mockMvc.perform(get("/api/v1/classes/{classId}", classId))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store, private"))
                .andExpect(header().string(HttpHeaders.VARY, "Cookie, Accept"));

        enable(ownerId, classId, 20, 20, 30);
        mockMvc.perform(get("/api/v1/classes/{classId}", classId))
                .andExpect(status().isAccepted());

        disable(ownerId, classId);

        mockMvc.perform(get("/api/v1/classes/{classId}", classId))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store, private"))
                .andExpect(header().string(HttpHeaders.VARY, "Cookie, Accept"))
                .andExpect(jsonPath("$.id").value(classId));
    }

    @Test
    void manualOverrideHasPriorityOverAutomaticSignals() throws Exception {
        long ownerId = 81_014L;
        long classId = createOpenClass(ownerId, "Automatic signal priority");

        mockMvc.perform(put(
                        "/api/v1/admin/waiting-rooms/{classId}/automatic-mode",
                        classId
                )
                        .header("X-User-Id", ownerId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"ON\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("ON"))
                .andExpect(jsonPath("$.automaticMode").value("ON"))
                .andExpect(jsonPath("$.manualOverride").value("AUTO"))
                .andExpect(jsonPath("$.reentryWindowSeconds").value(30));

        mockMvc.perform(put("/api/v1/admin/waiting-rooms/{classId}", classId)
                        .header("X-User-Id", ownerId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(manualOverrideBody("FORCE_OFF", 20, 20, 30)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("OFF"))
                .andExpect(jsonPath("$.automaticMode").value("ON"))
                .andExpect(jsonPath("$.manualOverride").value("FORCE_OFF"));

        mockMvc.perform(put(
                        "/api/v1/admin/waiting-rooms/{classId}/automatic-mode",
                        classId
                )
                        .header("X-User-Id", ownerId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"OFF\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("OFF"))
                .andExpect(jsonPath("$.automaticMode").value("OFF"));

        mockMvc.perform(put(
                        "/api/v1/admin/waiting-rooms/{classId}/automatic-mode",
                        classId
                )
                        .header("X-User-Id", ownerId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"ON\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("OFF"))
                .andExpect(jsonPath("$.automaticMode").value("ON"));

        mockMvc.perform(put("/api/v1/admin/waiting-rooms/{classId}", classId)
                        .header("X-User-Id", ownerId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(manualOverrideBody("AUTO", 20, 20, 30)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("ON"))
                .andExpect(jsonPath("$.automaticMode").value("ON"))
                .andExpect(jsonPath("$.manualOverride").value("AUTO"));
    }

    @Test
    void authoritativeRedisModeOverridesEitherDirectionOfStaleLocalState() throws Exception {
        long ownerId = 81_013L;
        long classId = createOpenClass(ownerId, "Authoritative Redis gate");
        var active = forceOnStore(classId, 20, 20, 30);
        registry.clear();
        registry.markSuccessfulSync(Instant.now(), registry.failureVersion());

        mockMvc.perform(get("/api/v1/classes/{classId}", classId))
                .andExpect(status().isAccepted())
                .andExpect(header().string("X-Waiting-Room", "waiting"));

        forceOffStore(classId);
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(registry.knownSnapshot(classId))
                        .hasValueSatisfying(snapshot ->
                                assertThat(snapshot.mode()).isEqualTo(WaitingRoomMode.OFF))
        );
        registry.clear();
        registry.markSuccessfulSync(Instant.now(), registry.failureVersion());
        registry.apply(active, registry.captureEpoch(classId));
        assertThat(registry.activeSnapshot(classId)).contains(active);

        mockMvc.perform(get("/api/v1/classes/{classId}", classId))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("X-Waiting-Room"))
                .andExpect(jsonPath("$.id").value(classId));
    }

    @Test
    void keepsAnActiveGateAfterCourseClosureUntilTheOwnerExplicitlyDisablesIt()
            throws Exception {
        long ownerId = 81_009L;
        long classId = createOpenClass(ownerId, "Closed recruitment with protected detail");
        enable(ownerId, classId, 20, 20, 30);

        mockMvc.perform(post("/api/v1/classes/{classId}/close", classId)
                        .header("X-User-Id", ownerId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));

        mockMvc.perform(get("/api/v1/classes/{classId}", classId))
                .andExpect(status().isAccepted())
                .andExpect(header().string("X-Waiting-Room", "waiting"));

        disable(ownerId, classId);

        mockMvc.perform(get("/api/v1/classes/{classId}", classId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
    }

    @Test
    void propagatesRemoteModeChangesThroughRedisPubSub() {
        long classId = 81_005L;
        forceOnStore(classId, 20, 20, 30);
        registry.clear();

        forceOnStore(classId, 21, 21, 30);

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(registry.activeSnapshot(classId))
                        .hasValueSatisfying(snapshot ->
                                assertThat(snapshot.mode()).isEqualTo(WaitingRoomMode.ON))
        );

        forceOffStore(classId);

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            assertThat(registry.activeSnapshot(classId)).isEmpty();
            assertThat(registry.knownSnapshot(classId))
                    .hasValueSatisfying(snapshot ->
                            assertThat(snapshot.mode()).isEqualTo(WaitingRoomMode.OFF));
        });
    }

    @Test
    void failsClosedAndPreventsSharedCachingWhenModeStateIsUnhealthy() throws Exception {
        long ownerId = 81_006L;
        long classId = createOpenClass(ownerId, "Fail closed detail");
        enable(ownerId, classId, 20, 20, 30);
        String stateKey = redisTemplate.keys("liveklass:waiting-room:*").stream()
                .filter(key -> key.endsWith(":course:" + classId + ":state"))
                .findFirst()
                .orElseThrow();
        redisTemplate.opsForHash().delete(stateKey, "admission_rate_per_second");

        mockMvc.perform(get("/api/v1/classes/{classId}", classId))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "1"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store, private"))
                .andExpect(header().string(HttpHeaders.VARY, "Cookie, Accept"))
                .andExpect(jsonPath("$.code").value("WAITING_ROOM_UNAVAILABLE"));
    }

    @Test
    void scopesAdminRowsAndSummaryToTheAuthenticatedCreator() throws Exception {
        long firstOwner = 81_007L;
        long secondOwner = 81_008L;
        long firstClass = createOpenClass(firstOwner, "First creator class");
        long secondClass = createOpenClass(secondOwner, "Second creator class");
        enable(firstOwner, firstClass, 20, 20, 30);
        enable(secondOwner, secondClass, 20, 20, 30);

        mockMvc.perform(get("/api/v1/admin/waiting-rooms")
                        .header("X-User-Id", firstOwner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summaryScope").value("CURRENT_PAGE"))
                .andExpect(jsonPath("$.activeRoomCount").value(1))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].courseId").value(firstClass));
    }

    @Test
    void gatesHeadAndRejectsUnsupportedRepresentationsBeforeIssuingANumber() throws Exception {
        long ownerId = 81_010L;
        long classId = createOpenClass(ownerId, "HTTP semantics");
        enable(ownerId, classId, 20, 20, 30);

        mockMvc.perform(head("/api/v1/classes/{classId}", classId)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isAccepted())
                .andExpect(header().string("X-Waiting-Room", "waiting"))
                .andExpect(header().exists(HttpHeaders.SET_COOKIE))
                .andExpect(result -> assertThat(result.getResponse().getContentAsByteArray()).isEmpty());

        mockMvc.perform(get("/api/v1/classes/{classId}", classId)
                        .accept(MediaType.APPLICATION_XML))
                .andExpect(status().isNotAcceptable())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));

        mockMvc.perform(get("/api/v1/classes/{classId}", classId)
                        .header(HttpHeaders.ACCEPT, "application/json;q=0"))
                .andExpect(status().isNotAcceptable())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));

        mockMvc.perform(get("/api/v1/classes/{classId}", classId)
                        .header(HttpHeaders.ACCEPT, "application/json;q=0, */*;q=1"))
                .andExpect(status().isNotAcceptable())
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));

        mockMvc.perform(get("/api/v1/classes/{classId}", classId)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.queueNumber").value(2));
    }

    @Test
    void roundsAOneSecondAdmissionTtlUpForCookieMaxAgeWithoutExtendingTheTicket() throws Exception {
        long ownerId = 81_012L;
        long classId = createOpenClass(ownerId, "One second admission window");
        enable(ownerId, classId, 1, 1, 1);
        MvcResult waiting = mockMvc.perform(get("/api/v1/classes/{classId}", classId))
                .andExpect(status().isAccepted())
                .andReturn();
        String queuedCookie = cookieValue(waiting);
        String stateKey = redisTemplate.keys("liveklass:waiting-room:*").stream()
                .filter(key -> key.endsWith(":course:" + classId + ":state"))
                .findFirst()
                .orElseThrow();
        redisTemplate.opsForHash().put(stateKey, "serving", "1");
        redisTemplate.opsForHash().put(stateKey, "admission_credit_units", "1000000");
        redisTemplate.opsForHash().put(
                stateKey,
                "admission_refill_us",
                Long.toString(Math.multiplyExact(
                        Instant.now().plusSeconds(60).getEpochSecond(),
                        1_000_000L
                ))
        );
        long courseEpoch = registry.captureEpoch(classId);
        registry.apply(store.find(classId).orElseThrow(), courseEpoch);

        MvcResult admitted = mockMvc.perform(get("/api/v1/classes/{classId}", classId)
                        .cookie(new Cookie("LK_WAITING_ROOM", queuedCookie)))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Waiting-Room", "admitted"))
                .andReturn();

        assertThat(admitted.getResponse().getHeader(HttpHeaders.SET_COOKIE))
                .contains("Max-Age=1");
    }

    @Test
    void rendersACachedOffTombstoneAsUnknownWhileRedisHealthIsUnavailable() throws Exception {
        long ownerId = 81_011L;
        long classId = createOpenClass(ownerId, "Unknown control state");
        enable(ownerId, classId, 20, 20, 30);
        disable(ownerId, classId);
        registry.markFailure(Instant.now());

        mockMvc.perform(get("/api/v1/admin/waiting-rooms")
                        .header("X-User-Id", ownerId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storeAvailable").value(false))
                .andExpect(jsonPath("$.items[0].courseId").value(classId))
                .andExpect(jsonPath("$.items[0].stateKnown").value(false))
                .andExpect(jsonPath("$.items[0].mode").value("UNKNOWN"))
                .andExpect(jsonPath("$.items[0].issuedNumber").doesNotExist())
                .andExpect(jsonPath("$.items[0].admissionRatePerSecond").doesNotExist());
    }

    private long createOpenClass(long ownerId, String title) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/v1/classes")
                        .header("X-User-Id", ownerId)
                        .header("Idempotency-Key", "course-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "%s",
                                  "description": "A waiting-room integration fixture",
                                  "price": {"amount": "29.90", "currency": "USD"},
                                  "capacity": 1000,
                                  "startsAt": "2027-01-01T00:00:00Z",
                                  "endsAt": "2027-01-02T00:00:00Z"
                                }
                                """.formatted(title)))
                .andExpect(status().isCreated())
                .andReturn();
        long classId = number(created, "$.id");
        mockMvc.perform(post("/api/v1/classes/{classId}/open", classId)
                        .header("X-User-Id", ownerId))
                .andExpect(status().isOk());
        return classId;
    }

    private void enable(
            long ownerId,
            long classId,
            int admissionRate,
            int burstCapacity,
            int reentryWindowSeconds
    )
            throws Exception {
        mockMvc.perform(put("/api/v1/admin/waiting-rooms/{classId}", classId)
                        .header("X-User-Id", ownerId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(manualOverrideBody(
                                "FORCE_ON",
                                admissionRate,
                                burstCapacity,
                                reentryWindowSeconds
                        )))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("ON"))
                .andExpect(jsonPath("$.manualOverride").value("FORCE_ON"));
    }

    private void disable(long ownerId, long classId) throws Exception {
        mockMvc.perform(put("/api/v1/admin/waiting-rooms/{classId}", classId)
                        .header("X-User-Id", ownerId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(manualOverrideBody("FORCE_OFF", 20, 20, 30)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("OFF"))
                .andExpect(jsonPath("$.manualOverride").value("FORCE_OFF"));
    }

    private String manualOverrideBody(
            String overrideMode,
            int admissionRate,
            int burstCapacity,
            int reentryWindowSeconds
    ) {
        return """
                {"overrideMode":"%s","admissionRatePerSecond":%d,"burstCapacity":%d,"reentryWindowSeconds":%d}
                """.formatted(
                overrideMode,
                admissionRate,
                burstCapacity,
                reentryWindowSeconds
        );
    }

    private io.liveklass.enrollment.waitingroom.domain.WaitingRoomSnapshot forceOnStore(
            long courseId,
            int admissionRate,
            int burstCapacity,
            int reentryWindowSeconds
    ) {
        return store.setManualOverride(
                courseId,
                WaitingRoomManualOverride.FORCE_ON,
                admissionRate,
                burstCapacity,
                reentryWindowSeconds
        );
    }

    private io.liveklass.enrollment.waitingroom.domain.WaitingRoomSnapshot forceOffStore(
            long courseId
    ) {
        return store.setManualOverride(
                courseId,
                WaitingRoomManualOverride.FORCE_OFF,
                20,
                20,
                30
        );
    }

    private String cookieValue(MvcResult result) {
        String setCookie = result.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).isNotBlank();
        return setCookie.substring(setCookie.indexOf('=') + 1, setCookie.indexOf(';'));
    }

    private long number(MvcResult result, String path) throws Exception {
        Number value = JsonPath.read(result.getResponse().getContentAsString(), path);
        return value.longValue();
    }
}
