package dev.andre.homecontrol.adapters.androidtv;

import dev.andre.homecontrol.adapters.androidtv.protocol.ClientCertificate;
import dev.andre.homecontrol.adapters.androidtv.protocol.FakePairingServer;
import dev.andre.homecontrol.adapters.androidtv.protocol.FakeRemoteServer;
import dev.andre.homecontrol.core.CodePairingOutcome;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DeviceStateChangedEvent;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.device.Devices;
import dev.andre.homecontrol.device.JsonFileDeviceRegistry;
import dev.andre.homecontrol.storage.DataDirectory;
import dev.andre.homecontrol.testsupport.TestCredentials;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * An Android TV whose address changed, through the real registry, enrollment and adapter, with fakes on two loopback
 * addresses: the device answers at {@link #NEW_ADDRESS} alone, and nothing listens at {@link #OLD_ADDRESS} any more.
 */
class AddressChangeTest {

    private static final String OLD_ADDRESS = "127.0.0.2";
    private static final String NEW_ADDRESS = "127.0.0.3";
    private static final String ID = "living";

    @TempDir
    Path dir;

    /** The Shield's own certificate, which its pairing stored; it presents the same one at either address. */
    private final ClientCertificate shield = ClientCertificate.generate("fake-shield");
    private final List<Object> published = new CopyOnWriteArrayList<>();
    private final ApplicationEventPublisher publisher = published::add;

    private AndroidTvProperties properties() {
        return new AndroidTvProperties(true, "shield", Duration.ofSeconds(10), Duration.ofSeconds(1),
                Duration.ofSeconds(4));
    }

    /** The Shield as paired at its old address, with a Cast entry merged in and the command port its fake listens on. */
    private Device pairedAtTheOldAddress(int port) {
        return new Device(ID, "Living Room", DeviceKind.ANDROID_TV, OLD_ADDRESS,
                Map.of(AndroidTvSettings.ADAPTER_ID,
                        new AndroidTvSettings(port, ClientCertificate.fingerprintOf(shield.certificate())).toMap(),
                        "cast", Map.of("host", OLD_ADDRESS, "port", "8009")),
                Instant.EPOCH);
    }

    @Test
    void aShieldPairedAgainAtItsNewAddressKeepsItsEntryAndReconnectsThere() throws Exception {
        try (FakeRemoteServer remote = new FakeRemoteServer(shield, NEW_ADDRESS)) {
            DeviceRegistry registry = new JsonFileDeviceRegistry(dir.resolve(DataDirectory.DEVICES));
            registry.save(pairedAtTheOldAddress(remote.port()));
            CertificateStore certificates = new CertificateStore(dir.resolve(DataDirectory.KEYSTORE),
                    "shield".toCharArray());
            certificates.save(ID, TestCredentials.clientCertificate());

            try (Devices devices = Devices.assemble(registry,
                    List.of(new AndroidTvAdapter(certificates, properties(), new MdnsDiscovery(false))), publisher)) {
                devices.start();
                PairingService pairing = new PairingService(certificates, devices.enrollment(), devices.queries(),
                        new DataDirectory(dir));

                try (FakePairingServer pairingPort = new FakePairingServer(shield)) {
                    pairing.begin(NEW_ADDRESS, pairingPort.port(), "SHIELD");
                    assertThat(pairing.submit(pairingPort.awaitDisplayedCode()))
                            .isInstanceOf(CodePairingOutcome.Paired.class);
                }

                await().atMost(Duration.ofSeconds(10))
                        .until(() -> devices.queries().state(ID).status() == DeviceStatus.CONNECTED);
                assertThat(registry.findAll()).singleElement()
                        .extracting(Device::id, Device::name, Device::host, device -> device.adapters().keySet())
                        .containsExactly(ID, "Living Room", NEW_ADDRESS, Set.of(AndroidTvSettings.ADAPTER_ID, "cast"));
                assertThat(published).anySatisfy(event -> assertThat(event)
                        .isInstanceOfSatisfying(DeviceStateChangedEvent.class, changed -> assertThat(changed)
                                .extracting(DeviceStateChangedEvent::deviceId, e -> e.state().status())
                                .containsExactly(ID, DeviceStatus.CONNECTED)));
            }
        }
    }
}
