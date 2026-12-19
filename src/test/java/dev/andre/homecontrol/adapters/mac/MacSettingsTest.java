package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.adapters.support.PairingKeys;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.testsupport.InMemoryDeviceSecrets;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MacSettingsTest {

    private static final String REF = "0123456789abcdef";
    private static final String PIN = "AB".repeat(32);

    private final InMemoryDeviceSecrets secrets = new InMemoryDeviceSecrets();

    private static Device mac(Map<String, String> settings) {
        return new Device("mac", "Living Room Mac", DeviceKind.MAC, "192.168.1.30",
                Map.of(MacSettings.ADAPTER_ID, settings), Instant.now());
    }

    @Test
    void readsTheKeyFromItsSecretAndThePinFromTheSettings() {
        secrets.putDeviceSecret("device.mac." + REF + ".client-key", "the-key");

        MacSettings settings = MacSettings.of(mac(Map.of("keyRef", REF, "certificateFingerprint", PIN)), secrets);

        assertThat(settings).isEqualTo(new MacSettings(REF, "the-key", PIN));
        assertThat(MacSettings.secretName(REF)).isEqualTo("device.mac." + REF + ".client-key");
        assertThat(MacSettings.of(mac(Map.of()), secrets)).isEqualTo(new MacSettings(null, null, null));
    }

    @Test
    void theKeyFamilyIsThisAdapters() {
        assertThat(PairingKeys.Family.MAC.adapterId()).isEqualTo(MacSettings.ADAPTER_ID);
    }

    @Test
    void neverPrintsTheClientKey() {
        secrets.putDeviceSecret(MacSettings.secretName(REF), "the-key");

        MacSettings settings = MacSettings.of(mac(Map.of("keyRef", REF, "certificateFingerprint", PIN)), secrets);

        assertThat(settings.toString()).doesNotContain("the-key").contains("clientKey=stored").contains(PIN);
        assertThat(MacSettings.of(mac(Map.of()), secrets).toString()).contains("clientKey=none");
    }
}
