package dev.andre.homecontrol.adapters.bluetooth;

import dev.andre.homecontrol.adapters.bluetooth.bluez.BluetoothDeviceInfo;
import dev.andre.homecontrol.adapters.bluetooth.bluez.FakeBluezClient;
import dev.andre.homecontrol.adapters.bluetooth.player.InProcessMpvLauncher;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceHandle;
import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.device.Devices;
import dev.andre.homecontrol.device.JsonFileDeviceRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static dev.andre.homecontrol.adapters.bluetooth.bluez.BluezFailure.BLUEZ_NOT_RUNNING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;

class BluetoothSpeakerAdapterTest {

    private final FakeBluezClient bluez = new FakeBluezClient();
    private final InProcessMpvLauncher launcher = new InProcessMpvLauncher();
    private final BluetoothSpeakerAdapter adapter = new BluetoothSpeakerAdapter(BluetoothProperties.defaults(), bluez, launcher);

    private final ExecutorService background = Executors.newVirtualThreadPerTaskExecutor();

    @TempDir
    Path dir;

    @AfterEach
    void tearDown() {
        background.shutdownNow();
        launcher.close();
    }

    private Device speaker(String address) {
        return new Device(BluetoothSettings.deviceId(address), "JBL Flip 5", DeviceKind.BLUETOOTH, address,
                Map.of(BluetoothSettings.ADAPTER_ID, new BluetoothSettings(address, FakeBluezClient.ADAPTER, "").toMap()),
                Instant.now());
    }

    @Test
    void declaresALocalAudioSink() {
        Device device = speaker("AA:BB:CC:DD:EE:FF");
        assertThat(adapter.id()).isEqualTo("bluetooth");
        assertThat(adapter.kind()).isEqualTo(DeviceKind.BLUETOOTH);
        assertThat(adapter.capabilities(device)).containsExactlyInAnyOrder(Capability.LOCAL_AUDIO_SINK, Capability.VOLUME);
        assertThat(adapter.discovered()).isEmpty();
        assertThat(adapter.settingsFor(null)).isEmpty();
    }

    @Test
    void aSpeakerKeepsItsOwnAddressInsideAnotherDevice() {
        Device tv = new Device("tv", "Living Room TV", DeviceKind.WEBOS, "192.168.1.30",
                Map.of("webos", Map.of()), Instant.EPOCH)
                .withAdapter("bluetooth", speaker("AA:BB:CC:DD:EE:FF").adapterSettings("bluetooth"));

        assertThat(adapter.remembersOwnHost()).isTrue();
        assertThat(adapter.hostOf(tv)).isEqualTo("AA:BB:CC:DD:EE:FF");
        assertThat(adapter.hostOf(new Device("plain", "Plain", DeviceKind.BLUETOOTH, "AA:BB:CC:DD:EE:01",
                Map.of("bluetooth", Map.of()), Instant.EPOCH))).isEqualTo("AA:BB:CC:DD:EE:01");
    }

    @Test
    void forgetLeavesTheHostAlone() {
        Device device = speaker("AA:BB:CC:DD:EE:FF");
        bluez.known("AA:BB:CC:DD:EE:FF", "JBL Flip 5");
        adapter.forget(device);
        assertThat(bluez.calls()).isEmpty();
    }

    @Test
    void afterForgetUnpairsOnTheHost() {
        Device device = speaker("AA:BB:CC:DD:EE:FF");
        bluez.known("AA:BB:CC:DD:EE:FF", "JBL Flip 5");
        adapter.afterForget(device);
        assertThat(bluez.calls()).contains("remove AA:BB:CC:DD:EE:FF");
    }

    @Test
    void afterForgetNeverFails() {
        Device device = speaker("AA:BB:CC:DD:EE:FF");
        bluez.unavailable(BLUEZ_NOT_RUNNING);
        assertThatCode(() -> adapter.afterForget(device)).doesNotThrowAnyException();
    }

    /** BlueZ may take up to its reply timeout to unpair: meanwhile pairings, merges and learned settings go on. */
    @Test
    void aSlowUnpairingHoldsUpNoOtherChangeToTheDevices() throws Exception {
        Device jbl = speaker("AA:BB:CC:DD:EE:FF");
        bluez.known("AA:BB:CC:DD:EE:FF", "JBL Flip 5");
        CountDownLatch removing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        bluez.whenCalled("remove", () -> {
            removing.countDown();
            try {
                release.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        Device tv = new Device("tv", "Living Room TV", DeviceKind.WEBOS, "192.168.1.30", Map.of("webos", Map.of()),
                Instant.now());
        try (Devices devices = Devices.assemble(new JsonFileDeviceRegistry(dir.resolve("devices.json")),
                List.of(adapter), event -> { })) {
            DeviceEnrollment enrollment = devices.enrollment();
            enrollment.adopt(jbl);
            Future<?> forgetting = background.submit(() -> enrollment.forget(jbl.id()));
            assertThat(removing.await(5, TimeUnit.SECONDS)).isTrue();

            background.submit(() -> enrollment.adopt(tv)).get(5, TimeUnit.SECONDS);

            assertThat(devices.queries().devices()).extracting(Device::id).containsExactly("tv");
            release.countDown();
            forgetting.get(5, TimeUnit.SECONDS);
        }
        assertThat(bluez.calls()).endsWith("remove AA:BB:CC:DD:EE:FF");
    }

    @Test
    void connectStartsASession() {
        Device device = speaker("AA:BB:CC:DD:EE:FF");
        bluez.known("AA:BB:CC:DD:EE:FF", "JBL Flip 5").paired(true).connected(true)
                .uuids(BluetoothDeviceInfo.A2DP_SINK);
        List<DeviceState> states = new CopyOnWriteArrayList<>();
        DeviceHandle handle = adapter.connect(device, states::add);
        try {
            assertThat(handle).isInstanceOf(BluetoothSpeakerSession.class);
            await().untilAsserted(() -> assertThat(states).isNotEmpty());
        } finally {
            handle.close();
        }
    }

    @Test
    void theSetupPageFindsASpeakersOpenSessionUntilItCloses() {
        Device device = speaker("AA:BB:CC:DD:EE:FF");
        bluez.known("AA:BB:CC:DD:EE:FF", "JBL Flip 5").paired(true).connected(true)
                .uuids(BluetoothDeviceInfo.A2DP_SINK);
        DeviceHandle replaced = adapter.connect(device, state -> { });
        DeviceHandle replacement = adapter.connect(device, state -> { });

        replaced.close();
        assertThat(adapter.session(device.id())).get().isSameAs(replacement);

        replacement.close();
        assertThat(adapter.session(device.id())).isEmpty();
    }
}
