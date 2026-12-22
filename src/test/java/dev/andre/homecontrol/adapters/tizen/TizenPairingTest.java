package dev.andre.homecontrol.adapters.tizen;

import dev.andre.homecontrol.adapters.support.PromptPairingKeys;
import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.adapters.net.FakeWebSocketServer;
import dev.andre.homecontrol.adapters.tizen.protocol.FakeTizenServer;
import dev.andre.homecontrol.adapters.tizen.protocol.TizenChannel;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.PromptPairingResult;
import dev.andre.homecontrol.device.Devices;
import dev.andre.homecontrol.device.JsonFileDeviceRegistry;
import dev.andre.homecontrol.testsupport.ForgettingDeviceSecrets;
import dev.andre.homecontrol.testsupport.InMemoryDeviceSecrets;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.invocation.InvocationOnMock;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TizenPairingTest {

    @TempDir
    Path dir;

    private final DeviceEnrollment enrollment = mock(DeviceEnrollment.class);
    private final InMemoryDeviceSecrets secrets = new InMemoryDeviceSecrets();
    /** The devices the mocked enrollment knows. */
    private final List<Device> registered = new CopyOnWriteArrayList<>();
    /** The settings of each attach, as the pairing made them. */
    private final List<Map<String, String>> attached = new CopyOnWriteArrayList<>();
    private FakeTizenServer tv;

    @BeforeEach
    void setUp() throws IOException {
        tv = new FakeTizenServer();
        when(enrollment.attach(any(), any(), any(), any(), any())).thenAnswer(this::attach);
    }

    /** As the enrollment does: the pairing makes its settings from those of the device registered at the host. */
    private Device attach(InvocationOnMock call) {
        String host = call.getArgument(0);
        String adapterId = call.getArgument(3);
        UnaryOperator<Map<String, String>> pairing = call.getArgument(4);
        Map<String, String> settings = pairing.apply(registered.stream()
                .filter(device -> device.host().equals(host))
                .findFirst()
                .map(device -> device.adapterSettings(adapterId))
                .orElse(Map.of()));
        attached.add(settings);
        return new Device("tizen-127-0-0-1", call.getArgument(1), call.getArgument(2), host,
                Map.of(adapterId, settings), Instant.now());
    }

    @AfterEach
    void tearDown() {
        tv.close();
    }

    private TizenPairing pairing(int port, int pairingTimeoutSeconds) {
        return new TizenPairing(properties(port, pairingTimeoutSeconds), enrollment, secrets);
    }

    private TizenProperties properties(int port, int pairingTimeoutSeconds) {
        return new TizenProperties(true, port, tv.httpPort(), tv.httpPort(), "Home Control",
                Duration.ofSeconds(2), Duration.ofSeconds(2),
                Duration.ofSeconds(pairingTimeoutSeconds), Duration.ofSeconds(1), Duration.ofSeconds(0));
    }

    private Map<String, String> attachedSettings() {
        verify(enrollment).attach(eq("127.0.0.1"), any(), eq(DeviceKind.TIZEN), eq("tizen"), any());
        return attached.getFirst();
    }

    @Test
    void anAllowedConnectionStoresThePairingAndToken() {
        tv.setAuthorization(FakeTizenServer.Authorization.ALLOW);

        PromptPairingResult result = pairing(tv.port(), 2).pair("127.0.0.1", null);

        assertThat(result).isInstanceOf(PromptPairingResult.Paired.class);
        verify(enrollment).attach(eq("127.0.0.1"), eq("[TV] Samsung 8 Series (55)"), eq(DeviceKind.TIZEN), eq("tizen"), any());
        Map<String, String> settings = attachedSettings();
        assertThat(settings).containsOnlyKeys("paired", "channel", "keyRef").containsEntry("paired", "true")
                .containsEntry("channel", "wss");
        assertThat(secrets.deviceSecret(TizenSettings.secretName(settings.get("keyRef")))).contains("73184052");
        assertThat(tv.queries().getLast()).doesNotContain("token=");
    }

    @Test
    void repairingTheSameTvReusesItsReference() {
        registered.add(new Device("tizen-127-0-0-1", "Samsung", DeviceKind.TIZEN, "127.0.0.1",
                Map.of("tizen", Map.of("paired", "true", "keyRef", "0123456789abcdef")), Instant.now()));
        tv.setAuthorization(FakeTizenServer.Authorization.ALLOW);

        pairing(tv.port(), 2).pair("127.0.0.1", null);

        assertThat(attachedSettings())
                .isEqualTo(Map.of("paired", "true", "channel", "wss", "keyRef", "0123456789abcdef"));
        assertThat(secrets.all()).containsOnlyKeys("device.tizen.0123456789abcdef.token");
    }

    @Test
    void theUsersNameWins() {
        pairing(tv.port(), 2).pair("127.0.0.1", "Bedroom TV");

        verify(enrollment).attach(eq("127.0.0.1"), eq("Bedroom TV"), eq(DeviceKind.TIZEN), eq("tizen"), any());
    }

    @Test
    void firmwareWithoutTokensStillPairs() {
        tv.setIssueTokens(false);

        pairing(tv.port(), 2).pair("127.0.0.1", "TV");

        verify(enrollment).attach(eq("127.0.0.1"), eq("TV"), eq(DeviceKind.TIZEN), eq("tizen"), any());
        assertThat(attached).containsExactly(Map.of("paired", "true", "channel", "wss"));
        assertThat(secrets.all()).isEmpty();
    }

    /** Sets from before 2018: their device info knows no tokens, and only ws on the REST port answers. */
    @Test
    void aSetWithoutTokenSupportPairsInClearAndIsRememberedSo() throws IOException {
        useASetWithoutTokenSupport();

        PromptPairingResult result = pairing(tv.port(), 2).pair("127.0.0.1", null);

        assertThat(result).isInstanceOf(PromptPairingResult.Paired.class);
        verify(enrollment).attach(eq("127.0.0.1"), eq("[TV] Samsung 8 Series (55)"), eq(DeviceKind.TIZEN), eq("tizen"), any());
        assertThat(attached).containsExactly(Map.of("paired", "true", "channel", "ws"));
        assertThat(secrets.all()).isEmpty();
    }

    @Test
    void aSetWithoutTokenSupportCanDeclineToo() throws IOException {
        useASetWithoutTokenSupport();
        tv.setAuthorization(FakeTizenServer.Authorization.DENY);

        assertThat(pairing(tv.port(), 2).pair("127.0.0.1", "TV")).isInstanceOf(PromptPairingResult.Declined.class);
        assertThat(attached).isEmpty();
    }

    /**
     * Another set at the address: the entry's token was the other one's, and would keep the channel on TLS. The entry
     * lets go of it; an older version may have given a second entry the same reference, and that one keeps its token.
     */
    @Test
    void aSetWithoutTokenSupportReplacesOneWithAToken() throws IOException {
        useASetWithoutTokenSupport();
        Map<String, String> withAToken = Map.of("paired", "true", "keyRef", "0123456789abcdef");
        secrets.putDeviceSecret(TizenSettings.secretName("0123456789abcdef"), FakeTizenServer.TOKEN);
        try (Devices devices = Devices.assemble(new JsonFileDeviceRegistry(dir.resolve("devices.json")), List.of(),
                new PromptPairingKeys(secrets), event -> { })) {
            Device replaced = devices.enrollment().attach("127.0.0.1", "Samsung", DeviceKind.TIZEN, "tizen",
                    _ -> withAToken);
            Device other = devices.enrollment().attach("192.0.2.7", "Bedroom", DeviceKind.TIZEN, "tizen",
                    _ -> withAToken);

            new TizenPairing(properties(tv.port(), 2), devices.enrollment(), secrets).pair("127.0.0.1", null);

            TizenSettings settings = TizenSettings.of(devices.queries().device(replaced.id()).orElseThrow(), secrets);
            assertThat(settings.channel()).isEqualTo(TizenChannel.WS);
            assertThat(settings.keyRef()).isNull();
            assertThat(TizenSettings.of(devices.queries().device(other.id()).orElseThrow(), secrets).token())
                    .isEqualTo(FakeTizenServer.TOKEN);
        }
        assertThat(tv.queries()).noneMatch(query -> query.contains("token="));
    }

    /** New firmware may bring tokens to an old set: it is paired again and stays on TLS from then on. */
    @Test
    void aSetThatLearnedTokensMovesToTls() {
        registered.add(new Device("tizen-127-0-0-1", "Samsung", DeviceKind.TIZEN, "127.0.0.1",
                Map.of("tizen", Map.of("paired", "true", "channel", "ws")), Instant.now()));

        pairing(tv.port(), 2).pair("127.0.0.1", null);

        assertThat(attachedSettings()).containsEntry("channel", "wss").containsKey("keyRef");
    }

    /** Without the TV's own word that it knows no tokens, nothing opens in clear. */
    @Test
    void aTvThatDoesNotSayHowItIsReachedIsNotTriedInClear() throws IOException {
        useASetWithoutTokenSupport();
        tv.setRestAvailable(false);

        assertThat(pairing(tv.port(), 2).pair("127.0.0.1", "TV")).isInstanceOfSatisfying(PromptPairingResult.Failed.class,
                failed -> assertThat(failed.reason()).contains("Could not reach a Samsung TV at 127.0.0.1"));
        assertThat(tv.connections()).isZero();
    }

    private void useASetWithoutTokenSupport() throws IOException {
        tv.close();
        tv = FakeTizenServer.withoutTokenSupport();
    }

    /**
     * Forget pressed on Setup as the TV's new token is stored, through the real enrollment: the token is stored with
     * the device's save, under the registry lock, so the forget takes both, and no entry is left naming a token that
     * is gone.
     */
    @Test
    void aTvForgottenAsItsNewTokenIsStoredLeavesNeitherTheTvNorTheToken() throws Exception {
        ForgettingDeviceSecrets keys = new ForgettingDeviceSecrets();
        try (Devices devices = Devices.assemble(new JsonFileDeviceRegistry(dir.resolve("devices.json")), List.of(),
                new PromptPairingKeys(keys), event -> { })) {
            Device paired = devices.enrollment().attach("127.0.0.1", "Samsung", DeviceKind.TIZEN, "tizen",
                    _ -> Map.of("paired", "true", "keyRef", "0123456789abcdef"));
            keys.putDeviceSecret(TizenSettings.secretName("0123456789abcdef"), "the token of the first pairing");
            keys.forgetOnNextStore(devices.enrollment(), paired.id());

            PromptPairingResult result = new TizenPairing(properties(tv.port(), 2), devices.enrollment(), keys)
                    .pair("127.0.0.1", null);

            assertThat(result).isInstanceOf(PromptPairingResult.Paired.class);
            assertThat(keys.forgotten()).isTrue();
            assertThat(devices.queries().devices()).isEmpty();
            assertThat(keys.all()).isEmpty();
        }
    }

    @Test
    void aDeniedConnectionIsDeclined() {
        tv.setAuthorization(FakeTizenServer.Authorization.DENY);

        assertThat(pairing(tv.port(), 2).pair("127.0.0.1", "TV")).isInstanceOfSatisfying(PromptPairingResult.Declined.class,
                declined -> assertThat(declined.reason()).contains("declined"));
        verify(enrollment, never()).attach(anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void anUnansweredPromptFails() {
        tv.setAuthorization(FakeTizenServer.Authorization.IGNORE);

        assertThat(pairing(tv.port(), 1).pair("127.0.0.1", "TV")).isInstanceOfSatisfying(PromptPairingResult.Failed.class,
                failed -> assertThat(failed.reason()).contains("within 1 second;"));
        verify(enrollment, never()).attach(anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void anUnreachableHostFails() throws IOException {
        assertThat(pairing(FakeWebSocketServer.closedPort(), 2).pair("127.0.0.1", "TV"))
                .isInstanceOfSatisfying(PromptPairingResult.Failed.class,
                        failed -> assertThat(failed.reason()).contains("Could not reach a Samsung TV at 127.0.0.1"));
    }

    @Test
    void describesItselfForTheSetupPage() {
        TizenPairing pairing = new TizenPairing(new TizenProperties(true, 8002, 8001, 8080, "Home Control",
                Duration.ofSeconds(3), Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofSeconds(5),
                Duration.ofSeconds(3)), enrollment, secrets);

        assertThat(pairing.adapterId()).isEqualTo("tizen");
        assertThat(pairing.displayName()).isEqualTo("Samsung TV");
        assertThat(pairing.instructions()).contains("Allow").contains("30 seconds");
    }
}
