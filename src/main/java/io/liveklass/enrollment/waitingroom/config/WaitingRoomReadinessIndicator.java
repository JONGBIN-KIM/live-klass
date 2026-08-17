package io.liveklass.enrollment.waitingroom.config;

import io.liveklass.enrollment.common.config.LiveklassProperties;
import io.liveklass.enrollment.waitingroom.application.WaitingRoomRegistry.RegistryHealth;
import io.liveklass.enrollment.waitingroom.application.WaitingRoomService;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

@Component("waitingRoomReadiness")
public class WaitingRoomReadinessIndicator implements HealthIndicator {

    private final WaitingRoomService waitingRoomService;
    private final LiveklassProperties properties;

    public WaitingRoomReadinessIndicator(
            WaitingRoomService waitingRoomService,
            LiveklassProperties properties
    ) {
        this.waitingRoomService = waitingRoomService;
        this.properties = properties;
    }

    @Override
    public Health health() {
        if (!properties.getWaitingRoom().isEnabled()) {
            return Health.up().withDetail("enabled", false).build();
        }
        RegistryHealth health = waitingRoomService.registryHealth();
        if (health.lastSuccessfulSync() == null) {
            return Health.down()
                    .withDetail("enabled", true)
                    .withDetail("initialized", false)
                    .build();
        }
        return Health.up()
                .withDetail("enabled", true)
                .withDetail("initialized", true)
                .build();
    }
}
