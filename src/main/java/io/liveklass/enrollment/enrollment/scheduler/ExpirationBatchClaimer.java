package io.liveklass.enrollment.enrollment.scheduler;

import io.liveklass.enrollment.common.config.LiveklassProperties;
import io.liveklass.enrollment.enrollment.application.port.ExpirationWorkRepository;
import io.liveklass.enrollment.enrollment.application.port.ExpirationWorkRepository.ExpirationCandidate;
import java.time.Duration;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ExpirationBatchClaimer {

    private final ExpirationWorkRepository workRepository;
    private final LiveklassProperties properties;

    public ExpirationBatchClaimer(
            ExpirationWorkRepository workRepository,
            LiveklassProperties properties
    ) {
        this.workRepository = workRepository;
        this.properties = properties;
    }

    @Transactional
    public List<ExpirationCandidate> claim() {
        return workRepository.claimNextBatch(
                properties.getExpiration().getBatchSize(),
                properties.getExpiration().getLeaseDuration()
        );
    }

    @Transactional
    public boolean renewLease(ExpirationCandidate candidate) {
        return workRepository.renewLease(
                candidate,
                properties.getExpiration().getLeaseDuration()
        );
    }

    @Transactional
    public boolean acknowledge(ExpirationCandidate candidate) {
        return workRepository.acknowledge(candidate);
    }

    @Transactional
    public boolean releaseForRetry(ExpirationCandidate candidate) {
        Duration base = properties.getExpiration().getRetryBaseDelay();
        Duration maximum = properties.getExpiration().getRetryMaxDelay();
        int exponent = Math.min(candidate.attemptCount() - 1, 20);
        long multiplier = 1L << Math.max(exponent, 0);
        Duration delay;
        try {
            delay = base.multipliedBy(multiplier);
        } catch (ArithmeticException exception) {
            delay = maximum;
        }
        return workRepository.releaseForRetry(
                candidate,
                delay.compareTo(maximum) > 0 ? maximum : delay
        );
    }
}
