package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.adapters.mac.protocol.FakeMacServer;
import dev.andre.homecontrol.adapters.net.FakeWebSocketServer;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.PromptPairingResult;
import dev.andre.homecontrol.storage.StorageException;
import dev.andre.homecontrol.testsupport.Fixtures;
import dev.andre.homecontrol.testsupport.InMemoryDeviceSecrets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MacPairingTest {

    private final DeviceQueries devices = mock(DeviceQueries.class);
    private final DeviceEnrollment enrollment = mock(DeviceEnrollment.class);
    private final InMemoryDeviceSecrets secrets = new InMemoryDeviceSecrets();
    private FakeMacServer mac;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws IOException {
        mac = new FakeMacServer();
        when(enrollment.attach(any(), any(), any(), any(), any())).thenAnswer(call -> new Device("mac-127-0-0-1",
                call.getArgument(1), call.getArgument(2), call.getArgument(0),
                Map.of(call.getArgument(3), (Map<String, String>) call.getArgument(4)), Instant.now()));
    }

    @AfterEach
    void tearDown() {
        mac.close();
    }

    /** Connect 2 s, request 1 s and the given pairing timeout; the session's waits are unused here. */
    private MacPairing pairing(int port, Duration pairingTimeout) {
        return new MacPairing(new MacProperties(true, port, Duration.ofSeconds(2), Duration.ofSeconds(1),
                pairingTimeout, Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(30)),
                devices, enrollment, secrets);
    }

    private MacPairing pairing() {
        return pairing(mac.port(), Duration.ofSeconds(2));
    }

    /** The settings of every attach so far, which must all be the Mac at 127.0.0.1. */
    @SuppressWarnings("unchecked")
    private List<Map<String, String>> attachedSettings(int attaches) {
        ArgumentCaptor<Map<String, String>> settings = ArgumentCaptor.forClass(Map.class);
        verify(enrollment, times(attaches)).attach(eq("127.0.0.1"), any(), eq(DeviceKind.MAC), eq("mac"),
                settings.capture());
        return settings.getAllValues();
    }

    private void nothingWasStored() {
        verify(enrollment, never()).attach(any(), any(), any(), any(), any());
        assertThat(secrets.all()).isEmpty();
    }

    private static String paired(String name) {
        return "{\"type\":\"paired\",\"clientKey\":\"" + FakeMacServer.CLIENT_KEY + "\""
                + (name == null ? "" : ",\"name\":\"" + name + "\"") + "}";
    }

    @Test
    void anAcceptedPromptStoresTheKeyAndPinThroughEnrollment() {
        PromptPairingResult result = pairing().pair("127.0.0.1", "Living Room Mac");

        assertThat(result).isInstanceOfSatisfying(PromptPairingResult.Paired.class,
                paired -> assertThat(paired.device().name()).isEqualTo("Living Room Mac"));
        verify(enrollment).attach(eq("127.0.0.1"), eq("Living Room Mac"), eq(DeviceKind.MAC), eq("mac"), anyMap());
        Map<String, String> settings = attachedSettings(1).getFirst();
        assertThat(settings).containsOnlyKeys("keyRef", "certificateFingerprint")
                .containsEntry("certificateFingerprint", mac.fingerprint());
        assertThat(secrets.deviceSecret(MacSettings.secretName(settings.get("keyRef"))))
                .contains(FakeMacServer.CLIENT_KEY);
    }

    @Test
    void withoutANameItUsesTheMacsName() {
        pairing().pair("127.0.0.1", null);

        verify(enrollment).attach(eq("127.0.0.1"), eq("Mac Media Center"), eq(DeviceKind.MAC), eq("mac"), anyMap());
    }

    /** paired.json names the Mac "Mac Media Center", the same as the fallback: here the Mac's own name differs. */
    @Test
    void aBlankNameUsesTheNameTheMacSent() {
        mac.pairWith(paired("Den Mac"));

        pairing().pair("127.0.0.1", "  ");

        verify(enrollment).attach(eq("127.0.0.1"), eq("Den Mac"), eq(DeviceKind.MAC), eq("mac"), anyMap());
    }

    @Test
    void aMacThatSentNoNameIsCalledMacMediaCenter() {
        mac.pairWith(paired(null));

        pairing().pair("127.0.0.1", "");

        verify(enrollment).attach(eq("127.0.0.1"), eq("Mac Media Center"), eq(DeviceKind.MAC), eq("mac"), anyMap());
    }

    @Test
    void repairingTheSameMacReusesItsReferenceAndReplacesThePin() throws IOException {
        PromptPairingResult first = pairing().pair("127.0.0.1", "Living Room Mac");
        assertThat(first).isInstanceOf(PromptPairingResult.Paired.class);
        when(devices.devices()).thenReturn(List.of(((PromptPairingResult.Paired) first).device()));

        // The Mac was reinstalled: same address, a new certificate.
        try (FakeMacServer reinstalled = new FakeMacServer("other.invalid")) {
            PromptPairingResult second = pairing(reinstalled.port(), Duration.ofSeconds(2))
                    .pair("127.0.0.1", "Living Room Mac");

            assertThat(second).isInstanceOf(PromptPairingResult.Paired.class);
            List<Map<String, String>> settings = attachedSettings(2);
            String keyRef = settings.getFirst().get("keyRef");
            assertThat(reinstalled.fingerprint()).isNotEqualTo(mac.fingerprint());
            assertThat(settings.get(1))
                    .isEqualTo(Map.of("keyRef", keyRef, "certificateFingerprint", reinstalled.fingerprint()));
            assertThat(secrets.all()).containsOnlyKeys(MacSettings.secretName(keyRef));
        }
    }

    @Test
    void aDeclinedPromptIsDeclined() {
        mac.setPrompt(FakeMacServer.Prompt.DECLINE);

        PromptPairingResult result = pairing().pair("127.0.0.1", "Living Room Mac");

        assertThat(result).isEqualTo(new PromptPairingResult.Declined("The Mac declined the pairing request"));
        nothingWasStored();
    }

    @Test
    void anUnansweredPromptFailsAfterTheTimeout() {
        mac.setPrompt(FakeMacServer.Prompt.IGNORE);

        PromptPairingResult result = pairing(mac.port(), Duration.ofSeconds(1)).pair("127.0.0.1", "Living Room Mac");

        assertThat(result).isEqualTo(
                new PromptPairingResult.Failed("Nobody pressed OK on the Mac within 1 second; try again"));
        nothingWasStored();
    }

    /** The Mac's prompt may close before Home Control stops waiting: its timeout is then not the one to quote. */
    @Test
    void aPromptTheMacClosedFailsWithoutQuotingATimeout() {
        mac.setPrompt(FakeMacServer.Prompt.TIME_OUT);

        PromptPairingResult result = pairing(mac.port(), Duration.ofSeconds(10)).pair("127.0.0.1", "Living Room Mac");

        assertThat(result).isEqualTo(new PromptPairingResult.Failed("Nobody pressed OK on the Mac in time; try again"));
        nothingWasStored();
    }

    @Test
    void aBusyMacExplainsWhatToDo() throws Exception {
        mac.holdPromptOpen(true);
        mac.setPrompt(FakeMacServer.Prompt.DECLINE);
        MacPairing pairing = pairing(mac.port(), Duration.ofSeconds(10));
        CompletableFuture<PromptPairingResult> first =
                CompletableFuture.supplyAsync(() -> pairing.pair("127.0.0.1", "Living Room Mac"));
        PromptPairingResult second;
        try {
            await().atMost(Duration.ofSeconds(5)).until(() -> mac.hellos() == 1);

            second = pairing.pair("127.0.0.1", "Kitchen Mac");
        } finally {
            mac.holdPromptOpen(false);
        }

        assertThat(second).isEqualTo(new PromptPairingResult.Failed(
                "The Mac is already showing a pairing request; answer it on the TV and try again"));
        assertThat(first.get(5, TimeUnit.SECONDS)).isInstanceOf(PromptPairingResult.Declined.class);
        nothingWasStored();
    }

    @Test
    void anUnreachableHostFails() throws IOException {
        PromptPairingResult result = pairing(FakeWebSocketServer.closedPort(), Duration.ofSeconds(2))
                .pair("127.0.0.1", "Living Room Mac");

        assertThat(result).isInstanceOfSatisfying(PromptPairingResult.Failed.class,
                failed -> assertThat(failed.reason()).startsWith("Could not reach a Mac Media Center at 127.0.0.1"));
        nothingWasStored();
    }

    /** No pairPrompt within the request timeout: the prompt never showed, so nobody failed to press OK. */
    @Test
    void aMacThatNeverShowsThePromptIsNotReached() {
        mac.ignoreHellos(true);

        PromptPairingResult result = pairing().pair("127.0.0.1", "Living Room Mac");

        assertThat(result).isEqualTo(new PromptPairingResult.Failed("Could not reach a Mac Media Center at 127.0.0.1:"
                + " The Mac did not answer the pairing request within 1 second"));
        nothingWasStored();
    }

    /**
     * A failure Home Control did not foresee, here a client it cannot build (Spring's validation refuses a zero
     * connect timeout before it gets this far), is logged and fails with a retry hint instead of escaping.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void anUnexpectedFailureIsAFailureNotAnException(CapturedOutput output) {
        MacPairing pairing = new MacPairing(new MacProperties(true, mac.port(), Duration.ZERO, Duration.ofSeconds(1),
                Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(30)),
                devices, enrollment, secrets);

        PromptPairingResult result = pairing.pair("127.0.0.1", "Living Room Mac");

        assertThat(result).isEqualTo(
                new PromptPairingResult.Failed("Could not pair with the Mac at 127.0.0.1; try again"));
        assertThat(output.getAll()).contains("Pairing with the Mac at 127.0.0.1 failed unexpectedly");
        assertThat(mac.hellos()).isZero();
        nothingWasStored();
    }

    /** A paired message without a key is the Mac breaking the protocol: nothing is stored. */
    @Test
    void aPairingWithoutAKeyIsRefused() {
        mac.pairWith("{\"type\":\"paired\",\"name\":\"Mac Media Center\"}");

        PromptPairingResult result = pairing().pair("127.0.0.1", "Living Room Mac");

        assertThat(result).isEqualTo(
                new PromptPairingResult.Failed("The Mac refused the pairing: The Mac sent no client key; try again"));
        nothingWasStored();
    }

    /** The Mac could not save the new pairing: no key was kept on the Mac, so none is stored here either. */
    @Test
    void aPairingTheMacCouldNotSaveSaysSo() throws IOException {
        mac.pairWith(Fixtures.read("mac/v1/rejected-failed.json"));

        PromptPairingResult result = pairing().pair("127.0.0.1", "Living Room Mac");

        assertThat(result).isEqualTo(new PromptPairingResult.Failed(
                "The Mac refused the pairing: The Mac could not save the pairing; try again"));
        nothingWasStored();
    }

    /** The key of a first pairing whose device could not be saved is removed again: no entry names it. */
    @Test
    void aStorageFailureIsAFailureNotAnException() {
        doThrow(new StorageException("Could not write devices.json"))
                .when(enrollment).attach(any(), any(), any(), any(), any());

        PromptPairingResult result = pairing().pair("127.0.0.1", "Living Room Mac");

        assertThat(result).isEqualTo(
                new PromptPairingResult.Failed("Could not save the pairing: Could not write devices.json"));
        assertThat(secrets.all()).isEmpty();
    }

    /** The key is in hand when saving fails: the log says what failed, and neither it nor the result repeats the key. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aFailedSaveIsLoggedWithoutTheKey(CapturedOutput output) {
        doThrow(new StorageException("Could not write devices.json"))
                .when(enrollment).attach(any(), any(), any(), any(), any());

        PromptPairingResult result = pairing().pair("127.0.0.1", "Living Room Mac");

        assertThat(result).isInstanceOfSatisfying(PromptPairingResult.Failed.class,
                failed -> assertThat(failed.reason()).doesNotContain(FakeMacServer.CLIENT_KEY));
        assertThat(output.getAll()).contains("Could not save the pairing with the Mac at 127.0.0.1")
                .contains("Could not write devices.json")
                .doesNotContain(FakeMacServer.CLIENT_KEY);
    }

    /** A re-pair whose save fails keeps the new key under the reference the entry already names. */
    @Test
    void aFailedSaveOfARePairKeepsTheKeyItsEntryNames() {
        Device paired = new Device("mac-127-0-0-1", "Living Room Mac", DeviceKind.MAC, "127.0.0.1",
                Map.of("mac", Map.of(MacSettings.KEY_REF, "kept", MacSettings.FINGERPRINT, mac.fingerprint())),
                Instant.now());
        when(devices.devices()).thenReturn(List.of(paired));
        doThrow(new StorageException("Could not write devices.json"))
                .when(enrollment).attach(any(), any(), any(), any(), any());

        pairing().pair("127.0.0.1", "Living Room Mac");

        assertThat(secrets.all()).containsOnlyKeys(MacSettings.secretName("kept"))
                .containsValue(FakeMacServer.CLIENT_KEY);
    }

    /** Pairing is over once the key is in hand: its connection is closed before the Mac is enrolled. */
    @Test
    void thePairingConnectionIsClosedBeforeTheMacIsEnrolled() {
        List<Integer> openWhenEnrolled = new CopyOnWriteArrayList<>();
        doAnswer(call -> {
            await().atMost(Duration.ofSeconds(5)).until(() -> mac.openConnections() == 0);
            openWhenEnrolled.add(mac.openConnections());
            return new Device("mac-127-0-0-1", call.getArgument(1), call.getArgument(2), call.getArgument(0),
                    Map.of("mac", Map.of()), Instant.now());
        }).when(enrollment).attach(any(), any(), any(), any(), any());

        PromptPairingResult result = pairing().pair("127.0.0.1", "Living Room Mac");

        assertThat(result).isInstanceOf(PromptPairingResult.Paired.class);
        assertThat(openWhenEnrolled).containsExactly(0);
    }

    @Test
    void describesItselfForTheSetupPage() {
        MacPairing pairing = pairing(mac.port(), Duration.ofSeconds(60));

        assertThat(pairing.adapterId()).isEqualTo("mac");
        assertThat(pairing.displayName()).isEqualTo("Mac Media Center");
        assertThat(pairing.instructions())
                .isEqualTo("The Mac asks whether to allow Home Control. Press OK on its remote within 1 minute.");
    }
}
