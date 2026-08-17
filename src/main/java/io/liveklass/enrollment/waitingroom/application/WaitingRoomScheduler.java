package io.liveklass.enrollment.waitingroom.application;

import io.liveklass.enrollment.common.config.LiveklassProperties;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class WaitingRoomScheduler implements ApplicationRunner {

    private final WaitingRoomService waitingRoomService;
    private final LiveklassProperties properties;

    public WaitingRoomScheduler(
            WaitingRoomService waitingRoomService,
            LiveklassProperties properties
    ) {
        this.waitingRoomService = waitingRoomService;
        this.properties = properties;
    }

    @Scheduled(
            fixedDelayString = "${liveklass.waiting-room.tick-interval:PT1S}",
            initialDelayString = "${liveklass.waiting-room.initial-delay:PT0S}",
            scheduler = "waitingRoomTickTaskScheduler"
    )
    public void advanceServingNumbers() {
        if (!properties.getWaitingRoom().isEnabled()
                || !properties.getWaitingRoom().isTickEnabled()) {
            return;
        }
        waitingRoomService.tickActiveRooms();
    }

    @Scheduled(
            fixedDelayString = "${liveklass.waiting-room.mode-sync-interval:PT5S}",
            initialDelayString = "${liveklass.waiting-room.mode-sync-interval:PT5S}",
            scheduler = "waitingRoomReconciliationTaskScheduler"
    )
    public void reconcileModes() {
        if (!properties.getWaitingRoom().isEnabled()) {
            return;
        }
        waitingRoomService.reconcileModes();
    }

    @Override
    public void run(ApplicationArguments args) {
        if (properties.getWaitingRoom().isEnabled()) {
            waitingRoomService.reconcileModes();
            if (properties.getWaitingRoom().isTickEnabled()) {
                waitingRoomService.tickActiveRooms();
            }
        }
    }
}
