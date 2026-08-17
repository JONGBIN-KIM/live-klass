package io.liveklass.enrollment.waitingroom.web;

import io.liveklass.enrollment.common.config.LiveklassProperties;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

@Component
public class WaitingRoomTicketCodec {

    private static final String VERSION = "v2";
    private static final String LEGACY_VERSION = "v1";
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final long MAX_FUTURE_SKEW_SECONDS = 1;
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private final SecretKeySpec signingKey;

    public WaitingRoomTicketCodec(LiveklassProperties properties) {
        byte[] secret = properties.getWaitingRoom()
                .getTicketSecret()
                .getBytes(StandardCharsets.UTF_8);
        if (secret.length == 0) {
            secret = "waiting-room-disabled-placeholder".getBytes(StandardCharsets.UTF_8);
        }
        this.signingKey = new SecretKeySpec(secret, HMAC_ALGORITHM);
    }

    public String encode(Ticket ticket) {
        String payload = String.join(
                "|",
                VERSION,
                ticket.phase().name(),
                Long.toString(ticket.courseId()),
                Long.toString(ticket.generation()),
                Long.toString(ticket.queueNumber()),
                Long.toString(ticket.issuedAt().toEpochMilli()),
                Long.toString(ticket.expiresAt().toEpochMilli())
        );
        byte[] payloadBytes = payload.getBytes(StandardCharsets.US_ASCII);
        return ENCODER.encodeToString(payloadBytes) + "." + ENCODER.encodeToString(sign(payloadBytes));
    }

    public Optional<Ticket> decode(String encoded, Instant now) {
        if (encoded == null || encoded.length() > 512) {
            return Optional.empty();
        }
        int separator = encoded.indexOf('.');
        if (separator <= 0 || separator != encoded.lastIndexOf('.')) {
            return Optional.empty();
        }
        try {
            byte[] payload = DECODER.decode(encoded.substring(0, separator));
            byte[] suppliedSignature = DECODER.decode(encoded.substring(separator + 1));
            if (!MessageDigest.isEqual(sign(payload), suppliedSignature)) {
                return Optional.empty();
            }
            String[] parts = new String(payload, StandardCharsets.US_ASCII).split("\\|", -1);
            if (parts.length != 7
                    || (!VERSION.equals(parts[0]) && !LEGACY_VERSION.equals(parts[0]))) {
                return Optional.empty();
            }
            boolean legacy = LEGACY_VERSION.equals(parts[0]);
            Ticket ticket = new Ticket(
                    TicketPhase.valueOf(parts[1]),
                    Long.parseLong(parts[2]),
                    Long.parseLong(parts[3]),
                    Long.parseLong(parts[4]),
                    instant(Long.parseLong(parts[5]), legacy),
                    instant(Long.parseLong(parts[6]), legacy)
            );
            if (ticket.issuedAt().isAfter(now.plusSeconds(MAX_FUTURE_SKEW_SECONDS))
                    || !ticket.expiresAt().isAfter(now)) {
                return Optional.empty();
            }
            return Optional.of(ticket);
        } catch (IllegalArgumentException exception) {
            return Optional.empty();
        }
    }

    private Instant instant(long value, boolean legacy) {
        return legacy ? Instant.ofEpochSecond(value) : Instant.ofEpochMilli(value);
    }

    private byte[] sign(byte[] payload) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(signingKey);
            return mac.doFinal(payload);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("HMAC-SHA-256 is unavailable", exception);
        }
    }

    public enum TicketPhase {
        QUEUED,
        ADMITTED
    }

    public record Ticket(
            TicketPhase phase,
            long courseId,
            long generation,
            long queueNumber,
            Instant issuedAt,
            Instant expiresAt
    ) {

        public Ticket {
            phase = java.util.Objects.requireNonNull(phase, "phase must not be null");
            if (courseId <= 0 || generation <= 0 || queueNumber <= 0) {
                throw new IllegalArgumentException("Waiting-room ticket values must be positive");
            }
            if (issuedAt == null || expiresAt == null || !expiresAt.isAfter(issuedAt)) {
                throw new IllegalArgumentException("Waiting-room ticket time range is invalid");
            }
        }
    }
}
