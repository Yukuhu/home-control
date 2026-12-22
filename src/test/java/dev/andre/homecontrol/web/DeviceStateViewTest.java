package dev.andre.homecontrol.web;

import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class DeviceStateViewTest {

    private static DeviceStateView connected(String app, int level, int max, boolean muted) {
        return DeviceStateView.of(new DeviceState(DeviceStatus.CONNECTED, true, app, level, max, muted, Instant.EPOCH));
    }

    @Test
    void carriesTheStateWithItsLabels() {
        DeviceState state = new DeviceState(DeviceStatus.CONNECTED, true, "com.netflix.ninja", 7, 15, false,
                Instant.EPOCH);

        assertThat(DeviceStateView.of(state))
                .isEqualTo(new DeviceStateView(state, "Connected", "Netflix", 47, "vol 47%"));
    }

    @Test
    void aStatusSaysWhatTheHouseholdCanDoAboutIt() {
        assertThat(DeviceStateView.of(DeviceState.unpaired("accept the request on the TV")).statusLabel())
                .isEqualTo("Needs pairing again: accept the request on the TV");
        assertThat(DeviceStateView.of(DeviceState.unpaired()).statusLabel()).isEqualTo("Needs pairing again");
    }

    /** An Android TV counts its volume steps and Cast a hundredth; both are shown on the slider's scale. */
    @ParameterizedTest
    @CsvSource({"0, 15, 0", "7, 15, 47", "15, 15, 100", "35, 100, 35", "1, 200, 1", "20, 15, 100", "-1, 100, 0"})
    void volumeIsAPercentageOfTheDevicesOwnRange(int level, int max, int percent) {
        DeviceStateView view = connected(null, level, max, false);

        assertThat(view.volumePercent()).isEqualTo(percent);
        assertThat(view.volumeLabel()).isEqualTo("vol " + percent + "%");
    }

    /** Samsung TVs and Macs report no volume, and neither does a device that never connected. */
    @Test
    void aDeviceThatReportsNoVolumeHasNoVolumeLabel() {
        DeviceStateView view = connected(null, 0, 0, false);

        assertThat(view.volumePercent()).isZero();
        assertThat(view.volumeLabel()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"7, 15", "0, 0"})
    void aMutedDeviceSaysSoInsteadOfItsVolume(int level, int max) {
        assertThat(connected(null, level, max, true).volumeLabel()).isEqualTo("muted");
    }

    @ParameterizedTest
    @EnumSource(DeviceStatus.class)
    void onlyADeviceThatRefusedItsPairingNeedsPairing(DeviceStatus status) {
        DeviceStateView view = DeviceStateView.of(DeviceState.initial().withStatus(status));

        assertThat(view.needsPairing()).isEqualTo(status == DeviceStatus.UNPAIRED);
        assertThat(view.connected()).isEqualTo(status == DeviceStatus.CONNECTED);
    }
}
