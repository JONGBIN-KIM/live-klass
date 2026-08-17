package io.liveklass.enrollment.waitingroom.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.liveklass.enrollment.common.config.LiveklassProperties;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class WaitingRoomSchedulerTest {

    @Test
    void acceptsOnlyTheOneSecondTickContractAndWholeSecondTicketDurations() {
        LiveklassProperties properties = new LiveklassProperties();
        properties.getWaitingRoom().setEnabled(true);
        properties.getWaitingRoom().setTicketSecret("unit-test-waiting-room-secret-32-bytes");

        assertThat(properties.getWaitingRoom().isConfigurationValid()).isTrue();

        properties.getWaitingRoom().setTickInterval(Duration.ofSeconds(10));
        assertThat(properties.getWaitingRoom().isConfigurationValid()).isFalse();

        properties.getWaitingRoom().setTickInterval(Duration.ofSeconds(1));
        properties.getWaitingRoom().setReentryWindowDuration(Duration.ofMillis(20_500));
        assertThat(properties.getWaitingRoom().isConfigurationValid()).isFalse();
    }

    @Test
    void keepsModeReconciliationRunningWhenServingTicksAreDisabled() {
        WaitingRoomService service = mock(WaitingRoomService.class);
        LiveklassProperties properties = new LiveklassProperties();
        properties.getWaitingRoom().setEnabled(true);
        properties.getWaitingRoom().setTickEnabled(false);
        WaitingRoomScheduler scheduler = new WaitingRoomScheduler(service, properties);

        scheduler.run(null);
        scheduler.advanceServingNumbers();
        scheduler.reconcileModes();

        verify(service, times(2)).reconcileModes();
        verify(service, never()).tickActiveRooms();

        properties.getWaitingRoom().setTickEnabled(true);
        scheduler.advanceServingNumbers();
        verify(service).tickActiveRooms();
    }
}
