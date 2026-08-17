package io.liveklass.enrollment.waitingroom.application;

import io.liveklass.enrollment.waitingroom.application.port.WaitingRoomStore;
import io.liveklass.enrollment.waitingroom.domain.WaitingRoomSnapshot;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

@Component
public class WaitingRoomModeEventHandler {

    private static final Logger log = LoggerFactory.getLogger(WaitingRoomModeEventHandler.class);

    private final WaitingRoomStore store;
    private final WaitingRoomRegistry registry;
    private final Clock clock;
    private final Counter storeFailures;

    public WaitingRoomModeEventHandler(
            WaitingRoomStore store,
            WaitingRoomRegistry registry,
            Clock waitingRoomClock,
            MeterRegistry meterRegistry
    ) {
        this.store = store;
        this.registry = registry;
        this.clock = waitingRoomClock;
        this.storeFailures = meterRegistry.counter("liveklass.waiting_room.store.failures");
    }

    public void handle(long courseId) {
        if (courseId <= 0) {
            log.warn("Ignored malformed waiting-room mode event: courseId={}", courseId);
            return;
        }
        long courseEpoch = registry.captureEpoch(courseId);
        try {
            Optional<WaitingRoomSnapshot> snapshot = store.find(courseId);
            if (snapshot.isEmpty()) {
                registry.quarantine(courseId, courseEpoch, clock.instant());
                storeFailures.increment();
                log.error("Waiting-room mode event points to missing state, courseId={}", courseId);
                return;
            }
            registry.apply(snapshot.get(), courseEpoch);
        } catch (DataAccessException exception) {
            registry.markFailure(clock.instant());
            storeFailures.increment();
            log.error("Waiting-room mode event reconciliation failed, courseId={}", courseId, exception);
        } catch (RuntimeException exception) {
            if (isBackendFailure(exception)) {
                registry.markFailure(clock.instant());
            } else {
                registry.quarantine(courseId, courseEpoch, clock.instant());
            }
            storeFailures.increment();
            log.error("Waiting-room mode event was invalid, courseId={}", courseId, exception);
        }
    }

    private boolean isBackendFailure(Throwable cause) {
        Throwable current = cause;
        while (current != null) {
            if (current instanceof DataAccessException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
