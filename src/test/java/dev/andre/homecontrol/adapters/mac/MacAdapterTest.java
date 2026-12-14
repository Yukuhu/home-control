package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.adapters.mac.protocol.FakeMacServer;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceHandle;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.ForegroundAppReporting;
import dev.andre.homecontrol.device.JsonFileDeviceRegistry;
import dev.andre.homecontrol.testsupport.InMemoryDeviceSecrets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class MacAdapterTest {

    private static final String KEY_REF = "0123456789abcdef";

    @TempDir
    Path dir;

    private FakeMacServer mac;
    private DeviceRegistry registry;
    private final InMemoryDeviceSecrets secrets = new InMemoryDeviceSecrets();

    @BeforeEach
    void startMac() throws IOException {
        mac = new FakeMacServer();
        registry = new JsonFileDeviceRegistry(dir.resolve("devices.json"));
    }

    @AfterEach
    void stopMac() {
        mac.close();
    }

    private MacAdapter adapter() {
        // Connect 2 s, request 1 s, pairing 2 s, reconnect 1-2 s, liveness 30 s.
        return new MacAdapter(new MacProperties(true, mac.port(), Duration.ofSeconds(2), Duration.ofSeconds(1),
                Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(30)),
                registry, secrets);
    }

    /** As pairing leaves it: the reference and the pin in devices.json, the client key a device secret. */
    private Device paired() {
        Device device = new Device("mac", "Living Room Mac", DeviceKind.MAC, "127.0.0.1",
                Map.of("mac", Map.of("keyRef", KEY_REF, "certificateFingerprint", mac.fingerprint())), Instant.now());
        secrets.putDeviceSecret(MacSettings.secretName(KEY_REF), FakeMacServer.CLIENT_KEY);
        registry.save(device);
        return device;
    }

    @Test
    void declaresKeysAndAppLinksAndReportsTheAppLive() {
        MacAdapter adapter = adapter();
        Device device = paired();

        assertThat(adapter.id()).isEqualTo("mac");
        assertThat(adapter.kind()).isEqualTo(DeviceKind.MAC);
        assertThat(adapter.capabilities(device)).isEqualTo(EnumSet.of(Capability.REMOTE_KEYS, Capability.APP_LINK,
                Capability.JELLYFIN_WEB));
        assertThat(adapter.foregroundAppReporting(device)).isEqualTo(ForegroundAppReporting.LIVE);
    }

    @Test
    void connectReturnsAStartedSession() {
        DeviceHandle handle = adapter().connect(paired(), state -> { });
        try {
            await().atMost(Duration.ofSeconds(5)).until(() -> handle.state().status() == DeviceStatus.CONNECTED);

            assertThat(mac.hellos()).isEqualTo(1);
        } finally {
            handle.close();
        }
    }

    @Test
    void forgettingRemovesTheClientKey() {
        Device device = paired();

        adapter().forget(device);

        assertThat(secrets.deviceSecret(MacSettings.secretName(KEY_REF))).isEmpty();
    }
}
