package dev.andre.homecontrol.adapters.mac;

import ch.qos.logback.classic.Level;
import dev.andre.homecontrol.adapters.mac.protocol.FakeMacServer;
import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.KeyPress;
import dev.andre.homecontrol.core.NowPlaying;
import dev.andre.homecontrol.core.PlaybackState;
import dev.andre.homecontrol.core.RemoteKey;
import dev.andre.homecontrol.core.UnsupportedActionException;
import dev.andre.homecontrol.device.JsonFileDeviceRegistry;
import dev.andre.homecontrol.testsupport.Fixtures;
import dev.andre.homecontrol.testsupport.InMemoryDeviceSecrets;
import dev.andre.homecontrol.testsupport.RecordingStateListener;
import dev.andre.homecontrol.testsupport.UnreachableLines;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

class MacSessionTest {

    private static final String KEY_REF = "0123456789abcdef";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Backoff 50–100 ms, a liveness ping every 30 s: off for most tests. */
    private static final MacTimings TIMINGS = new MacTimings(Duration.ofMillis(50), Duration.ofMillis(100),
            Duration.ofSeconds(30));
    /**
     * As TIMINGS, but a liveness ping every 200 ms, for the ping test and the tests that must notice a drop: the fake
     * drops with a FIN only, and the JDK WebSocket can lose an end of stream that arrives while it hands a frame to
     * the listener. Then only the ping notices the dead connection, as it would with a real Mac.
     */
    private static final MacTimings LIVENESS = new MacTimings(Duration.ofMillis(50), Duration.ofMillis(100),
            Duration.ofMillis(200));

    @TempDir
    Path dir;

    private FakeMacServer mac;
    private DeviceRegistry registry;
    private MacSession session;
    private final RecordingStateListener states = new RecordingStateListener();
    private final InMemoryDeviceSecrets secrets = new InMemoryDeviceSecrets();

    @BeforeEach
    void startMac() throws IOException {
        mac = new FakeMacServer();
        registry = new JsonFileDeviceRegistry(dir.resolve("devices.json"));
    }

    @AfterEach
    void closeEverything() {
        if (session != null) {
            session.close();
        }
        mac.close();
    }

    private MacSession session(Map<String, String> settings, MacTimings timings) {
        return session(settings, timings, states);
    }

    /** {@code clientKey} in {@code settings} is stored as a device secret named by keyRef, as pairing leaves it. */
    private MacSession session(Map<String, String> settings, MacTimings timings, Consumer<DeviceState> listener) {
        Device device = new Device("mac", "Living Room Mac", DeviceKind.MAC, "127.0.0.1",
                Map.of("mac", stored(settings)), Instant.now());
        registry.save(device);
        // Connect 2 s, request 1 s, pairing 2 s; reconnect 1-2 s and liveness 30 s are unused: the timings decide.
        MacProperties properties = new MacProperties(true, mac.port(), Duration.ofSeconds(2), Duration.ofSeconds(1),
                Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(30));
        session = new MacSession(device, properties, timings, "0.42.0", registry, secrets, listener, () -> { });
        return session;
    }

    private Map<String, String> paired() {
        return Map.of("clientKey", FakeMacServer.CLIENT_KEY, "certificateFingerprint", mac.fingerprint());
    }

    private void started() {
        session(paired(), TIMINGS).start();
    }

    private void startedWithLivenessCheck() {
        session(paired(), LIVENESS).start();
    }

    private void connected() {
        awaitStatus(DeviceStatus.CONNECTED);
    }

    private void awaitStatus(DeviceStatus status) {
        await().atMost(Duration.ofSeconds(5)).until(() -> session.state().status() == status);
    }

    private Map<String, String> stored(Map<String, String> settings) {
        Map<String, String> stored = new LinkedHashMap<>(settings);
        String key = stored.remove("clientKey");
        if (key != null) {
            secrets.putDeviceSecret(MacSettings.secretName(KEY_REF), key);
            stored.put(MacSettings.KEY_REF, KEY_REF);
        }
        return stored;
    }

    private static JsonNode fixture(String name) throws IOException {
        return JSON.readTree(Fixtures.read("mac/v1/" + name));
    }

    @Test
    void connectsWithTheStoredKeyAndPin() {
        started();

        connected();

        assertThat(mac.hellos()).isEqualTo(1);
        assertThat(states.all().stream().map(DeviceState::status).toList())
                .startsWith(DeviceStatus.CONNECTING);
        // Power comes only from the Mac's state messages; its first one says off.
        assertThat(states.all()).filteredOn(state -> state.status() == DeviceStatus.CONNECTED)
                .isNotEmpty()
                .noneMatch(DeviceState::powerOn);
    }

    @Test
    void mirrorsCurrentAppPowerAndNowPlaying() {
        started();
        connected();

        mac.pushState("state-full.json");

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            DeviceState state = session.state();
            assertThat(state.currentApp()).isEqualTo("youtube");
            assertThat(state.powerOn()).isTrue();
            assertThat(state.nowPlaying())
                    .isEqualTo(new NowPlaying("Big Buck Bunny", PlaybackState.PLAYING, 12.5, 596.0));
        });
    }

    @Test
    void anUnknownMessageFromANewerMacIsIgnored() throws IOException {
        started();
        connected();

        mac.pushRaw(Fixtures.read("mac/v1/unknown-type.json"));
        mac.pushState("state-newer-mac.json");

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            DeviceState state = session.state();
            assertThat(state.status()).isEqualTo(DeviceStatus.CONNECTED);
            assertThat(state.currentApp()).isEqualTo("netflix");
            assertThat(state.nowPlaying()).isNotNull();
            assertThat(state.nowPlaying().state()).isEqualTo(PlaybackState.IDLE);
        });
        assertThat(mac.connections()).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"playing,PLAYING", "paused,PAUSED", "buffering,BUFFERING", "scrubbing,IDLE", ",IDLE"})
    void readsThePlaybackStateAndCallsAnyOtherIdle(String wire, PlaybackState expected) {
        assertThat(MacSession.playbackState(wire)).isEqualTo(expected);
    }

    @Test
    void aKeyPressIsSentWithItsWireNameAndPress() throws Exception {
        started();
        connected();

        session.execute(new Action.PressKey(RemoteKey.DPAD_UP));
        session.execute(new Action.PressKey(RemoteKey.HOME, KeyPress.START_LONG));

        assertThat(mac.nextCommand()).isEqualTo(fixture("key.json"));
        JsonNode hold = mac.nextCommand();
        assertThat(hold.path("type").asString()).isEqualTo("key");
        assertThat(hold.path("key").asString()).isEqualTo("HOME");
        assertThat(hold.path("press").asString()).isEqualTo("startLong");
    }

    @Test
    void anAppLinkIsSentAsItIs() throws Exception {
        started();
        connected();

        session.execute(new Action.OpenAppLink(URI.create("https://www.youtube.com/watch?v=aqz-KE-bpKQ")));

        assertThat(mac.nextCommand()).isEqualTo(fixture("open-link.json"));
    }

    /**
     * A command whose thread was interrupted before it went out, as Jellyfin's start interrupts one it gave up, sends
     * nothing and fails as unreachable, and the connection stays up for the next one.
     */
    @Test
    void aCommandInterruptedBeforeItGoesOutSendsNothingAndKeepsTheConnection() throws Exception {
        started();
        connected();
        var link = new Action.OpenAppLink(URI.create("mmc:jellyfin"));

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> session.execute(link)).isInstanceOf(DeviceOfflineException.class)
                    .hasMessage("Living Room Mac could not be reached to open a link");
        } finally {
            Thread.interrupted();
        }
        session.execute(new Action.PressKey(RemoteKey.DPAD_UP));

        assertThat(mac.nextCommand()).isEqualTo(fixture("key.json"));
        assertThat(session.state().status()).isEqualTo(DeviceStatus.CONNECTED);
    }

    @Test
    void otherActionsAreUnsupported() {
        started();
        connected();
        var volume = new Action.SetVolume(10);

        assertThatThrownBy(() -> session.execute(volume))
                .isInstanceOf(UnsupportedActionException.class)
                .hasMessage("Living Room Mac cannot change the volume");
    }

    @Test
    void keysWhileDisconnectedFailNowAndAreNotReplayed() throws Exception {
        mac.refuseConnections(true);
        started();

        var home = new Action.PressKey(RemoteKey.HOME);
        assertThatThrownBy(() -> session.execute(home))
                .isInstanceOf(DeviceOfflineException.class)
                .hasMessage("Living Room Mac is not connected");
        mac.refuseConnections(false);
        connected();

        assertThat(mac.nextCommand()).isNull();
    }

    /**
     * Left alone, the session notices the drop before a link sent "at once" reaches the connection, so this holds the
     * session's loop in its CONNECTED report: it cannot take the dropped connection away, and the link goes out on
     * that connection until a send fails. Released, the loop lets the connection go; reconnects are never welcomed,
     * so the second try finds the Mac disconnected.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aFailedLinkNeverRepeatsTheLink(CapturedOutput output) {
        CountDownLatch release = new CountDownLatch(1);
        session(paired(), TIMINGS, state -> {
            states.accept(state);
            if (state.status() == DeviceStatus.CONNECTED) {
                holdUntil(release);
            }
        }).start();
        var link = new Action.OpenAppLink(URI.create("https://x.invalid/?ApiKey=s3cret"));
        Throwable whenTheSendFails;
        try {
            connected();
            mac.ignoreHellos(true);

            mac.dropConnections();
            whenTheSendFails = await().atMost(Duration.ofSeconds(10))
                    .until(() -> catchThrowable(() -> session.execute(link)), Objects::nonNull);
        } finally {
            release.countDown();
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> session.state().status() != DeviceStatus.CONNECTED);
        Throwable whileDisconnected = catchThrowable(() -> session.execute(link));

        assertThat(whenTheSendFails).isInstanceOf(DeviceOfflineException.class)
                .hasMessage("Living Room Mac could not be reached to open a link")
                .hasMessageNotContainingAny("s3cret", "x.invalid");
        assertThat(whileDisconnected).isInstanceOf(DeviceOfflineException.class)
                .hasMessage("Living Room Mac is not connected")
                .hasMessageNotContainingAny("s3cret", "x.invalid");
        assertThat(output.getAll()).doesNotContain("s3cret").doesNotContain("x.invalid");
    }

    /** Runs in the state listener; the test releases it in a finally, so it never outlives the test. */
    private static void holdUntil(CountDownLatch release) {
        try {
            release.await();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void aForgottenPairingIsUnpairedAndStopsReconnecting() {
        startedWithLivenessCheck();
        connected();

        mac.forgetPairings();
        mac.dropConnections();

        awaitStatus(DeviceStatus.UNPAIRED);
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(2)).until(() -> mac.hellos() == 2);
    }

    /**
     * The session holds the client key, and its failures reach the log and the caller: none repeats the key. The
     * Mac's refusal is its own text, so it is logged on one line.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void failuresNeverRepeatTheClientKey(CapturedOutput output) {
        mac.welcomeWith("{\"type\":\"rejected\",\"reasonCode\":\"odd\",\"reason\":\"No.\\nWARN forged line\"}");
        startedWithLivenessCheck();
        connected();
        mac.forgetPairings();
        mac.dropConnections();
        awaitStatus(DeviceStatus.UNPAIRED);

        var home = new Action.PressKey(RemoteKey.HOME);
        assertThatThrownBy(() -> session.execute(home)).hasMessageNotContaining(FakeMacServer.CLIENT_KEY);
        assertThat(output.getAll()).doesNotContain(FakeMacServer.CLIENT_KEY);
        assertThat(output.getAll().lines().filter(line -> line.contains(
                "Living Room Mac answered but refused the connection: No. WARN forged line; still retrying")))
                .hasSize(1);
        assertThat(pairAgainWarnings(output)).isEqualTo(1);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aNewIdentityOnTheMacIsUnpairedAndStopsReconnecting(CapturedOutput output) throws IOException {
        String otherPin;
        // Another common name is another certificate: TestTls keeps one key per name.
        try (FakeMacServer other = new FakeMacServer("other.invalid")) {
            otherPin = other.fingerprint();
        }
        session(Map.of("clientKey", FakeMacServer.CLIENT_KEY, "certificateFingerprint", otherPin), TIMINGS).start();

        awaitStatus(DeviceStatus.UNPAIRED);

        // A refused certificate never completes a handshake, so the fake counts no connection either way: one attempt,
        // one warning and no more show that the session stopped.
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(2))
                .until(() -> attempts() == 1 && pairAgainWarnings(output) == 1 && mac.connections() == 0);
        var home = new Action.PressKey(RemoteKey.HOME);
        assertThatThrownBy(() -> session.execute(home))
                .isInstanceOf(DeviceOfflineException.class)
                .hasMessage("Living Room Mac must be paired again before it can be controlled");
    }

    /** Without a usable pairing each try publishes the same UNPAIRED state, so only the warning counts the tries. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aMalformedPinIsUnpaired(CapturedOutput output) {
        session(Map.of("clientKey", FakeMacServer.CLIENT_KEY, "certificateFingerprint", "abc"), TIMINGS).start();

        awaitStatus(DeviceStatus.UNPAIRED);

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(2))
                .until(() -> pairAgainWarnings(output) == 1 && mac.connections() == 0);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void withoutAKeyOrPinItNeverConnects(CapturedOutput output) {
        session(Map.of(), TIMINGS).start();

        awaitStatus(DeviceStatus.UNPAIRED);

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(2))
                .until(() -> pairAgainWarnings(output) == 1 && mac.connections() == 0);
    }

    /** Connection attempts so far: each one publishes CONNECTING. */
    private long attempts() {
        return states.all().stream().filter(state -> state.status() == DeviceStatus.CONNECTING).count();
    }

    private static long pairAgainWarnings(CapturedOutput output) {
        return output.getAll().lines().filter(line -> line.contains("pair it again on the setup page")).count();
    }

    @Test
    void reconnectsAfterTheMacDropsTheConnection() {
        startedWithLivenessCheck();
        connected();
        mac.pushState("state-full.json");
        await().atMost(Duration.ofSeconds(5)).until(() -> "youtube".equals(session.state().currentApp()));
        int initialConnections = mac.connections();

        mac.dropConnections();

        DeviceState disconnected = states.awaitStatus(DeviceStatus.DISCONNECTED, Duration.ofSeconds(5));
        assertThat(disconnected.currentApp()).isNull();
        assertThat(disconnected.nowPlaying()).isNull();
        assertThat(disconnected.powerOn()).isFalse();
        connected();
        assertThat(mac.connections()).isGreaterThan(initialConnections);
    }

    /** The log answers "why is it disconnected" once at INFO; the retries that follow are there only at DEBUG. */
    @Test
    void aMacThatGoesAwaySaysWhyOnceAndItsRetriesOnlyAtDebug() {
        try (var lines = new UnreachableLines(MacSession.class, "mac")) {
            startedWithLivenessCheck();
            connected();

            mac.close();
            lines.awaitTwoRetries();

            assertThat(lines.at(Level.INFO)).singleElement().asString()
                    .startsWith("Cannot reach Living Room Mac (mac) since it was connected: ");
        }
    }

    @Test
    void aMacThatNeverAnswersHelloIsRetried() {
        mac.ignoreHellos(true);
        started();

        await().atMost(Duration.ofSeconds(5)).until(() -> mac.connections() > 1);

        assertThat(states.all()).extracting(DeviceState::status)
                .doesNotContain(DeviceStatus.UNPAIRED, DeviceStatus.CONNECTED);
    }

    /**
     * A Mac that answers but refuses (here: it does not offer control.v1) is retried like an unreachable one, but says
     * why once per failure streak, so it is not retried silently. The fake answers only the next hello so, and the
     * listener asks it again as each attempt starts: CONNECTING is published on the loop before the hello is sent.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aMacThatAnswersButRefusesIsRetriedWithOneWarning(CapturedOutput output) {
        String withoutControl = """
                {"type":"welcome","protocol":1,"mmc":{"version":"9","name":"M"},"features":[]}""";
        session(paired(), TIMINGS, state -> {
            if (state.status() == DeviceStatus.CONNECTING) {
                mac.welcomeWith(withoutControl);
            }
            states.accept(state);
        }).start();

        await().atMost(Duration.ofSeconds(5)).until(() -> mac.connections() >= 3);

        assertThat(states.all()).extracting(DeviceState::status)
                .doesNotContain(DeviceStatus.UNPAIRED, DeviceStatus.CONNECTED);
        assertThat(output.getAll().lines().filter(line -> line.contains(
                "Living Room Mac answered but refused the connection: The Mac does not offer control.v1")))
                .hasSize(1);
    }

    @Test
    void aMacThatStopsAnsweringPingsIsReconnected() {
        startedWithLivenessCheck();
        connected();

        mac.ignorePings(true);

        await().atMost(Duration.ofSeconds(5)).until(() -> mac.connections() > 1);
        assertThat(states.all()).extracting(DeviceState::status).contains(DeviceStatus.DISCONNECTED);
    }

    @Test
    void closeStopsEverything() {
        started();
        connected();
        int connections = mac.connections();

        session.close();
        states.clear();
        mac.dropConnections();

        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2))
                .until(() -> mac.connections() == connections && states.all().isEmpty());
    }
}
