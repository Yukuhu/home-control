package dev.andre.homecontrol.web;

import dev.andre.homecontrol.core.DeviceStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class DeviceLabelsTest {

    @ParameterizedTest
    @CsvSource({
        "CONNECTED, Connected",
        "CONNECTING, Connecting…",
        "DISCONNECTED, Offline",
        "UNPAIRED, Needs pairing again"
    })
    void aStatusIsSaidInPlainWords(DeviceStatus status, String label) {
        assertThat(DeviceLabels.status(status)).isEqualTo(label);
    }

    @ParameterizedTest
    @CsvSource({
        "com.netflix.ninja, Netflix",
        "com.google.android.youtube.tv, YouTube",
        "org.jellyfin.androidtv, Jellyfin",
        "org.videolan.vlc, VLC",
        "com.amazon.amazonvideo.livingroom, Prime Video",
        "com.dazn, DAZN",
        "com.disney.disneyplus, Disney+",
        "com.plexapp.android, Plex",
        "com.google.android.tvlauncher, Home screen",
        "com.google.android.apps.tv.launcherx, Home screen",
        "com.google.android.leanbacklauncher, Home screen"
    })
    void aWellKnownAndroidTvPackageIsShownAsItsApp(String androidPackage, String label) {
        assertThat(DeviceLabels.app(androidPackage)).isEqualTo(label);
    }

    /** Cast and Samsung TVs report a name already; an app that is not in the table keeps its package name. */
    @ParameterizedTest
    @ValueSource(strings = {"com.example.launcher", "Default Media Receiver", "Netflix"})
    void anyOtherAppKeepsTheNameItsDeviceReports(String reported) {
        assertThat(DeviceLabels.app(reported)).isEqualTo(reported);
    }

    @Test
    void noAppInFrontHasNoLabel() {
        assertThat(DeviceLabels.app(null)).isNull();
    }

    @ParameterizedTest
    @CsvSource({
        "androidtv, Android TV",
        "cast, Google Cast",
        "webos, LG webOS",
        "tizen, Samsung Tizen",
        "upnp, DLNA/UPnP",
        "sonos, Sonos",
        "bluetooth, Bluetooth",
        "mac, Mac Media Center",
        "something-newer, something-newer"
    })
    void aConnectionIsNamedByWhatItSpeaks(String adapterId, String label) {
        assertThat(DeviceLabels.adapter(adapterId)).isEqualTo(label);
    }
}
