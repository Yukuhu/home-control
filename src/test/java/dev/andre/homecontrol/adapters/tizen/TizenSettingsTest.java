package dev.andre.homecontrol.adapters.tizen;

import dev.andre.homecontrol.adapters.tizen.protocol.TizenChannel;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.testsupport.InMemoryDeviceSecrets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TizenSettingsTest {

    private static final String KEY_REF = "0123456789abcdef";
    private static final String TOKEN = "73184052";

    private final InMemoryDeviceSecrets secrets = new InMemoryDeviceSecrets();

    private TizenSettings settings(Map<String, String> stored) {
        return TizenSettings.of(new Device("samsung", "Samsung TV", DeviceKind.TIZEN, "192.168.1.61",
                Map.of("tizen", stored), Instant.EPOCH), secrets);
    }

    @ParameterizedTest
    @CsvSource({"ws, WS", "wss, WSS", "WS, WSS", "'', WSS", "8001, WSS"})
    void onlyTheWordForInClearMeansInClear(String stored, TizenChannel channel) {
        assertThat(settings(Map.of("paired", "true", "channel", stored)).channel()).isEqualTo(channel);
    }

    @Test
    void anEntryFromBeforeTheChannelWasStoredMeansTls() {
        assertThat(settings(Map.of("paired", "true")).channel()).isEqualTo(TizenChannel.WSS);
    }

    @Test
    void aTokenKeepsTheChannelOnTls() {
        secrets.putDeviceSecret(TizenSettings.secretName(KEY_REF), TOKEN);

        assertThat(settings(Map.of("paired", "true", "channel", "ws", "keyRef", KEY_REF)).channel())
                .isEqualTo(TizenChannel.WSS);
    }

    @Test
    void theTokenIsNotInTheText() {
        secrets.putDeviceSecret(TizenSettings.secretName(KEY_REF), TOKEN);

        assertThat(settings(Map.of("paired", "true", "channel", "wss", "keyRef", KEY_REF))).asString()
                .contains("token=stored", "channel=wss").doesNotContain(TOKEN);
    }
}
