package io.liveklass.enrollment.waitingroom.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.liveklass.enrollment.common.config.LiveklassProperties;
import io.liveklass.enrollment.waitingroom.web.WaitingRoomTicketCodec.Ticket;
import io.liveklass.enrollment.waitingroom.web.WaitingRoomTicketCodec.TicketPhase;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class WaitingRoomTicketCodecTest {

    private final WaitingRoomTicketCodec codec = codec();

    @Test
    void roundTripsAValidTicketAndRejectsTampering() {
        Instant now = Instant.parse("2026-08-15T00:00:00Z");
        Ticket ticket = new Ticket(
                TicketPhase.QUEUED,
                10,
                2,
                31,
                now,
                now.plusSeconds(120)
        );

        String encoded = codec.encode(ticket);

        assertThat(codec.decode(encoded, now)).contains(ticket);
        assertThat(codec.decode(encoded.substring(0, encoded.length() - 1) + "A", now)).isEmpty();
        assertThat(codec.decode(encoded, now.plusSeconds(120))).isEmpty();
    }

    @Test
    void preservesSubSecondAdmissionExpiryWithoutExtendingTheWindow() {
        Instant issuedAt = Instant.parse("2026-08-15T00:00:00.250Z");
        Ticket ticket = new Ticket(
                TicketPhase.ADMITTED,
                10,
                2,
                31,
                issuedAt,
                issuedAt.plusMillis(750)
        );

        String encoded = codec.encode(ticket);

        assertThat(codec.decode(encoded, issuedAt)).contains(ticket);
        assertThat(codec.decode(encoded, ticket.expiresAt())).isEmpty();
    }

    @Test
    void failsClosedAcrossJvmsWhoseClocksDifferByTwentyFiveSeconds() {
        Instant redisIssuedAt = Instant.parse("2026-08-15T00:00:00Z");
        Ticket ticket = new Ticket(
                TicketPhase.ADMITTED,
                10,
                2,
                31,
                redisIssuedAt,
                redisIssuedAt.plusSeconds(20)
        );
        String encoded = codec.encode(ticket);

        assertThat(codec.decode(encoded, redisIssuedAt)).contains(ticket);
        assertThat(codec.decode(encoded, redisIssuedAt.plusSeconds(25))).isEmpty();
        assertThat(codec.decode(encoded, redisIssuedAt.minusSeconds(25))).isEmpty();
    }

    private WaitingRoomTicketCodec codec() {
        LiveklassProperties properties = new LiveklassProperties();
        properties.getWaitingRoom().setTicketSecret("unit-test-waiting-room-secret-32-bytes");
        return new WaitingRoomTicketCodec(properties);
    }
}
