package io.liveklass.enrollment.common.time;

import java.time.Instant;

public interface TransactionTimeProvider {

    Instant now();
}
