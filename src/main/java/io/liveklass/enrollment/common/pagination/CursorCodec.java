package io.liveklass.enrollment.common.pagination;

import io.liveklass.enrollment.common.error.ErrorCode;
import io.liveklass.enrollment.common.error.ServiceException;
import io.liveklass.enrollment.common.time.MySqlDateTime6;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import org.springframework.stereotype.Component;

@Component
public class CursorCodec {

    private static final int MAX_ENCODED_LENGTH = 128;
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    public String encode(CursorPoint point) {
        Objects.requireNonNull(point, "point");
        if (point.id() <= 0 || !MySqlDateTime6.isCanonical(point.createdAt())) {
            throw new IllegalArgumentException("cursor point must be a canonical persistent value");
        }
        return ENCODER.encodeToString(serialize(point).getBytes(StandardCharsets.US_ASCII));
    }

    public CursorPoint decode(String cursor) {
        if (cursor == null) {
            return null;
        }
        if (cursor.length() > MAX_ENCODED_LENGTH) {
            throw invalidCursor();
        }
        if (cursor.isBlank()) {
            return null;
        }

        try {
            byte[] decoded = DECODER.decode(cursor);
            if (!cursor.equals(ENCODER.encodeToString(decoded))) {
                throw invalidCursor();
            }

            String value = new String(decoded, StandardCharsets.US_ASCII);
            String[] parts = value.split(":", -1);
            if (parts.length != 3) {
                throw invalidCursor();
            }
            long epochSecond = Long.parseLong(parts[0]);
            int nano = Integer.parseInt(parts[1]);
            long id = Long.parseLong(parts[2]);
            if (nano < 0 || nano > 999_999_999 || nano % 1_000 != 0 || id <= 0) {
                throw invalidCursor();
            }

            CursorPoint point = new CursorPoint(Instant.ofEpochSecond(epochSecond, nano), id);
            if (!MySqlDateTime6.isCanonical(point.createdAt()) || !value.equals(serialize(point))) {
                throw invalidCursor();
            }
            return point;
        } catch (IllegalArgumentException | DateTimeException exception) {
            throw invalidCursor();
        }
    }

    private String serialize(CursorPoint point) {
        return point.createdAt().getEpochSecond()
                + ":" + point.createdAt().getNano()
                + ":" + point.id();
    }

    private ServiceException invalidCursor() {
        return new ServiceException(ErrorCode.INVALID_REQUEST, "The pagination cursor is invalid");
    }
}
