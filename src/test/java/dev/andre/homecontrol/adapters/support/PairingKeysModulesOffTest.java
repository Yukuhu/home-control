package dev.andre.homecontrol.adapters.support;

import dev.andre.homecontrol.adapters.support.PairingKeys.Family;
import dev.andre.homecontrol.config.Module;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceSecrets;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * With every module off, a device forgotten on Setup still takes its pairing key out of secrets.json. Not a
 * {@code ModulesOffTest}: it stores keys, and the shared modules-off context's data directory must hold no
 * secrets.json, so it has a context and a data directory of its own.
 */
@SpringBootTest
class PairingKeysModulesOffTest {

    @Autowired
    private DeviceEnrollment enrollment;

    @Autowired
    private DeviceSecrets secrets;

    @DynamicPropertySource
    static void everyModuleOff(DynamicPropertyRegistry registry) throws IOException {
        String dataDir = Files.createTempDirectory("pairing-keys-modules-off").toString();
        registry.add("home-control.data-dir", () -> dataDir);
        for (Module module : Module.values()) {
            registry.add(module.property(), () -> "false");
        }
    }

    @ParameterizedTest
    @EnumSource(Family.class)
    void aDeviceForgottenWhileItsModuleIsOffTakesItsKeyAlong(Family family) {
        String keyRef = DeviceSecrets.newReference();
        String secret = family.secretName(keyRef);
        secrets.putDeviceSecret(secret, "the-key");
        DeviceKind kind = switch (family) {
            case WEBOS -> DeviceKind.WEBOS;
            case TIZEN -> DeviceKind.TIZEN;
            case MAC -> DeviceKind.MAC;
        };
        enrollment.adopt(new Device("forgotten-" + keyRef, "Living Room", kind, "192.168.1.30",
                Map.of(family.adapterId(), Map.of(PairingKeys.KEY_REF, keyRef)), Instant.now()));

        enrollment.forget("forgotten-" + keyRef);

        assertThat(secrets.deviceSecret(secret)).isEmpty();
    }
}
