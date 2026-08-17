package io.liveklass.enrollment.waitingroom.config;

import io.liveklass.enrollment.common.config.LiveklassProperties;
import io.liveklass.enrollment.waitingroom.application.WaitingRoomRegistry.RegistryHealth;
import io.liveklass.enrollment.waitingroom.application.WaitingRoomService;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

@Component("waitingRoomHealthIndicator")
public class WaitingRoomHealthIndicator implements HealthIndicator {

    private final WaitingRoomService waitingRoomService;
    private final LiveklassProperties properties;

    public WaitingRoomHealthIndicator(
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
        Health.Builder builder = health.available() ? Health.up() : Health.down();
        return builder
                .withDetail("enabled", true)
                .withDetail("initialized", health.lastSuccessfulSync() != null)
                .withDetail("stale", health.stale())
                .withDetail("activeRoomCount", health.activeRoomCount())
                .build();
    }
}
