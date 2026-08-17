package io.liveklass.enrollment.waitingroom.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.liveklass.enrollment.common.config.LiveklassProperties;
import io.liveklass.enrollment.waitingroom.application.WaitingRoomRegistry.RegistryHealth;
import io.liveklass.enrollment.waitingroom.application.WaitingRoomService;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Status;

class WaitingRoomReadinessIndicatorTest {

    @Test
    void blocksStartupUntilTheFirstFullSyncButDoesNotDrainTheWholeAppAtRuntime() {
        WaitingRoomService service = mock(WaitingRoomService.class);
        LiveklassProperties properties = new LiveklassProperties();
        properties.getWaitingRoom().setEnabled(true);
        WaitingRoomReadinessIndicator indicator = new WaitingRoomReadinessIndicator(
                service,
                properties
        );

        when(service.registryHealth()).thenReturn(new RegistryHealth(false, true, null, null, 0));
        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);

        Instant firstSync = Instant.parse("2026-08-16T00:00:00Z");
        when(service.registryHealth()).thenReturn(new RegistryHealth(
                false,
                true,
                firstSync,
                firstSync.plusSeconds(5),
                0
        ));
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    }
}
