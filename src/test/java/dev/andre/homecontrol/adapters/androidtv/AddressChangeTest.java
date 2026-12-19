package dev.andre.homecontrol.adapters.androidtv;

import dev.andre.homecontrol.adapters.androidtv.protocol.ClientCertificate;
import dev.andre.homecontrol.adapters.androidtv.protocol.FakePairingServer;
import dev.andre.homecontrol.adapters.androidtv.protocol.FakeRemoteServer;
import dev.andre.homecontrol.core.CodePairingOutcome;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceMovedEvent;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DeviceStateChangedEvent;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.device.Devices;
import dev.andre.homecontrol.device.JsonFileDeviceRegistry;
import dev.andre.homecontrol.discovery.MdnsBrowser;
import dev.andre.homecontrol.storage.DataDirectory;
import dev.andre.homecontrol.testsupport.TestCredentials;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

/**
 * An Android TV whose address changed, through the real registry, enrollment and adapter, with fakes on two loopback
 * addresses: unless a test says otherwise, the device answers at {@link #NEW_ADDRESS} alone, and nothing listens at
 * {@link #OLD_ADDRESS} any more.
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
    private final MdnsDiscovery discovery = new MdnsDiscovery(false);
    /** The devices the events go to, as Spring delivers them to {@link Devices#onMoved}. */
    private volatile Devices running;
    private final ApplicationEventPublisher publisher = event -> {
        published.add(event);
        if (event instanceof DeviceMovedEvent moved && running != null) {
            running.onMoved(moved);
        }
    };

    private AndroidTvProperties properties() {
        return new AndroidTvProperties(true, "shield", Duration.ofSeconds(10), Duration.ofSeconds(1),
                Duration.ofSeconds(4));
    }

    /** The Shield as paired at its old address, with a Cast entry merged in, and the command port it answers on. */
    private Device pairedAtTheOldAddress(int port) {
        return new Device(ID, "Living Room", DeviceKind.ANDROID_TV, OLD_ADDRESS,
                Map.of(AndroidTvSettings.ADAPTER_ID,
                        new AndroidTvSettings(port, fingerprint(shield)).toMap(),
                        "cast", Map.of("host", OLD_ADDRESS, "port", "8009")),
                Instant.EPOCH);
    }

    private static String fingerprint(ClientCertificate identity) {
        return ClientCertificate.fingerprintOf(identity.certificate());
    }

    private DeviceRegistry registry(Device... devices) {
        DeviceRegistry registry = new JsonFileDeviceRegistry(dir.resolve(DataDirectory.DEVICES));
        for (Device device : devices) {
            registry.save(device);
        }
        return registry;
    }

    /** The keystore with a key under each of {@code aliases}. */
    private CertificateStore certificates(String... aliases) {
        CertificateStore certificates =
                new CertificateStore(dir.resolve(DataDirectory.KEYSTORE), "shield".toCharArray());
        for (String alias : aliases) {
            certificates.save(alias, TestCredentials.clientCertificate());
        }
        return certificates;
    }

    private Devices start(DeviceRegistry registry, CertificateStore certificates) {
        return start(registry, certificates, properties());
    }

    private Devices start(DeviceRegistry registry, CertificateStore certificates, AndroidTvProperties properties) {
        Devices devices = Devices.assemble(registry,
                List.of(new AndroidTvAdapter(certificates, properties, discovery, publisher)), publisher);
        running = devices;
        devices.start();
        return devices;
    }

    private void announce(String address, int port) throws UnknownHostException {
        discovery.resolved(new MdnsBrowser.MdnsService(MdnsDiscovery.SERVICE_TYPE, "SHIELD",
                List.of(InetAddress.getByName(address)), port, Map.of()));
    }

    private static DeviceStatus status(Devices devices, String id) {
        return devices.queries().state(id).status();
    }

    @Test
    void aShieldPairedAgainAtItsNewAddressKeepsItsEntryAndReconnectsThere() throws Exception {
        try (FakeRemoteServer remote = new FakeRemoteServer(shield, NEW_ADDRESS)) {
            DeviceRegistry registry = registry(pairedAtTheOldAddress(remote.port()));
            CertificateStore certificates = certificates(ID);

            try (Devices devices = start(registry, certificates)) {
                PairingService pairing = new PairingService(certificates, devices.enrollment(), devices.queries(),
                        new DataDirectory(dir));

                try (FakePairingServer pairingPort = new FakePairingServer(shield)) {
                    pairing.begin(NEW_ADDRESS, pairingPort.port(), "SHIELD");
                    assertThat(pairing.submit(pairingPort.awaitDisplayedCode()))
                            .isInstanceOf(CodePairingOutcome.Paired.class);
                }

                await().atMost(Duration.ofSeconds(10)).until(() -> status(devices, ID) == DeviceStatus.CONNECTED);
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

    @Test
    void aShieldThatAnnouncesItselfAtANewAddressIsMovedThereAfterAPinnedHandshake() throws Exception {
        try (FakeRemoteServer remote = new FakeRemoteServer(shield, NEW_ADDRESS)) {
            DeviceRegistry registry = registry(pairedAtTheOldAddress(AndroidTvSettings.DEFAULT_PORT));

            try (Devices devices = start(registry, certificates(ID))) {
                announce(NEW_ADDRESS, remote.port());

                await().atMost(Duration.ofSeconds(10)).until(() -> status(devices, ID) == DeviceStatus.CONNECTED);
                assertThat(registry.findAll()).singleElement()
                        .extracting(Device::name, Device::host, AndroidTvSettings::of,
                                device -> device.adapters().keySet())
                        .containsExactly("Living Room", NEW_ADDRESS,
                                new AndroidTvSettings(remote.port(), fingerprint(shield)),
                                Set.of(AndroidTvSettings.ADAPTER_ID, "cast"));
                assertThat(published).contains(new DeviceMovedEvent(ID, AndroidTvSettings.ADAPTER_ID, OLD_ADDRESS,
                        NEW_ADDRESS, Map.of("port", String.valueOf(remote.port())),
                        Map.of(AndroidTvSettings.FINGERPRINT, fingerprint(shield))));
            }
        }
    }

    @Test
    void aShieldThatAnnouncesItsNewAddressBeforeItsOldConnectionDropsIsFollowedThereOnceItDoes() throws Exception {
        try (FakeRemoteServer home = new FakeRemoteServer(shield, OLD_ADDRESS);
             FakeRemoteServer moved = new FakeRemoteServer(shield, NEW_ADDRESS)) {
            DeviceRegistry registry = registry(pairedAtTheOldAddress(home.port()));

            try (Devices devices = start(registry, certificates(ID))) {
                await().atMost(Duration.ofSeconds(10)).until(() -> status(devices, ID) == DeviceStatus.CONNECTED);
                // DHCP gave the Shield a new address: it announces itself there at once, before the connection to
                // the old one is seen dead.
                announce(NEW_ADDRESS, moved.port());
                home.close();

                await().atMost(Duration.ofSeconds(10)).until(() -> status(devices, ID) == DeviceStatus.CONNECTED
                        && registry.findById(ID).map(Device::host).filter(NEW_ADDRESS::equals).isPresent());
            }
        }
    }

    @Test
    void aShieldListedAtANewAddressIsLookedForThereWhenItsOwnAddressFails() throws Exception {
        try (FakeRemoteServer remote = new FakeRemoteServer(shield, NEW_ADDRESS)) {
            DeviceRegistry registry = registry(pairedAtTheOldAddress(AndroidTvSettings.DEFAULT_PORT));
            // Announced while no session was there to hear it.
            announce(NEW_ADDRESS, remote.port());

            try (Devices devices = start(registry, certificates(ID))) {
                await().atMost(Duration.ofSeconds(10)).until(() -> status(devices, ID) == DeviceStatus.CONNECTED);
                assertThat(registry.findAll()).singleElement().extracting(Device::host).isEqualTo(NEW_ADDRESS);
            }
        }
    }

    @Test
    void aShieldThatStaysUnreachableIsLookedForAtAnotherAddressOnlyOnceInAWhile() throws Exception {
        try (FakeRemoteServer stranger = new FakeRemoteServer(ClientCertificate.generate("fake-shield"), NEW_ADDRESS)) {
            Device paired = pairedAtTheOldAddress(AndroidTvSettings.DEFAULT_PORT);
            DeviceRegistry registry = registry(paired);
            announce(NEW_ADDRESS, stranger.port());
            AndroidTvProperties quickRetries = new AndroidTvProperties(true, "shield", Duration.ofSeconds(10),
                    Duration.ofMillis(100), Duration.ofMillis(200));

            try (Devices devices = start(registry, certificates(ID), quickRetries)) {
                await().atMost(Duration.ofSeconds(5)).until(() -> stranger.connections() >= 1);

                // Its session fails at the old address every 200 ms; each failure does not look for it again.
                await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(2))
                        .untilAsserted(() -> assertThat(stranger.connections()).isOne());
                assertThat(registry.findAll()).containsExactly(paired);
            }
        }
    }

    @Test
    void aShieldRegisteredByAHostNameIsNotMovedToTheAddressTheNameResolvesTo() throws Exception {
        try (FakeRemoteServer home = new FakeRemoteServer(shield, "127.0.0.1")) {
            Device paired = AndroidTvSettings.device(ID, "Living Room", "localhost", home.port(), fingerprint(shield),
                    Instant.EPOCH);
            DeviceRegistry registry = registry(paired);
            // Retries a minute apart, so only the announcement can bring the session back within the test.
            AndroidTvProperties slowRetries = new AndroidTvProperties(true, "shield", Duration.ofSeconds(10),
                    Duration.ofMinutes(1), Duration.ofMinutes(1));

            try (Devices devices = start(registry, certificates(ID), slowRetries)) {
                await().atMost(Duration.ofSeconds(10)).until(() -> status(devices, ID) == DeviceStatus.CONNECTED);
                // mDNS names the address, not the name it was registered by.
                announce("127.0.0.1", home.port());
                // The Shield restarts: the connection drops, and it announces itself again where it was.
                home.hangUp();
                await().atMost(Duration.ofSeconds(10)).until(() -> status(devices, ID) != DeviceStatus.CONNECTED);
                announce("127.0.0.1", home.port());

                await().atMost(Duration.ofSeconds(10)).until(() -> status(devices, ID) == DeviceStatus.CONNECTED);
                assertThat(registry.findAll()).containsExactly(paired);
                assertThat(published).noneMatch(DeviceMovedEvent.class::isInstance);
            }
        }
    }

    @Test
    void aDeviceWithAnotherCertificateAtTheAnnouncedAddressMovesNothing() throws Exception {
        try (FakeRemoteServer stranger = new FakeRemoteServer(ClientCertificate.generate("fake-shield"), NEW_ADDRESS)) {
            Device paired = pairedAtTheOldAddress(AndroidTvSettings.DEFAULT_PORT);
            DeviceRegistry registry = registry(paired);

            try (Devices devices = start(registry, certificates(ID))) {
                announce(NEW_ADDRESS, stranger.port());

                await().atMost(Duration.ofSeconds(5)).until(() -> stranger.connections() >= 1);
                await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
                    assertThat(registry.findAll()).containsExactly(paired);
                    assertThat(published).noneMatch(DeviceMovedEvent.class::isInstance);
                    assertThat(status(devices, ID)).isNotEqualTo(DeviceStatus.CONNECTED);
                });
            }
        }
    }

    @Test
    void aShieldConnectedAtItsOwnAddressIsNotLookedForElsewhere() throws Exception {
        try (FakeRemoteServer home = new FakeRemoteServer(shield, OLD_ADDRESS);
             FakeRemoteServer elsewhere = new FakeRemoteServer(shield, NEW_ADDRESS)) {
            Device paired = pairedAtTheOldAddress(home.port());
            DeviceRegistry registry = registry(paired);

            try (Devices devices = start(registry, certificates(ID))) {
                await().atMost(Duration.ofSeconds(10)).until(() -> status(devices, ID) == DeviceStatus.CONNECTED);
                announce(NEW_ADDRESS, elsewhere.port());

                await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
                    assertThat(elsewhere.connections()).isZero();
                    assertThat(registry.findAll()).containsExactly(paired);
                });
            }
        }
    }

    @Test
    void anAnnouncementWhereADeviceIsConnectedChecksNoOtherDeviceThere() throws Exception {
        Device bedroom = AndroidTvSettings.device("bedroom", "Bedroom", NEW_ADDRESS, AndroidTvSettings.DEFAULT_PORT,
                fingerprint(ClientCertificate.generate("fake-shield")), Instant.EPOCH);
        try (FakeRemoteServer home = new FakeRemoteServer(shield, OLD_ADDRESS);
             FakeRemoteServer watching = new FakeRemoteServer(ClientCertificate.generate("fake-shield"), OLD_ADDRESS)) {
            DeviceRegistry registry = registry(pairedAtTheOldAddress(home.port()), bedroom);

            try (Devices devices = start(registry, certificates(ID, "bedroom"))) {
                await().atMost(Duration.ofSeconds(10)).until(() -> status(devices, ID) == DeviceStatus.CONNECTED);
                // The connected Shield announces itself again; a check of the bedroom device would reach this port.
                announce(OLD_ADDRESS, watching.port());

                await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2))
                        .untilAsserted(() -> assertThat(watching.connections()).isZero());
            }
        }
    }

    @Test
    void aSecondEntryOfTheDeviceRegisteredAtTheAnnouncedAddressIsNotMovedOntoIt() throws Exception {
        try (FakeRemoteServer remote = new FakeRemoteServer(shield, NEW_ADDRESS)) {
            // Pairing the Shield again at its new address used to add a second entry. That one is at the address the
            // Shield announces, though not connected yet: the old entry must not join it there.
            Device old = pairedAtTheOldAddress(AndroidTvSettings.DEFAULT_PORT);
            Device second = AndroidTvSettings.device("127-0-0-3", "SHIELD", NEW_ADDRESS, AndroidTvSettings.DEFAULT_PORT,
                    fingerprint(shield), Instant.EPOCH);
            DeviceRegistry registry = registry(old, second);

            try (Devices devices = start(registry, certificates(ID, "127-0-0-3"))) {
                announce(NEW_ADDRESS, remote.port());

                await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
                    assertThat(remote.connections()).isZero();
                    assertThat(registry.findAll()).containsExactly(old, second);
                });
            }
        }
    }

    @Test
    void twoShieldsThatSwappedAddressesAreEachFoundAtTheOther() throws Exception {
        ClientCertificate bedroomShield = ClientCertificate.generate("fake-shield");
        try (FakeRemoteServer livingAtNew = new FakeRemoteServer(shield, NEW_ADDRESS);
             FakeRemoteServer bedroomAtOld = new FakeRemoteServer(bedroomShield, OLD_ADDRESS)) {
            DeviceRegistry registry = registry(
                    AndroidTvSettings.device(ID, "Living Room", OLD_ADDRESS, bedroomAtOld.port(), fingerprint(shield),
                            Instant.EPOCH),
                    AndroidTvSettings.device("bedroom", "Bedroom", NEW_ADDRESS, livingAtNew.port(),
                            fingerprint(bedroomShield), Instant.EPOCH));

            try (Devices devices = start(registry, certificates(ID, "bedroom"))) {
                // Each meets the other's certificate at its own address.
                await().atMost(Duration.ofSeconds(10)).until(() -> status(devices, ID) == DeviceStatus.UNPAIRED
                        && status(devices, "bedroom") == DeviceStatus.UNPAIRED);

                announce(NEW_ADDRESS, livingAtNew.port());
                await().atMost(Duration.ofSeconds(10)).until(() -> status(devices, ID) == DeviceStatus.CONNECTED);
                announce(OLD_ADDRESS, bedroomAtOld.port());
                await().atMost(Duration.ofSeconds(10))
                        .until(() -> status(devices, "bedroom") == DeviceStatus.CONNECTED);

                assertThat(registry.findAll()).extracting(Device::id, Device::host)
                        .containsExactlyInAnyOrder(tuple(ID, NEW_ADDRESS), tuple("bedroom", OLD_ADDRESS));
            }
        }
    }
}
