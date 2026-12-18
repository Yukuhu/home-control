package dev.andre.homecontrol.adapters.androidtv;

import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.CodePairingOutcome;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.adapters.androidtv.protocol.ClientCertificate;
import dev.andre.homecontrol.adapters.androidtv.protocol.FakePairingServer;
import dev.andre.homecontrol.adapters.androidtv.protocol.RefusingPairingServer;
import dev.andre.homecontrol.storage.DataDirectory;
import dev.andre.homecontrol.storage.StorageException;
import dev.andre.homecontrol.testsupport.TestCredentials;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class PairingServiceTest {

    @TempDir
    Path dir;

    private FakePairingServer fakeDevice;
    private PairingService service;
    private DeviceEnrollment enrollment;
    private CertificateStore certificates;

    @BeforeEach
    void setUp() throws Exception {
        fakeDevice = new FakePairingServer();
        enrollment = mock(DeviceEnrollment.class);
        certificates = new CertificateStore(dir.resolve(DataDirectory.KEYSTORE), "shield".toCharArray());
        service = new PairingService(certificates, enrollment, new DataDirectory(dir));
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

        assertThat(result).isInstanceOf(CodePairingOutcome.Paired.class);
        verify(enrollment).adopt(org.mockito.ArgumentMatchers.argThat(device ->
                device.name().equals("Living Room Shield")
                        && device.host().equals("127.0.0.1")
                        && AndroidTvSettings.of(device).port() == 6466
                        && AndroidTvSettings.of(device).certificateFingerprint() != null));
        assertThat(certificates.load("127-0-0-1")).isPresent();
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
        int wrongCheckByte = (Integer.parseInt(displayed.substring(0, 2), 16) + 1) & 0xFF;

        assertThat(service.submit("%02X".formatted(wrongCheckByte) + displayed.substring(2)))
                .isInstanceOf(CodePairingOutcome.WrongCode.class);

        assertThat(dir.resolve(DataDirectory.KEYSTORE)).doesNotExist();
    }

    @Test
    void reportsAWrongCodeAndEndsTheSession() throws Exception {
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        String displayed = fakeDevice.awaitDisplayedCode();
        int wrongCheckByte = (Integer.parseInt(displayed.substring(0, 2), 16) + 1) & 0xFF;

        CodePairingOutcome result = service.submit("%02X".formatted(wrongCheckByte) + displayed.substring(2));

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
    void derivesTheDeviceIdFromTheHostSoRenamingDoesNotDuplicateTheEntry() throws Exception {
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        service.submit(fakeDevice.awaitDisplayedCode());

        try (FakePairingServer rePairedDevice = new FakePairingServer()) {
            // Same host, a different display name, a different in-process fake server —
            // the id must come out identical because it is derived from the host alone.
            service.begin("127.0.0.1", rePairedDevice.port(), "Bedroom Shield");
            service.submit(rePairedDevice.awaitDisplayedCode());
        }

        org.mockito.ArgumentCaptor<Device> captor = org.mockito.ArgumentCaptor.forClass(Device.class);
        verify(enrollment, times(2)).adopt(captor.capture());
        List<Device> adopted = captor.getAllValues();

        assertThat(adopted.get(1).id())
                .as("re-pairing the same host under a new name must replace the existing entry, not duplicate it")
                .isEqualTo(adopted.get(0).id());
        assertThat(adopted.get(1).name()).isEqualTo("Bedroom Shield");
    }

    @Test
    void deliberateRepairReusesAnOrphanedCredentialForTheSameHost() throws Exception {
        ClientCertificate orphaned = TestCredentials.clientCertificate();
        certificates.save("127-0-0-1", orphaned);

        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        CodePairingOutcome result = service.submit(fakeDevice.awaitDisplayedCode());

        assertThat(result).isInstanceOf(CodePairingOutcome.Paired.class);
        assertThat(certificates.load("127-0-0-1")).get()
                .extracting(ClientCertificate::certificate)
                .isEqualTo(orphaned.certificate());
    }

    @Test
    void endsTheAttemptEvenWhenAdoptingTheDeviceFails() throws Exception {
        doThrow(new IllegalStateException("the registry is unwritable")).when(enrollment).adopt(any());
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        String code = fakeDevice.awaitDisplayedCode();

        assertThatThrownBy(() -> service.submit(code)).isInstanceOf(IllegalStateException.class);

        assertThat(service.inProgress())
                .as("a failure after the code was accepted must not strand the setup page on a dead session")
                .isFalse();
    }

    @Test
    void aSubmitThatEndsAfterANewAttemptBeganLeavesTheNewAttemptInProgress() throws Exception {
        CountDownLatch adopting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(_ -> {
            adopting.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(enrollment).adopt(any());
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        String code = fakeDevice.awaitDisplayedCode();
        CompletableFuture<CodePairingOutcome> first = CompletableFuture.supplyAsync(() -> service.submit(code));
        assertThat(adopting.await(5, TimeUnit.SECONDS)).isTrue();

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
        CountDownLatch adopting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(_ -> {
            adopting.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(enrollment).adopt(any());
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        String code = fakeDevice.awaitDisplayedCode();
        CompletableFuture<CodePairingOutcome> first = CompletableFuture.supplyAsync(() -> service.submit(code));
        assertThat(adopting.await(5, TimeUnit.SECONDS)).isTrue();

        // A double click: the same form again while the first is still being checked.
        CompletableFuture<CodePairingOutcome> second = CompletableFuture.supplyAsync(() -> service.submit(code));
        await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2)).until(() -> !second.isDone());
        release.countDown();

        assertThat(first.get(5, TimeUnit.SECONDS)).isInstanceOf(CodePairingOutcome.Paired.class);
        assertThat(second.get(5, TimeUnit.SECONDS)).isInstanceOf(CodePairingOutcome.Paired.class);
        verify(enrollment, times(1)).adopt(any());
    }

    @Test
    void aCodeSubmittedAgainAfterItsCheckFailedFailsTheSameWay() throws Exception {
        doThrow(new IllegalStateException("the registry is unwritable")).when(enrollment).adopt(any());
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        String code = fakeDevice.awaitDisplayedCode();
        assertThatThrownBy(() -> service.submit(code)).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> service.submit(code))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("the registry is unwritable");
        verify(enrollment, times(1)).adopt(any());
    }

    @Test
    void aCodeSubmittedAgainAfterItsAnswerGetsTheSameAnswer() throws Exception {
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        String code = fakeDevice.awaitDisplayedCode();
        assertThat(service.submit(code)).isInstanceOf(CodePairingOutcome.Paired.class);

        assertThat(service.submit(code)).isInstanceOf(CodePairingOutcome.Paired.class);
        verify(enrollment, times(1)).adopt(any());
        assertThat(service.submit("A1B2C3"))
                .as("another code is not this attempt's")
                .isEqualTo(new CodePairingOutcome.Failed(
                        "No pairing is in progress; start again from the device list"));
    }

    @Test
    void anOldAttemptEndingLateLeavesTheNewAttemptsAnswer() throws Exception {
        CountDownLatch adopting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(_ -> {
            adopting.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return null;
        }).doNothing().when(enrollment).adopt(any());
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        String oldCode = fakeDevice.awaitDisplayedCode();
        CompletableFuture<CodePairingOutcome> old = CompletableFuture.supplyAsync(() -> service.submit(oldCode));
        assertThat(adopting.await(5, TimeUnit.SECONDS)).isTrue();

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
        CountDownLatch adopting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(_ -> {
            adopting.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(enrollment).adopt(any());
        service.begin("127.0.0.1", fakeDevice.port(), "Living Room Shield");
        String code = fakeDevice.awaitDisplayedCode();
        CompletableFuture<CodePairingOutcome> checking = CompletableFuture.supplyAsync(() -> service.submit(code));
        assertThat(adopting.await(5, TimeUnit.SECONDS)).isTrue();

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
