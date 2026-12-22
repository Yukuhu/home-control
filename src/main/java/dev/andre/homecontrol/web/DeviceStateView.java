package dev.andre.homecontrol.web;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStatus;

/**
 * A device's state with the words and the scale the pages show it in. The templates and the live updates both use it,
 * so {@code state-view.js} only puts these labels in place. In JSON they stand next to the state's own fields.
 *
 * @param statusLabel   the status, and what the household can do about it now when the device says so
 * @param appLabel      null when the device reports no app in front
 * @param volumePercent the volume within the device's own range, on the scale of the sliders
 * @param volumeLabel   empty when the device reports no volume
 */
public record DeviceStateView(@JsonUnwrapped DeviceState state, String statusLabel, String appLabel, int volumePercent,
                              String volumeLabel) {

    public static DeviceStateView of(DeviceState state) {
        int percent = volumePercent(state);
        return new DeviceStateView(state, statusLabel(state), DeviceLabels.app(state.currentApp()),
                percent, volumeLabel(state, percent));
    }

    public boolean connected() {
        return state.connected();
    }

    /** The device refused the pairing it has, so the page links to where it is paired again. */
    public boolean needsPairing() {
        return state.status() == DeviceStatus.UNPAIRED;
    }

    private static String statusLabel(DeviceState state) {
        String label = DeviceLabels.status(state.status());
        return state.statusHint() == null ? label : label + ": " + state.statusHint();
    }

    private static int volumePercent(DeviceState state) {
        return state.volumeMax() <= 0 ? 0
                : Math.clamp(Math.round(state.volumeLevel() * 100.0 / state.volumeMax()), 0, 100);
    }

    private static String volumeLabel(DeviceState state, int percent) {
        if (state.muted()) {
            return "muted";
        }
        return state.volumeMax() <= 0 ? "" : "vol " + percent + "%";
    }
}
