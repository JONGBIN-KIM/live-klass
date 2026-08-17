package io.liveklass.enrollment.waitingroom.domain;

public enum WaitingRoomManualOverride {
    AUTO,
    FORCE_ON,
    FORCE_OFF;

    public WaitingRoomMode resolve(WaitingRoomMode automaticMode) {
        return switch (this) {
            case AUTO -> automaticMode;
            case FORCE_ON -> WaitingRoomMode.ON;
            case FORCE_OFF -> WaitingRoomMode.OFF;
        };
    }
}
