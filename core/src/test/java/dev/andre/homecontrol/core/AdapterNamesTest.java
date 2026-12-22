package dev.andre.homecontrol.core;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class AdapterNamesTest {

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
        assertThat(AdapterNames.of(adapterId)).isEqualTo(label);
    }
}
