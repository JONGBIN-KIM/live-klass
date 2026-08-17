package io.liveklass.enrollment.enrollment.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.liveklass.enrollment.common.config.LiveklassProperties;
import io.liveklass.enrollment.enrollment.application.port.ExpirationWorkRepository.ExpirationCandidate;
import io.liveklass.enrollment.enrollment.scheduler.ExpirationProcessor.ProcessResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ExpirationSchedulerTest {

    @Test
    void recordsAnAtomicallyCompletedExpiration() {
        ExpirationBatchClaimer claimer = mock(ExpirationBatchClaimer.class);
        ExpirationProcessor processor = mock(ExpirationProcessor.class);
        ExpirationCandidate candidate = candidate();
        LiveklassProperties properties = properties();
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        when(claimer.claim()).thenReturn(List.of(candidate));
        when(claimer.renewLease(candidate)).thenReturn(true);
        when(processor.process(candidate)).thenReturn(ProcessResult.EXPIRED);

        new ExpirationScheduler(claimer, processor, properties, metrics)
                .expirePendingEnrollments();

        verify(processor).process(candidate);
        assertThat(metrics.counter("liveklass.enrollment.expiration.processed").count())
                .isEqualTo(1);
    }

    @Test
    void releasesAFailedCandidateForBoundedRetry() {
        ExpirationBatchClaimer claimer = mock(ExpirationBatchClaimer.class);
        ExpirationProcessor processor = mock(ExpirationProcessor.class);
        ExpirationCandidate candidate = candidate();
        LiveklassProperties properties = properties();
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        when(claimer.claim()).thenReturn(List.of(candidate));
        when(claimer.renewLease(candidate)).thenReturn(true);
        when(claimer.releaseForRetry(candidate)).thenReturn(true);
        when(processor.process(candidate)).thenThrow(new IllegalStateException("simulated"));

        new ExpirationScheduler(claimer, processor, properties, metrics)
                .expirePendingEnrollments();

        verify(processor).process(candidate);
        verify(claimer).releaseForRetry(candidate);
        verifyNoMoreInteractions(processor);
        assertThat(metrics.counter("liveklass.enrollment.expiration.failed").count())
                .isEqualTo(1);
    }

    @Test
    void skipsProcessingWhenTheLeaseTokenWasSuperseded() {
        ExpirationBatchClaimer claimer = mock(ExpirationBatchClaimer.class);
        ExpirationProcessor processor = mock(ExpirationProcessor.class);
        ExpirationCandidate candidate = candidate();
        LiveklassProperties properties = properties();
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        when(claimer.claim()).thenReturn(List.of(candidate));
        when(claimer.renewLease(candidate)).thenReturn(false);

        new ExpirationScheduler(claimer, processor, properties, metrics)
                .expirePendingEnrollments();

        verify(claimer).renewLease(candidate);
        verifyNoMoreInteractions(processor);
        assertThat(metrics.counter("liveklass.enrollment.expiration.claim_lost").count())
                .isEqualTo(1);
    }

    @Test
    void recordsAClaimLostInsideTheProcessingTransaction() {
        ExpirationBatchClaimer claimer = mock(ExpirationBatchClaimer.class);
        ExpirationProcessor processor = mock(ExpirationProcessor.class);
        ExpirationCandidate candidate = candidate();
        LiveklassProperties properties = properties();
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        when(claimer.claim()).thenReturn(List.of(candidate));
        when(claimer.renewLease(candidate)).thenReturn(true);
        when(processor.process(candidate)).thenReturn(ProcessResult.LOST_CLAIM);

        new ExpirationScheduler(claimer, processor, properties, metrics)
                .expirePendingEnrollments();

        assertThat(metrics.counter("liveklass.enrollment.expiration.claim_lost").count())
                .isEqualTo(1);
    }

    private ExpirationCandidate candidate() {
        return new ExpirationCandidate(
                1,
                2,
                Instant.parse("2026-08-15T00:00:00Z"),
                "b6e7dc18-b9e9-4c86-bf7d-c2459b4325f1",
                1
        );
    }

    private LiveklassProperties properties() {
        LiveklassProperties properties = new LiveklassProperties();
        properties.getExpiration().setEnabled(true);
        return properties;
    }
}
