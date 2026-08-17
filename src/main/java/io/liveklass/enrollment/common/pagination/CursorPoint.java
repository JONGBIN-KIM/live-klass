package io.liveklass.enrollment.common.pagination;

import java.time.Instant;

public record CursorPoint(Instant createdAt, long id) {
}
