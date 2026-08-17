package io.liveklass.enrollment.enrollment.application.port;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

public interface ExpirationWorkRepository {

    List<ExpirationCandidate> claimNextBatch(int batchSize, Duration leaseDuration);

    boolean renewLease(ExpirationCandidate candidate, Duration leaseDuration);

    boolean lockClaimForProcessing(ExpirationCandidate candidate);

    boolean acknowledge(ExpirationCandidate candidate);

    boolean releaseForRetry(ExpirationCandidate candidate, Duration retryDelay);

    record ExpirationCandidate(
            long courseId,
            long enrollmentId,
            Instant holdExpiresAt,
            String claimToken,
            int attemptCount
    ) {
    }
}
