package dev.andre.homecontrol.adapters.webos;

import dev.andre.homecontrol.adapters.support.PromptPairingKeys;
import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.adapters.net.FakeWebSocketServer;
import dev.andre.homecontrol.adapters.webos.protocol.FakeSsapServer;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.PromptPairingResult;
import dev.andre.homecontrol.device.Devices;
import dev.andre.homecontrol.device.JsonFileDeviceRegistry;
import dev.andre.homecontrol.discovery.ssdp.SsdpDiscovery;
import dev.andre.homecontrol.discovery.ssdp.SsdpProperties;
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

class WebOsPairingTest {

    @TempDir
    Path dir;

    private final DeviceEnrollment enrollment = mock(DeviceEnrollment.class);
    private final SsdpDiscovery ssdp = new SsdpDiscovery(new SsdpProperties(false, "127.0.0.1", 1900, 0,
            Duration.ofSeconds(60), 2));
    private final InMemoryDeviceSecrets secrets = new InMemoryDeviceSecrets();
    /** The devices the mocked enrollment knows. */
    private final List<Device> registered = new CopyOnWriteArrayList<>();
    /** The settings of each attach, as the pairing made them. */
    private final List<Map<String, String>> attached = new CopyOnWriteArrayList<>();
    private FakeSsapServer tv;

    @BeforeEach
    void setUp() throws IOException {
        tv = new FakeSsapServer(false);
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
        return new Device("webos-127-0-0-1", call.getArgument(1), call.getArgument(2), host,
                Map.of(adapterId, settings), Instant.now());
    }

    @AfterEach
    void tearDown() {
        tv.close();
    }

    private WebOsPairing pairing(int port, int pairingTimeoutSeconds) throws IOException {
        return new WebOsPairing(properties(port, pairingTimeoutSeconds), ssdp, enrollment, secrets);
    }

    private static WebOsProperties properties(int port, int pairingTimeoutSeconds) throws IOException {
        return new WebOsProperties(true, port, FakeWebSocketServer.closedPort(),
                Duration.ofSeconds(2), Duration.ofSeconds(2),
                Duration.ofSeconds(pairingTimeoutSeconds), Duration.ofSeconds(1), Duration.ofSeconds(2),
                Duration.ofSeconds(0));
    }

    private Map<String, String> attachedSettings() {
        verify(enrollment).attach(eq("127.0.0.1"), any(), eq(DeviceKind.WEBOS), eq("webos"), any());
        return attached.getFirst();
    }

    @Test
    void anAcceptedPromptStoresTheClientKeyThroughEnrollment() throws IOException {
        tv.setPrompt(FakeSsapServer.Prompt.ACCEPT);

        PromptPairingResult result = pairing(tv.port(), 2).pair("127.0.0.1", "Living Room TV");

        assertThat(result).isInstanceOf(PromptPairingResult.Paired.class);
        Map<String, String> settings = attachedSettings();
        assertThat(settings).containsOnlyKeys("keyRef");
        assertThat(secrets.deviceSecret(WebOsSettings.secretName(settings.get("keyRef")))).contains(FakeSsapServer.CLIENT_KEY);
    }

    @Test
    void repairingTheSameTvReusesItsReference() throws IOException {
        registered.add(new Device("webos-127-0-0-1", "LG", DeviceKind.WEBOS, "127.0.0.1",
                Map.of("webos", Map.of("keyRef", "0123456789abcdef")), Instant.now()));
        tv.setPrompt(FakeSsapServer.Prompt.ACCEPT);

        pairing(tv.port(), 2).pair("127.0.0.1", "Living Room TV");

        assertThat(attachedSettings()).isEqualTo(Map.of("keyRef", "0123456789abcdef"));
        assertThat(secrets.all()).containsOnlyKeys("device.webos.0123456789abcdef.client-key");
    }

    @Test
    void withoutANameItUsesTheModelName() throws IOException {
        pairing(tv.port(), 2).pair("127.0.0.1", " ");

        verify(enrollment).attach(eq("127.0.0.1"), eq("LG OLED55C9PLA"), eq(DeviceKind.WEBOS), eq("webos"), any());
    }

    /**
     * Forget pressed on Setup as the TV's new key is stored, through the real enrollment: the key is stored with the
     * device's save, under the registry lock, so the forget takes both, and no entry is left naming a key that is gone.
     */
    @Test
    void aTvForgottenAsItsNewKeyIsStoredLeavesNeitherTheTvNorTheKey() throws Exception {
        ForgettingDeviceSecrets keys = new ForgettingDeviceSecrets();
        try (Devices devices = Devices.assemble(new JsonFileDeviceRegistry(dir.resolve("devices.json")), List.of(),
                new PromptPairingKeys(keys), event -> { })) {
            Device paired = devices.enrollment().attach("127.0.0.1", "LG", DeviceKind.WEBOS, "webos",
                    _ -> Map.of("keyRef", "0123456789abcdef"));
            keys.putDeviceSecret(WebOsSettings.secretName("0123456789abcdef"), "the key of the first pairing");
            keys.forgetOnNextStore(devices.enrollment(), paired.id());
            tv.setPrompt(FakeSsapServer.Prompt.ACCEPT);

            PromptPairingResult result = new WebOsPairing(properties(tv.port(), 2), ssdp, devices.enrollment(), keys)
                    .pair("127.0.0.1", "Living Room TV");

            assertThat(result).isInstanceOf(PromptPairingResult.Paired.class);
            assertThat(keys.forgotten()).isTrue();
            assertThat(devices.queries().devices()).isEmpty();
            assertThat(keys.all()).isEmpty();
        }
    }

    @Test
    void aDeclinedPromptIsDeclined() throws IOException {
        tv.setPrompt(FakeSsapServer.Prompt.DECLINE);

        PromptPairingResult result = pairing(tv.port(), 2).pair("127.0.0.1", "LG");

        assertThat(result).isInstanceOfSatisfying(PromptPairingResult.Declined.class,
                declined -> assertThat(declined.reason()).contains("declined"));
        verify(enrollment, never()).attach(anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void anUnansweredPromptFailsAfterTheTimeout() throws IOException {
        tv.setPrompt(FakeSsapServer.Prompt.IGNORE);

        PromptPairingResult result = pairing(tv.port(), 1).pair("127.0.0.1", "LG");

        assertThat(result).isInstanceOfSatisfying(PromptPairingResult.Failed.class,
                failed -> assertThat(failed.reason()).contains("within 1 seconds"));
        verify(enrollment, never()).attach(anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void anUnreachableHostFails() throws IOException {
        PromptPairingResult result = pairing(FakeWebSocketServer.closedPort(), 2).pair("127.0.0.1", "LG");

        assertThat(result).isInstanceOfSatisfying(PromptPairingResult.Failed.class,
                failed -> assertThat(failed.reason()).contains("Could not reach an LG webOS TV at 127.0.0.1"));
    }

    @Test
    void describesItselfForTheSetupPage() throws IOException {
        WebOsPairing pairing = pairing(tv.port(), 60);

        assertThat(pairing.adapterId()).isEqualTo("webos");
        assertThat(pairing.displayName()).isEqualTo("LG webOS TV");
        assertThat(pairing.instructions()).contains("within 1 minute");
    }
}
