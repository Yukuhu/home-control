package dev.andre.homecontrol.web;

import dev.andre.homecontrol.core.DeviceState;

/** The {@code state} SSE payload: which device changed, and what to show for it now. */
public record DeviceStateEventView(String deviceId, DeviceStateView state) {

    public static DeviceStateEventView of(String deviceId, DeviceState state) {
        return new DeviceStateEventView(deviceId, DeviceStateView.of(state));
    }
}
