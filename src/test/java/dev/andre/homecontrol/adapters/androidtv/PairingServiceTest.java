package dev.andre.homecontrol.adapters.androidtv;

import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.CodePairingOutcome;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.adapters.androidtv.protocol.ClientCertificate;
import dev.andre.homecontrol.adapters.androidtv.protocol.FakePairingServer;
import dev.andre.homecontrol.adapters.androidtv.protocol.RefusingPairingServer;
import dev.andre.homecontrol.storage.DataDirectory;
import dev.andre.homecontrol.storage.StorageException;
import dev.andre.homecontrol.testsupport.TestCredentials;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PairingServiceTest {

    @TempDir
    Path dir;

    private FakePairingServer fakeDevice;
    private PairingService service;
    private DeviceEnrollment enrollment;
    private DeviceQueries devices;
    private CertificateStore certificates;
    /** The registry the mocked enrollment keeps, in the order devices were saved. */
    private final List<Device> registered = new CopyOnWriteArrayList<>();
    /** True while the mocked enrollment runs a pairing's pick, as the registry lock is held then. */
    private volatile boolean adopting;
    /** The hosts {@link #resolver} looked up while {@link #adopting}. */
    private final List<String> lookedUpWhileAdopting = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        fakeDevice = new FakePairingServer();
        enrollment = mock(DeviceEnrollment.class);
        when(enrollment.adoptPaired(any())).thenAnswer(invocation -> adopt(invocation.getArgument(0)));
        devices = mock(DeviceQueries.class);
        when(devices.devices()).thenAnswer(_ -> List.copyOf(registered));
        certificates = new CertificateStore(dir.resolve(DataDirectory.KEYSTORE), "shield".toCharArray());
        service = new PairingService(certificates, enrollment, devices, new DataDirectory(dir), this::resolve);
    }

    /** As the enrollment does, without the other adapters and the connections: the device replaces its id's entry. */
    private Device adopt(Function<List<Device>, Device> pairing) {
        adopting = true;
        try {
            Device device = pairing.apply(List.copyOf(registered));
            registered.removeIf(existing -> existing.id().equals(device.id()));
            registered.add(device);
            return device;
        } finally {
            adopting = false;
        }
    }

    /**
     * {@code shield.lan} and {@code localhost} are 127.0.0.1, {@code elsewhere.lan} 127.0.0.9; the tests' other hosts
     * are addresses. A pairing connects to its host for real, so only {@code localhost} can be paired at by name.
     */
    private Optional<InetAddress> resolve(String host) {
        if (adopting) {
            lookedUpWhileAdopting.add(host);
        }
        return Optional.of(InetAddress.ofLiteral(switch (host) {
            case "shield.lan", "localhost" -> "127.0.0.1";
            case "elsewhere.lan" -> "127.0.0.9";
            default -> host;
        }));
    }

    /**
     * A code the device does not show: the shown one with another check byte. That byte comes from both keys, which are
     * new in each run, so a fixed code that ends like the fake's is the right one now and then.
     */
    private static String otherThan(String displayed) {
        int otherCheckByte = (Integer.parseInt(displayed.substring(0, 2), 16) + 1) & 0xFF;
        return "%02X".formatted(otherCheckByte) + displayed.substring(2);
    }

    private static String fingerprint(ClientCertificate identity) {
        return ClientCertificate.fingerprintOf(identity.certificate());
    }

    @AfterEach
    void tearDown() throws Exception {
        service.cancel();
        fakeDevice.close();
    }

    @Test
    void pairsAndHandsTheDeviceToTheSessionManager() throws Exception {
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");

        CodePairingOutcome result = service.submit(fakeDevice.awaitDisplayedCode());

        assertThat(registered).singleElement().satisfies(device -> {
            assertThat(result).isEqualTo(new CodePairingOutcome.Paired(device, true));
            assertThat(device).extracting(Device::id, Device::name, Device::host)
                    .containsExactly("127-0-0-1", "Living Room Shield", "127.0.0.1");
            assertThat(AndroidTvSettings.of(device))
                    .isEqualTo(new AndroidTvSettings(6466, ClientCertificate.fingerprintOf(fakeDevice.certificate())));
        });
        assertThat(certificates.load("127-0-0-1")).get()
                .extracting(ClientCertificate::certificate)
                .isEqualTo(fakeDevice.pairedClient());
    }

    @Test
    void aPairingThatIsAbandonedOrRefusedLeavesNoKeyInTheKeystore() throws Exception {
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        fakeDevice.awaitDisplayedCode();
        service.cancel();

        try (RefusingPairingServer rudeDevice = new RefusingPairingServer()) {
            int port = rudeDevice.port();
            assertThatThrownBy(() -> service.begin("127.0.0.1", port, "Rude Shield")).isInstanceOf(IOException.class);
        }

        assertThat(dir.resolve(DataDirectory.KEYSTORE)).doesNotExist();
    }

    @Test
    void aWrongCodeLeavesNoKeyInTheKeystore() throws Exception {
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        String displayed = fakeDevice.awaitDisplayedCode();

        assertThat(service.submit(otherThan(displayed)))
                .isInstanceOf(CodePairingOutcome.WrongCode.class);

        assertThat(dir.resolve(DataDirectory.KEYSTORE)).doesNotExist();
    }

    @Test
    void reportsAWrongCodeAndEndsTheSession() throws Exception {
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        String displayed = fakeDevice.awaitDisplayedCode();

        CodePairingOutcome result = service.submit(otherThan(displayed));

        assertThat(result).isInstanceOf(CodePairingOutcome.WrongCode.class);
        assertThat(service.inProgress())
                .as("the device shows a new code, so the flow must restart")
                .isFalse();
    }

    @Test
    void reportsWhenNoPairingIsInFlight() {
        assertThat(service.submit("70B2C3")).isInstanceOf(CodePairingOutcome.Failed.class);
    }

    @Test
    void aDeviceWithANewCertificateAtARegisteredAddressIsPairedAgainInPlaceUnderTheNewName() throws Exception {
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        service.submit(fakeDevice.awaitDisplayedCode());

        try (FakePairingServer resetDevice = new FakePairingServer()) {
            // Same host, a different display name, a different certificate, as a reset device presents: the entry at
            // that address is paired again, not duplicated.
            service.begin("127.0.0.1", resetDevice.port(), "Bedroom Shield");
            service.submit(resetDevice.awaitDisplayedCode());

            assertThat(registered).singleElement().satisfies(device -> {
                assertThat(device).extracting(Device::id, Device::name)
                        .containsExactly("127-0-0-1", "Bedroom Shield");
                assertThat(AndroidTvSettings.of(device).certificateFingerprint())
                        .isEqualTo(ClientCertificate.fingerprintOf(resetDevice.certificate()));
            });
        }
    }

    @ParameterizedTest
    @CsvSource({"by its address, ' ', ", "from the discovered list, , SHIELD"})
    void aResetDevicePairedAgainWithoutATypedNameKeepsTheNameItHas(String how, String typed, String announced)
            throws Exception {
        registered.add(AndroidTvSettings.device("127-0-0-1", "Living Room", "127.0.0.1", 6466, "AA", Instant.EPOCH));

        service.begin("127.0.0.1", fakeDevice.port(), typed, announced);
        service.submit(fakeDevice.awaitDisplayedCode());

        assertThat(registered).as(how).singleElement().satisfies(device -> {
            assertThat(device).extracting(Device::id, Device::name).containsExactly("127-0-0-1", "Living Room");
            assertThat(AndroidTvSettings.of(device).certificateFingerprint())
                    .isEqualTo(ClientCertificate.fingerprintOf(fakeDevice.certificate()));
        });
    }

    @ParameterizedTest
    @CsvSource({"Living Room, SHIELD, Living Room", ", SHIELD, SHIELD", "'', '', 127.0.0.1", ", , 127.0.0.1"})
    void aNewDeviceIsCalledWhatSomeoneTypedOrElseWhatItAnnouncesOrElseItsHost(String typed, String announced,
                                                                             String name) throws Exception {
        service.begin("127.0.0.1", fakeDevice.port(), typed, announced);
        service.submit(fakeDevice.awaitDisplayedCode());

        assertThat(registered).singleElement().extracting(Device::name).isEqualTo(name);
    }

    @Test
    void aDevicePairedAgainAtItsAddressKeepsItsName() throws Exception {
        ClientCertificate shield = ClientCertificate.generate("fake-shield");
        try (FakePairingServer first = new FakePairingServer(shield)) {
            service.begin("127.0.0.1", first.port(), "Living Room Shield");
            service.submit(first.awaitDisplayedCode());
        }

        try (FakePairingServer again = new FakePairingServer(shield)) {
            service.begin("127.0.0.1", again.port(), "SHIELD");
            service.submit(again.awaitDisplayedCode());
        }

        assertThat(registered).singleElement()
                .extracting(Device::id, Device::name)
                .containsExactly("127-0-0-1", "Living Room Shield");
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aDeviceWithThePairedCertificateLandsOnItsEntryAtItsNewAddress(CapturedOutput output) throws Exception {
        ClientCertificate shield = ClientCertificate.generate("fake-shield");
        ClientCertificate oldKey = TestCredentials.clientCertificate();
        certificates.save("127-0-0-3", oldKey);
        registered.add(new Device("127-0-0-3", "Living Room", DeviceKind.ANDROID_TV, "127.0.0.3",
                Map.of(AndroidTvSettings.ADAPTER_ID, new AndroidTvSettings(6470, fingerprint(shield)).toMap()),
                Instant.EPOCH));

        try (FakePairingServer moved = new FakePairingServer(shield)) {
            service.begin("127.0.0.2", moved.port(), "SHIELD");
            CodePairingOutcome result = service.submit(moved.awaitDisplayedCode());

            assertThat(registered).singleElement().satisfies(device -> {
                assertThat(result).as("the entry it lands on, not one for its new address")
                        .isEqualTo(new CodePairingOutcome.Paired(device, true));
                assertThat(device).extracting(Device::id, Device::name, Device::host)
                        .containsExactly("127-0-0-3", "Living Room", "127.0.0.2");
                assertThat(AndroidTvSettings.of(device)).isEqualTo(new AndroidTvSettings(6470, fingerprint(shield)));
            });
            assertThat(certificates.load("127-0-0-3")).get()
                    .extracting(ClientCertificate::certificate)
                    .as("the new pairing's key, under the alias the device always had")
                    .isEqualTo(moved.pairedClient())
                    .isNotEqualTo(oldKey.certificate());
        }
        assertThat(certificates.load("127-0-0-2")).isEmpty();
        assertThat(output.getAll()).contains("Living Room was paired again at 127.0.0.2, its new address; it was at "
                + "127.0.0.3");
    }

    @Test
    void aDeviceWithThePairedCertificateLandsOnTheEntryAtItsAddressFirst() throws Exception {
        ClientCertificate shield = ClientCertificate.generate("fake-shield");
        // Two entries for one device, as pairing it again at a new address made before: the one there is kept.
        registered.add(AndroidTvSettings.device("127-0-0-3", "Old Shield", "127.0.0.3", 6466, fingerprint(shield),
                Instant.EPOCH));
        registered.add(AndroidTvSettings.device("127-0-0-2", "Shield", "127.0.0.2", 6466, fingerprint(shield),
                Instant.EPOCH));

        try (FakePairingServer device = new FakePairingServer(shield)) {
            service.begin("127.0.0.2", device.port(), "SHIELD");
            service.submit(device.awaitDisplayedCode());
        }

        assertThat(registered).extracting(Device::id, Device::host)
                .containsExactly(tuple("127-0-0-3", "127.0.0.3"), tuple("127-0-0-2", "127.0.0.2"));
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aDeviceRegisteredByAHostNameThatResolvesToTheAddressKeepsTheName(CapturedOutput output) throws Exception {
        ClientCertificate shield = ClientCertificate.generate("fake-shield");
        registered.add(AndroidTvSettings.device("shield-lan", "Living Room", "shield.lan", 6470, fingerprint(shield),
                Instant.EPOCH));

        try (FakePairingServer again = new FakePairingServer(shield)) {
            service.begin("127.0.0.1", again.port(), "SHIELD");
            assertThat(service.submit(again.awaitDisplayedCode())).isInstanceOf(CodePairingOutcome.Paired.class);

            assertThat(registered).singleElement().satisfies(device -> {
                assertThat(device).extracting(Device::id, Device::name, Device::host)
                        .as("the name still points to the address it was paired at: the device has not moved")
                        .containsExactly("shield-lan", "Living Room", "shield.lan");
                assertThat(AndroidTvSettings.of(device)).isEqualTo(new AndroidTvSettings(6470, fingerprint(shield)));
            });
            assertThat(certificates.load("shield-lan")).get()
                    .extracting(ClientCertificate::certificate)
                    .isEqualTo(again.pairedClient());
        }
        assertThat(lookedUpWhileAdopting).as("no DNS under the registry lock").isEmpty();
        assertThat(output.getAll()).as("not a move").doesNotContain("its new address");
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aDeviceRegisteredByItsAddressTakesTheHostNameItIsPairedAgainAt(CapturedOutput output) throws Exception {
        ClientCertificate shield = ClientCertificate.generate("fake-shield");
        registered.add(AndroidTvSettings.device("127-0-0-1", "Living Room", "127.0.0.1", 6470, fingerprint(shield),
                Instant.EPOCH));

        try (FakePairingServer again = new FakePairingServer(shield)) {
            service.begin("localhost", again.port(), "SHIELD");
            assertThat(service.submit(again.awaitDisplayedCode())).isInstanceOf(CodePairingOutcome.Paired.class);

            assertThat(registered).singleElement().satisfies(device -> {
                assertThat(device).extracting(Device::id, Device::name, Device::host)
                        .as("the name typed now points to the address it is registered at: it is kept")
                        .containsExactly("127-0-0-1", "Living Room", "localhost");
                assertThat(AndroidTvSettings.of(device)).isEqualTo(new AndroidTvSettings(6470, fingerprint(shield)));
            });
            assertThat(certificates.load("127-0-0-1")).get()
                    .extracting(ClientCertificate::certificate)
                    .isEqualTo(again.pairedClient());
        }
        assertThat(lookedUpWhileAdopting).as("no DNS under the registry lock").isEmpty();
        assertThat(output.getAll()).as("not a move").doesNotContain("its new address");
    }

    @Test
    void aResetDeviceRegisteredByItsAddressTakesTheHostNameItIsPairedAgainAt() throws Exception {
        registered.add(AndroidTvSettings.device("127-0-0-1", "Living Room", "127.0.0.1", 6466, "AA", Instant.EPOCH));

        service.begin("localhost", fakeDevice.port(), "Bedroom Shield");
        service.submit(fakeDevice.awaitDisplayedCode());

        assertThat(registered).singleElement()
                .extracting(Device::id, Device::name, Device::host)
                .containsExactly("127-0-0-1", "Bedroom Shield", "localhost");
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aDeviceRegisteredByAHostNameThatResolvesElsewhereMovesToTheAddress(CapturedOutput output) throws Exception {
        ClientCertificate shield = ClientCertificate.generate("fake-shield");
        registered.add(AndroidTvSettings.device("elsewhere-lan", "Living Room", "elsewhere.lan", 6466,
                fingerprint(shield), Instant.EPOCH));

        try (FakePairingServer moved = new FakePairingServer(shield)) {
            service.begin("127.0.0.1", moved.port(), "SHIELD");
            service.submit(moved.awaitDisplayedCode());
        }

        assertThat(registered).singleElement()
                .extracting(Device::id, Device::host)
                .containsExactly("elsewhere-lan", "127.0.0.1");
        assertThat(output.getAll()).contains("Living Room was paired again at 127.0.0.1, its new address; it was at "
                + "elsewhere.lan");
    }

    @Test
    void aResetDeviceRegisteredByAHostNameThatResolvesToTheAddressIsPairedAgainInPlace() throws Exception {
        registered.add(AndroidTvSettings.device("shield-lan", "Living Room", "shield.lan", 6466, "AA",
                Instant.EPOCH));

        service.begin("127.0.0.1", fakeDevice.port(), "Bedroom Shield");
        service.submit(fakeDevice.awaitDisplayedCode());

        assertThat(registered).singleElement().satisfies(device -> {
            assertThat(device).extracting(Device::id, Device::name, Device::host)
                    .containsExactly("shield-lan", "Bedroom Shield", "shield.lan");
            assertThat(AndroidTvSettings.of(device).certificateFingerprint())
                    .isEqualTo(ClientCertificate.fingerprintOf(fakeDevice.certificate()));
        });
        assertThat(certificates.load("shield-lan")).get()
                .extracting(ClientCertificate::certificate)
                .isEqualTo(fakeDevice.pairedClient());
    }

    @Test
    void anotherDevicePairedWhereAMovedOneWasGetsAnIdAndAKeyOfItsOwn() throws Exception {
        ClientCertificate movedShield = ClientCertificate.generate("fake-shield");
        ClientCertificate movedKey = TestCredentials.clientCertificate();
        certificates.save("127-0-0-1", movedKey);
        // Paired at 127.0.0.1, and since moved to 127.0.0.3: it keeps the id the first address gave it.
        Device moved = AndroidTvSettings.device("127-0-0-1", "Living Room", "127.0.0.3", 6466,
                fingerprint(movedShield), Instant.EPOCH);
        registered.add(moved);

        service.begin("127.0.0.1", fakeDevice.port(), "Bedroom Shield");
        assertThat(service.submit(fakeDevice.awaitDisplayedCode())).isInstanceOf(CodePairingOutcome.Paired.class);

        assertThat(fakeDevice.pairedClient())
                .as("the moved device's key stays its own")
                .isNotEqualTo(movedKey.certificate());
        assertThat(registered).hasSize(2).first().isEqualTo(moved);
        assertThat(registered.get(1)).extracting(Device::id, Device::name, Device::host)
                .containsExactly("127-0-0-1-2", "Bedroom Shield", "127.0.0.1");
        assertThat(certificates.load("127-0-0-1")).get()
                .extracting(ClientCertificate::certificate)
                .isEqualTo(movedKey.certificate());
        assertThat(certificates.load("127-0-0-1-2")).get()
                .extracting(ClientCertificate::certificate)
                .isEqualTo(fakeDevice.pairedClient());
    }

    @Test
    void deliberateRepairReusesAnOrphanedCredentialForTheSameHost() throws Exception {
        ClientCertificate orphaned = TestCredentials.clientCertificate();
        certificates.save("127-0-0-1", orphaned);

        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        CodePairingOutcome result = service.submit(fakeDevice.awaitDisplayedCode());

        assertThat(result).isInstanceOf(CodePairingOutcome.Paired.class);
        assertThat(fakeDevice.pairedClient()).isEqualTo(orphaned.certificate());
        assertThat(certificates.load("127-0-0-1")).get()
                .extracting(ClientCertificate::certificate)
                .isEqualTo(orphaned.certificate());
    }

    @Test
    void pairingAgainReusesTheKeyOfTheDeviceRegisteredAtTheAddress() throws Exception {
        ClientCertificate stored = TestCredentials.clientCertificate();
        certificates.save("living", stored);
        registered.add(AndroidTvSettings.device("living", "Living Room", "127.0.0.1", 6466, "AA", Instant.EPOCH));

        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        service.submit(fakeDevice.awaitDisplayedCode());

        assertThat(fakeDevice.pairedClient()).isEqualTo(stored.certificate());
        assertThat(registered).singleElement().extracting(Device::id).isEqualTo("living");
    }

    @Test
    void endsTheAttemptEvenWhenAdoptingTheDeviceFails() throws Exception {
        doThrow(new IllegalStateException("the registry is unwritable")).when(enrollment).adoptPaired(any());
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        String code = fakeDevice.awaitDisplayedCode();

        assertThatThrownBy(() -> service.submit(code)).isInstanceOf(IllegalStateException.class);

        assertThat(service.inProgress())
                .as("a failure after the code was accepted must not strand the setup page on a dead session")
                .isFalse();
    }

    @Test
    void aSubmitThatEndsAfterANewAttemptBeganLeavesTheNewAttemptInProgress() throws Exception {
        CountDownLatch adoptionStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            adoptionStarted.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return adopt(invocation.getArgument(0));
        }).when(enrollment).adoptPaired(any());
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        String code = fakeDevice.awaitDisplayedCode();
        CompletableFuture<CodePairingOutcome> first = CompletableFuture.supplyAsync(() -> service.submit(code));
        assertThat(adoptionStarted.await(5, TimeUnit.SECONDS)).isTrue();

        try (FakePairingServer secondDevice = new FakePairingServer()) {
            service.begin("127.0.0.1", secondDevice.port(), "Bedroom Shield");
            release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isInstanceOf(CodePairingOutcome.Paired.class);

            assertThat(service.inProgress())
                    .as("the first attempt ending late must not cancel the attempt that replaced it")
                    .isTrue();
            assertThat(service.submit(secondDevice.awaitDisplayedCode())).isInstanceOf(CodePairingOutcome.Paired.class);
        }
    }

    @Test
    void aCodeSubmittedTwiceAtOnceIsCheckedOnceAndBothGetItsAnswer() throws Exception {
        CountDownLatch adoptionStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            adoptionStarted.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return adopt(invocation.getArgument(0));
        }).when(enrollment).adoptPaired(any());
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        String code = fakeDevice.awaitDisplayedCode();
        CompletableFuture<CodePairingOutcome> first = CompletableFuture.supplyAsync(() -> service.submit(code));
        assertThat(adoptionStarted.await(5, TimeUnit.SECONDS)).isTrue();

        // A double click: the same form again while the first is still being checked.
        CompletableFuture<CodePairingOutcome> second = CompletableFuture.supplyAsync(() -> service.submit(code));
        await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2)).until(() -> !second.isDone());
        release.countDown();

        assertThat(first.get(5, TimeUnit.SECONDS))
                .isInstanceOfSatisfying(CodePairingOutcome.Paired.class, paired -> {
                    assertThat(paired.first()).isTrue();
                    assertThat(paired.device().name()).isEqualTo("Living Room Shield");
                });
        assertThat(second.get(5, TimeUnit.SECONDS))
                .isInstanceOfSatisfying(CodePairingOutcome.Paired.class, paired -> assertThat(paired.first())
                        .as("only one of the two answers is the pairing").isFalse());
        verify(enrollment, times(1)).adoptPaired(any());
    }

    @Test
    void aCodeSubmittedAgainAfterItsCheckFailedFailsTheSameWay() throws Exception {
        doThrow(new IllegalStateException("the registry is unwritable")).when(enrollment).adoptPaired(any());
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        String code = fakeDevice.awaitDisplayedCode();
        assertThatThrownBy(() -> service.submit(code)).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> service.submit(code))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("the registry is unwritable");
        verify(enrollment, times(1)).adoptPaired(any());
    }

    @Test
    void aCodeSubmittedAgainAfterItsAnswerGetsTheSameAnswer() throws Exception {
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        String code = fakeDevice.awaitDisplayedCode();
        assertThat(service.submit(code)).isInstanceOf(CodePairingOutcome.Paired.class);

        assertThat(service.submit(code)).isInstanceOf(CodePairingOutcome.Paired.class);
        verify(enrollment, times(1)).adoptPaired(any());
        assertThat(service.submit(otherThan(code)))
                .as("another code is not this attempt's")
                .isEqualTo(new CodePairingOutcome.Failed(
                        "No pairing is in progress; start again from the device list"));
    }

    @Test
    void anOldAttemptEndingLateLeavesTheNewAttemptsAnswer() throws Exception {
        CountDownLatch adoptionStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            adoptionStarted.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return adopt(invocation.getArgument(0));
        }).doAnswer(invocation -> adopt(invocation.getArgument(0))).when(enrollment).adoptPaired(any());
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        String oldCode = fakeDevice.awaitDisplayedCode();
        CompletableFuture<CodePairingOutcome> old = CompletableFuture.supplyAsync(() -> service.submit(oldCode));
        assertThat(adoptionStarted.await(5, TimeUnit.SECONDS)).isTrue();

        try (FakePairingServer secondDevice = new FakePairingServer()) {
            // Another tab pairs the next device while the first one's code is still being checked.
            service.begin("127.0.0.1", secondDevice.port(), "Bedroom Shield");
            String newCode = secondDevice.awaitDisplayedCode();
            assertThat(service.submit(newCode)).isInstanceOf(CodePairingOutcome.Paired.class);
            release.countDown();
            assertThat(old.get(5, TimeUnit.SECONDS)).isInstanceOf(CodePairingOutcome.Paired.class);

            assertThat(service.submit(newCode)).isInstanceOf(CodePairingOutcome.Paired.class);
        }
    }

    @Test
    void anAttemptCancelledWhileItsCodeIsCheckedLeavesNoAnswer() throws Exception {
        CountDownLatch adoptionStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            adoptionStarted.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return adopt(invocation.getArgument(0));
        }).when(enrollment).adoptPaired(any());
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        String code = fakeDevice.awaitDisplayedCode();
        CompletableFuture<CodePairingOutcome> checking = CompletableFuture.supplyAsync(() -> service.submit(code));
        assertThat(adoptionStarted.await(5, TimeUnit.SECONDS)).isTrue();

        service.cancel();
        release.countDown();
        assertThat(checking.get(5, TimeUnit.SECONDS)).isInstanceOf(CodePairingOutcome.Paired.class);

        assertThat(service.submit(code)).isInstanceOf(CodePairingOutcome.Failed.class);
    }

    @Test
    void closesThePairingSocketWhenTheHandshakeFails() throws Exception {
        try (RefusingPairingServer rudeDevice = new RefusingPairingServer()) {
            assertThatThrownBy(() -> service.begin("127.0.0.1", rudeDevice.port(), "Rude Shield"))
                    .isInstanceOf(IOException.class);

            assertThat(rudeDevice.clientHungUp(5))
                    .as("a pairing attempt that fails to start must close its TLS socket, not leak it")
                    .isTrue();
        }
    }

    @Test
    void blocksPairingBeforeCreatingACredentialWhenDataDirectoryIsUnwritable() throws Exception {
        Path blocked = dir.resolve("blocked");
        Files.writeString(blocked, "occupied");
        Path keystore = blocked.resolve("keystore.p12");
        PairingService blockedService = new PairingService(
                new CertificateStore(keystore, "shield".toCharArray()),
                enrollment,
                devices,
                new DataDirectory(blocked));

        int port = fakeDevice.port();
        assertThatThrownBy(() -> blockedService.begin("127.0.0.1", port, "Living Room Shield"))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining(blocked.toString());

        assertThat(Files.exists(keystore)).isFalse();
        assertThat(blockedService.inProgress()).isFalse();
        assertThat(fakeDevice.connections()).isZero();
    }
}
