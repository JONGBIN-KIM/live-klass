package io.liveklass.enrollment.waitingroom.web;

import io.liveklass.enrollment.common.config.LiveklassProperties;
import io.liveklass.enrollment.waitingroom.application.WaitingRoomService;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomAdmissionAttempt;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomJoin;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomSnapshot;
import io.liveklass.enrollment.waitingroom.web.WaitingRoomTicketCodec.Ticket;
import io.liveklass.enrollment.waitingroom.web.WaitingRoomTicketCodec.TicketPhase;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

@Component
public class WaitingRoomAdmissionInterceptor implements HandlerInterceptor {

    private final WaitingRoomService waitingRoomService;
    private final WaitingRoomTicketCodec ticketCodec;
    private final LiveklassProperties properties;
    private final Clock clock;

    public WaitingRoomAdmissionInterceptor(
            WaitingRoomService waitingRoomService,
            WaitingRoomTicketCodec ticketCodec,
            LiveklassProperties properties,
            Clock waitingRoomClock
    ) {
        this.waitingRoomService = waitingRoomService;
        this.ticketCodec = ticketCodec;
        this.properties = properties;
        this.clock = waitingRoomClock;
    }

    @Override
    public boolean preHandle(
            HttpServletRequest request,
            HttpServletResponse response,
            Object handler
    ) throws IOException {
        boolean headRequest = "HEAD".equals(request.getMethod());
        if (!"GET".equals(request.getMethod()) && !headRequest) {
            return true;
        }

        long courseId;
        try {
            Object attribute = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
            if (!(attribute instanceof Map<?, ?> variables)) {
                return true;
            }
            courseId = Long.parseLong(String.valueOf(variables.get("classId")));
        } catch (NumberFormatException | NullPointerException exception) {
            return true;
        }

        // An OFF detail cached before a later ON transition would bypass this origin gate.
        // Without an edge purge/gate contract, every detail response must remain private.
        protectFromSharedCaches(response);
        Optional<WaitingRoomSnapshot> active = waitingRoomService.activeSnapshot(courseId);
        if (active.isEmpty()) {
            return true;
        }
        if (!acceptsJson(request)) {
            response.setStatus(HttpStatus.NOT_ACCEPTABLE.value());
            protectFromSharedCaches(response);
            return false;
        }

        Instant now = clock.instant();
        WaitingRoomSnapshot snapshot = active.get();
        Optional<Ticket> existing = ticket(request, courseId, snapshot.generation(), now);
        if (existing.isPresent()) {
            Ticket ticket = existing.get();
            if (ticket.phase() == TicketPhase.ADMITTED) {
                response.setHeader("X-Waiting-Room", "admitted");
                return true;
            }
            if (ticket.queueNumber() <= snapshot.servingNumber()) {
                WaitingRoomAdmissionAttempt attempt = waitingRoomService.tryAdmit(
                        courseId,
                        ticket.generation(),
                        ticket.queueNumber()
                );
                if (attempt.admitted()) {
                    admit(request, response, ticket, attempt);
                    return true;
                }
                return waiting(request, response, ticket, attempt.snapshot(), now);
            }
            return waiting(request, response, ticket, snapshot, now);
        }

        Optional<WaitingRoomJoin> issued = waitingRoomService.issueIfStillActive(courseId);
        if (issued.isEmpty()) {
            return true;
        }
        WaitingRoomJoin join = issued.get();
        Ticket queued = new Ticket(
                TicketPhase.QUEUED,
                courseId,
                join.snapshot().generation(),
                join.queueNumber(),
                now,
                now.plus(properties.getWaitingRoom().getQueuedTicketTtl())
        );
        return waiting(request, response, queued, join.snapshot(), now);
    }

    private Optional<Ticket> ticket(
            HttpServletRequest request,
            long courseId,
            long generation,
            Instant now
    ) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return Optional.empty();
        }
        return Arrays.stream(cookies)
                .filter(cookie -> properties.getWaitingRoom().getCookieName().equals(cookie.getName()))
                .map(Cookie::getValue)
                .map(value -> ticketCodec.decode(value, now))
                .flatMap(Optional::stream)
                .filter(ticket -> ticket.courseId() == courseId)
                .filter(ticket -> ticket.generation() == generation)
                .min(Comparator.comparing(Ticket::phase).reversed());
    }

    private void admit(
            HttpServletRequest request,
            HttpServletResponse response,
            Ticket queued,
            WaitingRoomAdmissionAttempt attempt
    ) {
        Ticket admitted = new Ticket(
                TicketPhase.ADMITTED,
                queued.courseId(),
                queued.generation(),
                queued.queueNumber(),
                attempt.admissionIssuedAt(),
                attempt.admissionIssuedAt().plus(attempt.admissionTtl())
        );
        setTicketCookie(request, response, admitted, attempt.admissionTtl());
        response.setHeader("X-Waiting-Room", "admitted");
    }

    private boolean waiting(
            HttpServletRequest request,
            HttpServletResponse response,
            Ticket ticket,
            WaitingRoomSnapshot snapshot,
            Instant now
    ) throws IOException {
        waitingRoomService.recordWaitingResponse();
        Ticket refreshed = new Ticket(
                TicketPhase.QUEUED,
                ticket.courseId(),
                ticket.generation(),
                ticket.queueNumber(),
                now,
                now.plus(properties.getWaitingRoom().getQueuedTicketTtl())
        );
        setTicketCookie(
                request,
                response,
                refreshed,
                properties.getWaitingRoom().getQueuedTicketTtl()
        );
        boolean eligibilityReached = ticket.queueNumber() <= snapshot.servingNumber();
        long notYetServed = Math.max(1, ticket.queueNumber() - snapshot.servingNumber());
        long peopleAhead = notYetServed - 1;
        long estimatedWaitSeconds = Math.max(
                1,
                (long) Math.ceil(notYetServed / snapshot.admissionsPerSecond())
        );
        int retryAfterSeconds = (int) Math.clamp(estimatedWaitSeconds, 1, 10);

        response.setStatus(HttpStatus.ACCEPTED.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        protectFromSharedCaches(response);
        response.setHeader(HttpHeaders.RETRY_AFTER, Integer.toString(retryAfterSeconds));
        response.setHeader("X-Waiting-Room", "waiting");
        if (!"HEAD".equals(request.getMethod())) {
            response.getWriter().write("""
                {"status":"WAITING","courseId":%d,"generation":%d,"queueNumber":%d,"servingNumber":%d,"eligibilityReached":%s,"peopleAhead":%d,"estimatedWaitSeconds":%d,"retryAfterSeconds":%d,"admissionWindowSeconds":%d,"serverTime":"%s"}
                """.formatted(
                snapshot.courseId(),
                snapshot.generation(),
                ticket.queueNumber(),
                snapshot.servingNumber(),
                eligibilityReached,
                peopleAhead,
                estimatedWaitSeconds,
                retryAfterSeconds,
                snapshot.reentryWindowSeconds(),
                now
            ).trim());
        }
        return false;
    }

    private void setTicketCookie(
            HttpServletRequest request,
            HttpServletResponse response,
            Ticket ticket,
            Duration remainingTtl
    ) {
        if (remainingTtl.isZero() || remainingTtl.isNegative()) {
            throw new IllegalStateException("Cannot set an already expired waiting-room ticket");
        }
        long maxAgeSeconds = Math.max(1, Math.ceilDiv(remainingTtl.toMillis(), 1_000L));
        ResponseCookie cookie = ResponseCookie.from(
                        properties.getWaitingRoom().getCookieName(),
                        ticketCodec.encode(ticket)
                )
                .httpOnly(true)
                .secure(properties.getWaitingRoom().isSecureCookie() || request.isSecure())
                .sameSite("Lax")
                .path("/api/v1/classes/" + ticket.courseId())
                .maxAge(Duration.ofSeconds(maxAgeSeconds))
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private void protectFromSharedCaches(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store, private");
        response.setHeader(HttpHeaders.VARY, HttpHeaders.COOKIE + ", " + HttpHeaders.ACCEPT);
    }

    private boolean acceptsJson(HttpServletRequest request) {
        String accept = request.getHeader(HttpHeaders.ACCEPT);
        if (accept == null || accept.isBlank()) {
            return true;
        }
        try {
            int bestSpecificity = -1;
            double bestQuality = 0;
            for (MediaType mediaType : MediaType.parseMediaTypes(accept)) {
                if (!mediaType.isCompatibleWith(MediaType.APPLICATION_JSON)) {
                    continue;
                }
                int specificity = jsonSpecificity(mediaType);
                if (specificity > bestSpecificity) {
                    bestSpecificity = specificity;
                    bestQuality = mediaType.getQualityValue();
                } else if (specificity == bestSpecificity) {
                    bestQuality = Math.max(bestQuality, mediaType.getQualityValue());
                }
            }
            return bestSpecificity >= 0 && bestQuality > 0;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private int jsonSpecificity(MediaType mediaType) {
        int typeSpecificity = mediaType.isWildcardType() ? 0 : 2;
        int subtypeSpecificity = mediaType.isWildcardSubtype() ? 0 : 2;
        return typeSpecificity + subtypeSpecificity;
    }
}
