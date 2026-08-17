package io.liveklass.enrollment.waitingroom.domain;

import java.util.Objects;

public record WaitingRoomJoin(
        WaitingRoomSnapshot snapshot,
        long queueNumber
) {

    public WaitingRoomJoin {
        snapshot = Objects.requireNonNull(snapshot, "snapshot must not be null");
        if (queueNumber <= 0 || queueNumber > snapshot.issuedNumber()) {
            throw new IllegalArgumentException("queueNumber must be within the issued range");
        }
    }
}
