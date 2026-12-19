package dev.andre.homecontrol.adapters.support;

import dev.andre.homecontrol.adapters.support.PairingKeys.Family;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.device.Devices;
import dev.andre.homecontrol.device.JsonFileDeviceRegistry;
import dev.andre.homecontrol.testsupport.InMemoryDeviceSecrets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

/**
 * Whatever adapter module is on, a pairing key never stays in plain text in devices.json, and it leaves secrets.json
 * with its device, or at the next start when no device names it. Here every module that keeps one is off: the devices
 * are assembled without an adapter.
 */
class PromptPairingKeysTest {

    private static final String REF = "0123456789abcdef";

    @TempDir
    Path dir;

    private final InMemoryDeviceSecrets secrets = new InMemoryDeviceSecrets();
    private final PromptPairingKeys keys = new PromptPairingKeys(secrets);

    private JsonFileDeviceRegistry registry() {
        return new JsonFileDeviceRegistry(dir.resolve("devices.json"));
    }

    private Devices withEveryModuleOff(JsonFileDeviceRegistry registry) {
        return Devices.assemble(registry, List.of(), keys, event -> { });
    }

    private static Device device(String id, Family family, Map<String, String> settings) {
        DeviceKind kind = switch (family) {
            case WEBOS -> DeviceKind.WEBOS;
            case TIZEN -> DeviceKind.TIZEN;
            case MAC -> DeviceKind.MAC;
        };
        return new Device(id, id, kind, "192.168.1.30", Map.of(family.adapterId(), settings), Instant.now());
    }

    @Test
    void anUpgradeWithEveryKeyedModuleOffLeavesNoKeyInDevicesJson() throws IOException {
        Path file = dir.resolve("devices.json");
        Files.copy(Path.of("src/test/resources/fixtures/devices/devices-v2-tv-keys.json"), file);
        JsonFileDeviceRegistry registry = new JsonFileDeviceRegistry(file);

        try (Devices devices = withEveryModuleOff(registry)) {
            devices.start();
        }

        assertThat(Files.readString(file)).doesNotContain("lg-client-key").doesNotContain("sam-token");
        JsonFileDeviceRegistry reopened = new JsonFileDeviceRegistry(file);
        Map<String, String> lg = reopened.findById("lg-1").orElseThrow().adapterSettings("webos");
        Map<String, String> samsung = reopened.findById("sam-1").orElseThrow().adapterSettings("tizen");
        assertThat(lg).containsOnlyKeys("keyRef", "macAddress").containsEntry("macAddress", "aa:bb:cc:dd:ee:ff");
        assertThat(samsung).containsOnlyKeys("keyRef", "paired").containsEntry("paired", "true");
        assertThat(secrets.all()).containsOnly(
                entry(Family.WEBOS.secretName(lg.get("keyRef")), "lg-client-key"),
                entry(Family.TIZEN.secretName(samsung.get("keyRef")), "sam-token"));
    }

    @Test
    void aKeyNoDeviceNamesIsRemovedAtStartup() {
        JsonFileDeviceRegistry registry = registry();
        registry.save(device("lg-1", Family.WEBOS, Map.of("keyRef", "r1")));
        registry.save(device("mac", Family.MAC, Map.of("keyRef", "m1")));
        Stream.of(Family.WEBOS.secretName("r1"), Family.WEBOS.secretName("r2"), Family.TIZEN.secretName("r3"),
                Family.TIZEN.secretName("r1"), Family.MAC.secretName("m1"), Family.MAC.secretName("m2"))
                .forEach(name -> secrets.putDeviceSecret(name, "a-key"));

        try (Devices devices = withEveryModuleOff(registry)) {
            devices.start();
        }

        assertThat(secrets.all()).containsOnlyKeys(Family.WEBOS.secretName("r1"), Family.MAC.secretName("m1"));
        assertThat(secrets.removals()).as("one write of secrets.json").isOne();
    }

    @Test
    void theKeystorePasswordAndOtherNamesAreKept() {
        JsonFileDeviceRegistry registry = registry();
        registry.save(device("lg-1", Family.WEBOS, Map.of("keyRef", "r1")));
        List<String> others = List.of("device.androidtv.keystore-password", "device.webos.r4.other",
                "device.webos.a.b.client-key", "device.tizen.r4.client-key", "device.mac.r4.token");
        others.forEach(name -> secrets.putDeviceSecret(name, "a-value"));

        try (Devices devices = withEveryModuleOff(registry)) {
            devices.start();
        }

        assertThat(secrets.all()).containsOnlyKeys(others);
    }

    /** A missing or emptied devices.json is likelier a mistake than keys of devices that are all gone. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nothingIsRemovedWhileNoDeviceIsRegistered(boolean everSaved) {
        JsonFileDeviceRegistry registry = registry();
        if (everSaved) {
            registry.save(device("lg-1", Family.WEBOS, Map.of("keyRef", "r1")));
            registry.delete("lg-1");
        }
        secrets.putDeviceSecret(Family.WEBOS.secretName(REF), "a-key");

        try (Devices devices = withEveryModuleOff(registry)) {
            devices.start();
        }

        assertThat(secrets.all()).containsOnlyKeys(Family.WEBOS.secretName(REF));
    }

    /** The sweep runs after the migration, so the key it has just moved is named. */
    @Test
    void aKeyLeftByAMigrationThatCrashedIsRemovedOnTheNextStart() throws IOException {
        Path file = dir.resolve("devices.json");
        Files.copy(Path.of("src/test/resources/fixtures/devices/devices-v2-tv-keys.json"), file);
        secrets.putDeviceSecret(Family.WEBOS.secretName(REF), "lg-client-key");

        try (Devices devices = withEveryModuleOff(new JsonFileDeviceRegistry(file))) {
            devices.start();
        }

        JsonFileDeviceRegistry reopened = new JsonFileDeviceRegistry(file);
        String lg = reopened.findById("lg-1").orElseThrow().adapterSettings("webos").get("keyRef");
        String samsung = reopened.findById("sam-1").orElseThrow().adapterSettings("tizen").get("keyRef");
        assertThat(secrets.all()).containsOnly(
                entry(Family.WEBOS.secretName(lg), "lg-client-key"),
                entry(Family.TIZEN.secretName(samsung), "sam-token"));
    }

    @ParameterizedTest
    @EnumSource(Family.class)
    void forgettingADeviceWhileItsModuleIsOffRemovesItsKey(Family family) {
        JsonFileDeviceRegistry registry = registry();
        registry.save(device("tv", family, Map.of("keyRef", REF)));
        secrets.putDeviceSecret(family.secretName(REF), "the-key");

        try (Devices devices = withEveryModuleOff(registry)) {
            devices.enrollment().forget("tv");
        }

        assertThat(registry.findAll()).isEmpty();
        assertThat(secrets.all()).isEmpty();
    }

    /** A Mac merged into the LG TV it is connected to. */
    @Test
    void forgettingADeviceWithKeysOfTwoFamiliesRemovesBoth() {
        JsonFileDeviceRegistry registry = registry();
        registry.save(device("tv", Family.WEBOS, Map.of("keyRef", "lg")).withAdapter("mac", Map.of("keyRef", "mac")));
        secrets.putDeviceSecret(Family.WEBOS.secretName("lg"), "the-tv-key");
        secrets.putDeviceSecret(Family.MAC.secretName("mac"), "the-mac-key");

        try (Devices devices = withEveryModuleOff(registry)) {
            devices.enrollment().forget("tv");
        }

        assertThat(secrets.all()).isEmpty();
        assertThat(secrets.removals()).as("one write of secrets.json").isOne();
    }

    @ParameterizedTest
    @EnumSource(Family.class)
    void forgettingOneOfTwoEntriesThatShareAReferenceKeepsTheKeyForTheOther(Family family) {
        secrets.putDeviceSecret(family.secretName(REF), "the-key");
        JsonFileDeviceRegistry registry = registry();
        registry.save(device("old", family, Map.of("keyRef", REF)));
        registry.save(device("tv", family, Map.of("keyRef", REF)));

        try (Devices devices = withEveryModuleOff(registry)) {
            devices.enrollment().forget("old");
        }

        assertThat(secrets.all()).containsOnlyKeys(family.secretName(REF));
    }

    @Test
    void aDeviceWithoutAPromptPairingIsLeftAlone() {
        secrets.putDeviceSecret("device.androidtv.keystore-password", "the-password");
        Device shield = new Device("shield", "Shield", DeviceKind.ANDROID_TV, "192.168.1.50",
                Map.of("androidtv", Map.of("port", "6466")), Instant.now());

        Device migrated = keys.migrate(shield);
        keys.forget(shield, List.of(shield));

        assertThat(migrated).isSameAs(shield);
        assertThat(secrets.all()).containsOnlyKeys("device.androidtv.keystore-password");
    }

    @Test
    void aMacEntryHoldsNoKeyToMove() {
        Device mac = device("mac", Family.MAC, Map.of("keyRef", REF, "certificateFingerprint", "AB".repeat(32)));

        assertThat(keys.migrate(mac)).isSameAs(mac);
        assertThat(secrets.all()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(names = {"WEBOS", "TIZEN"})
    void migrationIsIdempotent(Family family) {
        Device once = keys.migrate(device("tv", family, Map.of(family.legacyField().orElseThrow(), "the-key")));
        Device twice = keys.migrate(once);

        assertThat(twice).isEqualTo(once);
        assertThat(secrets.all()).containsOnly(entry(family.secretName(once.adapterSettings(family.adapterId())
                .get("keyRef")), "the-key"));
    }

    @Test
    void aMigrationThatCrashedBeforeTheRegistryWasSavedMovesTheKeyAgainAndLeavesTheFirstSecretUnused() {
        Device saved = device("lg-1", Family.WEBOS, Map.of("clientKey", "lg-client-key"));
        keys.migrate(saved); // its secret was stored, then the crash: the registry still holds the entry as it was

        Device migrated = keys.migrate(saved);

        String keyRef = migrated.adapterSettings("webos").get("keyRef");
        assertThat(secrets.deviceSecret(Family.WEBOS.secretName(keyRef))).contains("lg-client-key");
        assertThat(secrets.all()).hasSize(2);
    }

    /** Only a hand edit leaves a reference next to the legacy key: the key moves under that reference. */
    @Test
    void anEntryWithBothTheKeyAndAReferenceKeepsTheReference() {
        Device migrated =
                keys.migrate(device("lg-1", Family.WEBOS, Map.of("clientKey", "lg-client-key", "keyRef", REF)));

        assertThat(migrated.adapterSettings("webos")).containsEntry("keyRef", REF).doesNotContainKey("clientKey");
        assertThat(secrets.all()).containsOnlyKeys("device.webos." + REF + ".client-key");
    }

    @Test
    void aPairingWithoutATokenNeedsNoSecret() {
        Device device = device("sam-1", Family.TIZEN, Map.of("paired", "true"));

        assertThat(keys.migrate(device)).isEqualTo(device);
        assertThat(secrets.all()).isEmpty();
    }
}
