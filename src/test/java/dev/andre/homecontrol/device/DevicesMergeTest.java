package dev.andre.homecontrol.device;

import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceDiscoveredEvent;
import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceNotFoundException;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStateChangedEvent;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.DiscoveredDevice;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DevicesMergeTest {

    @TempDir
    Path dir;

    private final List<Object> published = new CopyOnWriteArrayList<>();
    private final StubAdapter androidtv = new StubAdapter("androidtv", DeviceKind.ANDROID_TV, false, true,
            Capability.REMOTE_KEYS, Capability.APP_LINK, Capability.ANDROID_APPS);
    private final StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false,
            Capability.CAST_RECEIVER, Capability.VOLUME);
    private DeviceRegistry registry;
    private Devices devices;

    @BeforeEach
    void setUp() {
        registry = new JsonFileDeviceRegistry(dir.resolve("devices.json"));
        devices = Devices.assemble(registry, List.of(androidtv, cast), published::add);
    }

    @AfterEach
    void tearDown() {
        devices.close();
    }

    private static Device shield() {
        return new Device("10-0-0-5", "Living Room TV", DeviceKind.ANDROID_TV, "10.0.0.5",
                Map.of("androidtv", Map.of("port", "6466")), Instant.parse("2026-09-01T00:00:00Z"));
    }

    private static DiscoveredDevice receiver(String name, String host) {
        return new DiscoveredDevice("cast", name, host, 8009, Map.of("id", "abc"));
    }

    @Test
    void aReceiverAtTheAddressOfARegisteredDeviceIsMergedIntoIt() {
        registry.save(shield());
        devices.start();

        devices.onDiscovered(new DeviceDiscoveredEvent(receiver("SHIELD", "10.0.0.5")));

        Device merged = registry.findById("10-0-0-5").orElseThrow();
        assertThat(List.copyOf(merged.adapters().keySet())).containsExactly("androidtv", "cast");
        assertThat(merged.adapterSettings("cast")).containsEntry("port", "8009");
        assertThat(cast.handles).containsKey("10-0-0-5");
        assertThat(registry.findAll()).hasSize(1);
    }

    @Test
    void aReceiverWithTheSameFriendlyNameIsMergedWhenTheAddressDiffers() {
        registry.save(shield());

        devices.onDiscovered(new DeviceDiscoveredEvent(receiver("living room tv ", "10.0.0.77")));

        assertThat(registry.findById("10-0-0-5").orElseThrow().hasAdapter("cast")).isTrue();
    }

    @Test
    void anAmbiguousNameIsNotMerged() {
        registry.save(shield());
        registry.save(new Device("10-0-0-6", "Living Room TV", DeviceKind.ANDROID_TV, "10.0.0.6",
                Map.of("androidtv", Map.of()), Instant.EPOCH));

        devices.onDiscovered(new DeviceDiscoveredEvent(receiver("Living Room TV", "10.0.0.77")));

        assertThat(registry.findAll()).noneMatch(device -> device.hasAdapter("cast"));
    }

    @Test
    void anUnmatchedReceiverIsOfferedButNotRegistered() {
        registry.save(shield());
        cast.visible.add(receiver("Kitchen", "10.0.0.9"));

        devices.onDiscovered(new DeviceDiscoveredEvent(receiver("Kitchen", "10.0.0.9")));

        assertThat(registry.findAll()).hasSize(1);
        assertThat(devices.enrollment().addable()).extracting(DiscoveredDevice::name).containsExactly("Kitchen");
        assertThat(devices.enrollment().pairable()).isEmpty();
    }

    @Test
    void addingAnUnmatchedReceiverRegistersACastDevice() {
        cast.visible.add(receiver("Kitchen", "10.0.0.9"));

        Device added = devices.enrollment().addDiscovered("cast", "10.0.0.9", 8009);

        assertThat(added.id()).isEqualTo("cast-10-0-0-9");
        assertThat(added.kind()).isEqualTo(DeviceKind.CAST);
        assertThat(added.name()).isEqualTo("Kitchen");
        assertThat(registry.findById("cast-10-0-0-9")).isPresent();
        assertThat(devices.enrollment().addable()).isEmpty();
        DeviceEnrollment enrollment = devices.enrollment();
        assertThatThrownBy(() -> enrollment.addDiscovered("cast", "10.0.0.9", 8009))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already added");
        assertThatThrownBy(() -> enrollment.addDiscovered("cast", "10.0.0.99", 8009))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("no longer visible");
    }

    @Test
    void rePairingAMergedDeviceKeepsItsCastEntry() {
        registry.save(shield().withAdapter("cast", Map.of("port", "8009")));

        devices.enrollment().adopt(new Device("10-0-0-5", "Living Room TV", DeviceKind.ANDROID_TV, "10.0.0.5",
                Map.of("androidtv", Map.of("port", "6466", "certificateFingerprint", "AB")), Instant.now()));

        Device device = registry.findById("10-0-0-5").orElseThrow();
        assertThat(List.copyOf(device.adapters().keySet())).containsExactly("androidtv", "cast");
        assertThat(device.adapterSettings("androidtv")).containsEntry("certificateFingerprint", "AB");
    }

    @Test
    void adoptingAnAndroidTvAbsorbsAnUnregisteredReceiverAtTheSameAddress() {
        cast.visible.add(receiver("SHIELD", "10.0.0.5"));

        devices.enrollment().adopt(shield());

        assertThat(registry.findById("10-0-0-5").orElseThrow().hasAdapter("cast")).isTrue();
    }

    @Test
    void mergeMovesTheSourceAdaptersAndDeletesTheSourceWithoutForgettingCredentials() {
        registry.save(shield());
        registry.save(new Device("cast-10-0-0-5", "SHIELD", DeviceKind.CAST, "10.0.0.5",
                Map.of("cast", Map.of("port", "8009")), Instant.EPOCH));
        devices.start();
        published.clear();

        Device merged = devices.enrollment().merge("10-0-0-5", "cast-10-0-0-5");

        assertThat(List.copyOf(merged.adapters().keySet())).containsExactly("androidtv", "cast");
        assertThat(registry.findById("cast-10-0-0-5")).isEmpty();
        assertThat(cast.forgotten).isEmpty();
        assertThat(published).anySatisfy(event -> assertThat(event).isInstanceOfSatisfying(
                DeviceStateChangedEvent.class, e -> assertThat(e.deviceId()).isEqualTo("cast-10-0-0-5")));
    }

    @Test
    void mergeRefusesToMoveAPairingBoundToTheDeviceId() {
        registry.save(shield());
        registry.save(new Device("cast-10-0-0-5", "SHIELD", DeviceKind.CAST, "10.0.0.5",
                Map.of("cast", Map.of("port", "8009")), Instant.EPOCH));

        DeviceEnrollment enrollment = devices.enrollment();
        assertThatThrownBy(() -> enrollment.merge("cast-10-0-0-5", "10-0-0-5"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("other way round");
        assertThat(registry.findAll()).hasSize(2);
        assertThatThrownBy(() -> enrollment.merge("10-0-0-5", "10-0-0-5")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anUnknownDeviceCannotBeMergedOrSplit() {
        registry.save(shield());

        DeviceEnrollment enrollment = devices.enrollment();
        assertThatThrownBy(() -> enrollment.merge("ghost", "10-0-0-5"))
                .isInstanceOf(DeviceNotFoundException.class).hasMessage("No device with id ghost");
        assertThatThrownBy(() -> enrollment.merge("10-0-0-5", "ghost"))
                .isInstanceOf(DeviceNotFoundException.class).hasMessage("No device with id ghost");
        assertThatThrownBy(() -> enrollment.split("ghost", "cast"))
                .isInstanceOf(DeviceNotFoundException.class).hasMessage("No device with id ghost");
    }

    @Test
    void splitMovesOneAdapterIntoANewDeviceThatIsNotMergedBack() {
        registry.save(shield().withAdapter("cast", Map.of("port", "8009")));
        devices.start();

        Device split = devices.enrollment().split("10-0-0-5", "cast");

        assertThat(split.id()).isEqualTo("cast-10-0-0-5");
        assertThat(split.name()).isEqualTo("Living Room TV (Google Cast)");
        assertThat(split.kind()).isEqualTo(DeviceKind.CAST);
        assertThat(registry.findById("10-0-0-5").orElseThrow().hasAdapter("cast")).isFalse();

        devices.onDiscovered(new DeviceDiscoveredEvent(receiver("Living Room TV", "10.0.0.5")));

        assertThat(registry.findById("10-0-0-5").orElseThrow().hasAdapter("cast")).isFalse();
    }

    @Test
    void splitRefusesTheOnlyAdapterAndABoundPairing() {
        registry.save(shield().withAdapter("cast", Map.of("port", "8009")));
        registry.save(new Device("cast-10-0-0-9", "Kitchen", DeviceKind.CAST, "10.0.0.9",
                Map.of("cast", Map.of()), Instant.EPOCH));

        DeviceEnrollment enrollment = devices.enrollment();
        assertThatThrownBy(() -> enrollment.split("10-0-0-5", "androidtv"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cannot be split off");
        assertThatThrownBy(() -> enrollment.split("cast-10-0-0-9", "cast"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only one connection");
    }

    @Test
    void stateAndEventsCarryTheComposedStateOfAllAdapters() {
        registry.save(shield().withAdapter("cast", Map.of("port", "8009")));
        devices.start();
        published.clear();

        cast.handles.get("10-0-0-5").report(new DeviceState(DeviceStatus.CONNECTED, true, "Default Media Receiver",
                40, 100, false, Instant.now()));

        assertThat(devices.queries().state("10-0-0-5").currentApp()).isEqualTo("Default Media Receiver");
        assertThat(devices.queries().state("10-0-0-5").volumeLevel()).isEqualTo(40);
        assertThat(published).last().isInstanceOfSatisfying(DeviceStateChangedEvent.class, event -> {
            assertThat(event.deviceId()).isEqualTo("10-0-0-5");
            assertThat(event.state().currentApp()).isEqualTo("Default Media Receiver");
            assertThat(event.state().status()).isEqualTo(DeviceStatus.CONNECTED);
        });
    }

    @Test
    void aReceiverMergedByNameKeepsItsOwnAddressAndIsNotOfferedAgain() {
        registry.save(shield());
        DiscoveredDevice elsewhere = receiver("living room tv", "10.0.0.77");
        cast.visible.add(elsewhere);

        devices.onDiscovered(new DeviceDiscoveredEvent(elsewhere));

        assertThat(registry.findById("10-0-0-5").orElseThrow().adapterSettings("cast"))
                .containsEntry("host", "10.0.0.77");
        assertThat(devices.enrollment().addable()).isEmpty();
        DeviceEnrollment enrollment = devices.enrollment();
        assertThatThrownBy(() -> enrollment.addDiscovered("cast", "10.0.0.77", 8009))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already added");
        devices.onDiscovered(new DeviceDiscoveredEvent(elsewhere));
        assertThat(registry.findAll()).hasSize(1);
    }

    @Test
    void splittingAReceiverMergedFromElsewhereGivesItItsOwnAddress() {
        registry.save(shield().withAdapter("cast", Map.of("host", "10.0.0.77", "port", "8009")));

        Device split = devices.enrollment().split("10-0-0-5", "cast");

        assertThat(split.id()).isEqualTo("cast-10-0-0-77");
        assertThat(split.host()).isEqualTo("10.0.0.77");
    }

    @Test
    void adoptingPrefersTheReceiverAtTheSameAddressOverOneWithTheSameName() {
        cast.visible.add(receiver("Living Room TV", "10.0.0.99"));
        cast.visible.add(receiver("SHIELD", "10.0.0.5"));

        devices.enrollment().adopt(shield());

        assertThat(registry.findById("10-0-0-5").orElseThrow().adapterSettings("cast"))
                .containsEntry("host", "10.0.0.5");
    }

    @Test
    void adoptingAbsorbsAReceiverByNameOnlyWhenTheNameIsUnambiguous() {
        cast.visible.add(receiver("Living Room TV", "10.0.0.98"));
        cast.visible.add(receiver("living room tv", "10.0.0.99"));

        devices.enrollment().adopt(shield());

        assertThat(registry.findById("10-0-0-5").orElseThrow().hasAdapter("cast"))
                .as("two receivers share the name").isFalse();

        cast.visible.clear();
        cast.visible.add(receiver("Bedroom TV", "10.0.0.97"));
        registry.save(new Device("10-0-0-6", "Bedroom TV", DeviceKind.ANDROID_TV, "10.0.0.6",
                Map.of("androidtv", Map.of()), Instant.EPOCH));

        devices.enrollment().adopt(new Device("10-0-0-7", "Bedroom TV", DeviceKind.ANDROID_TV, "10.0.0.7",
                Map.of("androidtv", Map.of()), Instant.EPOCH));

        assertThat(registry.findById("10-0-0-7").orElseThrow().hasAdapter("cast"))
                .as("another registered device has the name").isFalse();

        cast.visible.clear();
        cast.visible.add(receiver("Office TV", "10.0.0.96"));

        devices.enrollment().adopt(new Device("10-0-0-8", "Office TV", DeviceKind.ANDROID_TV, "10.0.0.8",
                Map.of("androidtv", Map.of()), Instant.EPOCH));

        assertThat(registry.findById("10-0-0-8").orElseThrow().adapterSettings("cast"))
                .containsEntry("host", "10.0.0.96");
    }

    @Test
    void aReceiverThatChangedAddressIsReconnectedAtItsNewAddress() {
        registry.save(shield().withAdapter("cast", Map.of("host", "10.0.0.5", "port", "8009", "stableId", "abc")));
        devices.start();
        published.clear();

        devices.onDiscovered(new DeviceDiscoveredEvent(receiver("SHIELD", "10.0.0.50")));

        Device updated = registry.findById("10-0-0-5").orElseThrow();
        assertThat(updated.adapterSettings("cast")).containsEntry("host", "10.0.0.50");
        assertThat(registry.findAll()).hasSize(1);
        assertThat(cast.handles).containsKey("10-0-0-5");
        assertThat(published).anySatisfy(event -> assertThat(event).isInstanceOfSatisfying(
                DeviceStateChangedEvent.class, e -> assertThat(e.deviceId()).isEqualTo("10-0-0-5")));
    }

    @Test
    void aReceiverAtItsKnownAddressIsNotReconnectedAgain() {
        registry.save(shield().withAdapter("cast", Map.of("host", "10.0.0.5", "port", "8009", "stableId", "abc")));
        devices.start();
        published.clear();

        devices.onDiscovered(new DeviceDiscoveredEvent(receiver("SHIELD", "10.0.0.5")));

        assertThat(published).isEmpty();
    }

    @Test
    void aReceiverAnnouncedAfterStartupIsMergedByTheListener() {
        registry.save(shield());
        devices.start();
        cast.visible.add(receiver("SHIELD", "10.0.0.5"));

        devices.onDiscovered(new DeviceDiscoveredEvent(receiver("SHIELD", "10.0.0.5")));

        assertThat(registry.findById("10-0-0-5").orElseThrow().hasAdapter("cast")).isTrue();
        assertThat(devices.enrollment().addable()).isEmpty();
    }

    @Test
    void attachAddsTheAdapterToTheRegisteredDeviceAtTheSameHostAndReconnectsIt() {
        StubAdapter alpha = new StubAdapter("alpha", DeviceKind.CAST, false, false, Capability.VOLUME);
        StubAdapter beta = new StubAdapter("beta", DeviceKind.WEBOS, false, false,
                Capability.REMOTE_KEYS, Capability.APP_LINK);
        DeviceRegistry attachRegistry = new JsonFileDeviceRegistry(dir.resolve("attach-devices.json"));
        attachRegistry.save(new Device("tv", "Living Room TV", DeviceKind.CAST, "10.0.0.60",
                Map.of("alpha", Map.of()), Instant.EPOCH));

        try (Devices attachDevices = Devices.assemble(attachRegistry, List.of(alpha, beta), published::add)) {
            attachDevices.start();
            StubAdapter.StubHandle firstAlpha = alpha.handles.get("tv");

            Device result = attachDevices.enrollment().attach("10.0.0.60", "[LG] webOS TV", DeviceKind.WEBOS, "beta",
                    _ -> Map.of("clientKey", "k"));

            assertThat(result.id()).isEqualTo("tv");
            assertThat(attachRegistry.findAll()).hasSize(1);
            Device saved = attachRegistry.findById("tv").orElseThrow();
            assertThat(List.copyOf(saved.adapters().keySet())).containsExactly("alpha", "beta");
            assertThat(saved.adapterSettings("beta")).containsEntry("clientKey", "k");
            assertThat(firstAlpha.closed).isTrue();
            assertThat(alpha.handles.get("tv")).isNotSameAs(firstAlpha);
            assertThat(beta.handles).containsKey("tv");
            assertThat(attachDevices.queries().capabilities("tv")).containsExactlyInAnyOrder(
                    Capability.VOLUME, Capability.REMOTE_KEYS, Capability.APP_LINK);
        }
    }

    @Test
    void attachRegistersANewDeviceWhenNoHostMatches() {
        StubAdapter alpha = new StubAdapter("alpha", DeviceKind.CAST, false, false, Capability.VOLUME);
        StubAdapter beta = new StubAdapter("beta", DeviceKind.WEBOS, false, false,
                Capability.REMOTE_KEYS, Capability.APP_LINK);
        DeviceRegistry attachRegistry = new JsonFileDeviceRegistry(dir.resolve("attach-devices-2.json"));

        try (Devices attachDevices = Devices.assemble(attachRegistry, List.of(alpha, beta), published::add)) {
            Device result = attachDevices.enrollment().attach("10.0.0.61", "Samsung", DeviceKind.TIZEN, "beta", _ -> Map.of());

            assertThat(result.id()).isEqualTo("beta-10-0-0-61");
            assertThat(result.kind()).isEqualTo(DeviceKind.TIZEN);
            assertThat(attachDevices.queries().states()).containsKey("beta-10-0-0-61");
        }
    }
}
