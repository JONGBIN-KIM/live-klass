package io.liveklass.enrollment.enrollment.scheduler;

import io.liveklass.enrollment.common.config.LiveklassProperties;
import io.liveklass.enrollment.enrollment.application.port.ExpirationWorkRepository.ExpirationCandidate;
import io.liveklass.enrollment.enrollment.scheduler.ExpirationProcessor.ProcessResult;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class ExpirationScheduler {

    private static final Logger log = LoggerFactory.getLogger(ExpirationScheduler.class);

    private final ExpirationBatchClaimer claimer;
    private final ExpirationProcessor processor;
    private final LiveklassProperties properties;
    private final Counter expiredCounter;
    private final Counter failureCounter;
    private final Counter claimedCounter;
    private final Counter lostClaimCounter;
    private final Counter fullBatchCounter;

    public ExpirationScheduler(
            ExpirationBatchClaimer claimer,
            ExpirationProcessor processor,
            LiveklassProperties properties,
            MeterRegistry meterRegistry
    ) {
        this.claimer = claimer;
        this.processor = processor;
        this.properties = properties;
        this.expiredCounter = Counter.builder("liveklass.enrollment.expiration.processed")
                .description("Successfully materialized expired enrollment holds")
                .register(meterRegistry);
        this.failureCounter = Counter.builder("liveklass.enrollment.expiration.failed")
                .description("Failed expiration candidate transactions")
                .register(meterRegistry);
        this.claimedCounter = Counter.builder("liveklass.enrollment.expiration.claimed")
                .description("Expiration candidates claimed for processing")
                .register(meterRegistry);
        this.lostClaimCounter = Counter.builder("liveklass.enrollment.expiration.claim_lost")
                .description("Candidates skipped because their lease token was superseded")
                .register(meterRegistry);
        this.fullBatchCounter = Counter.builder("liveklass.enrollment.expiration.batch.full")
                .description("Expiration scans that filled the configured batch")
                .register(meterRegistry);
    }

    @Scheduled(
            fixedDelayString = "${liveklass.expiration.fixed-delay:PT5S}",
            initialDelayString = "${liveklass.expiration.initial-delay:PT5S}",
            scheduler = "expirationTaskScheduler"
    )
    public void expirePendingEnrollments() {
        if (!properties.getExpiration().isEnabled()) {
            return;
        }

        List<ExpirationCandidate> candidates;
        try {
            candidates = claimer.claim();
        } catch (RuntimeException exception) {
            failureCounter.increment();
            log.error("Expiration candidate claim failed", exception);
            return;
        }
        claimedCounter.increment(candidates.size());
        if (candidates.size() == properties.getExpiration().getBatchSize()) {
            fullBatchCounter.increment();
        }
        for (ExpirationCandidate candidate : candidates) {
            try {
                if (!claimer.renewLease(candidate)) {
                    lostClaimCounter.increment();
                    log.warn(
                            "Expiration claim was superseded before processing: courseId={}, enrollmentId={}",
                            candidate.courseId(),
                            candidate.enrollmentId()
                    );
                    continue;
                }
                ProcessResult result = processor.process(candidate);
                if (result == ProcessResult.EXPIRED) {
                    expiredCounter.increment();
                }
                if (result == ProcessResult.LOST_CLAIM) {
                    lostClaimCounter.increment();
                    log.warn(
                            "Expiration claim was superseded before processing: courseId={}, enrollmentId={}",
                            candidate.courseId(),
                            candidate.enrollmentId()
                    );
                }
            } catch (RuntimeException exception) {
                failureCounter.increment();
                try {
                    if (!claimer.releaseForRetry(candidate)) {
                        lostClaimCounter.increment();
                    }
                } catch (RuntimeException releaseException) {
                    exception.addSuppressed(releaseException);
                }
                log.warn(
                        "Expiration candidate failed: courseId={}, enrollmentId={}",
                        candidate.courseId(),
                        candidate.enrollmentId(),
                        exception
                );
            }
        }
    }
}
