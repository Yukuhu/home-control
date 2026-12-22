package dev.andre.homecontrol.adapters.webos;

import ch.qos.logback.classic.Level;
import dev.andre.homecontrol.adapters.net.FakeWakeOnLanReceiver;
import dev.andre.homecontrol.adapters.net.FakeWebSocketServer;
import dev.andre.homecontrol.adapters.net.InsecureTls;
import dev.andre.homecontrol.adapters.net.WakeOnLan;
import dev.andre.homecontrol.adapters.webos.protocol.FakeSsapServer;
import dev.andre.homecontrol.adapters.webos.protocol.SsapUris;
import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.ActionFailedException;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DeviceSecrets;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.InputListing;
import dev.andre.homecontrol.core.KeyPress;
import dev.andre.homecontrol.core.LearnedSettings;
import dev.andre.homecontrol.testsupport.InMemoryDeviceSecrets;
import dev.andre.homecontrol.core.RemoteKey;
import dev.andre.homecontrol.core.TvInput;
import dev.andre.homecontrol.core.UnsupportedActionException;
import dev.andre.homecontrol.device.JsonFileDeviceRegistry;
import dev.andre.homecontrol.storage.StorageException;
import dev.andre.homecontrol.testsupport.LoggedLines;
import dev.andre.homecontrol.testsupport.RecordingStateListener;
import dev.andre.homecontrol.testsupport.UnreachableLines;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;

class WebOsSessionTest {

    private static final String KEY_REF = "0123456789abcdef";

    private static final String NEW_KEY = "the-key-after-the-reset";
    private static final String WAITING = "accept the request on the TV's screen";

    /** Backoff 50–100 ms, no wake grace, liveness every 30 s (off for most tests), 10 s for the prompt on the TV. */
    private static final WebOsTimings TIMINGS = new WebOsTimings(Duration.ofMillis(50), Duration.ofMillis(100),
            Duration.ZERO, Duration.ofSeconds(30), Duration.ofSeconds(10));
    /** As TIMINGS, but the TV's prompt waits 300 ms for an answer. */
    private static final WebOsTimings SHORT_PROMPT = new WebOsTimings(Duration.ofMillis(50), Duration.ofMillis(100),
            Duration.ZERO, Duration.ofSeconds(30), Duration.ofMillis(300));
    /** As TIMINGS, but a liveness check every 200 ms, for the liveness tests and startedWithLivenessCheck(). */
    private static final WebOsTimings LIVENESS = new WebOsTimings(Duration.ofMillis(50), Duration.ofMillis(100),
            Duration.ZERO, Duration.ofMillis(200), Duration.ofSeconds(1));

    @TempDir
    Path dir;

    private FakeSsapServer tv;
    private FakeWakeOnLanReceiver receiver;
    private DeviceRegistry registry;
    private WebOsSession session;
    private final RecordingStateListener states = new RecordingStateListener();
    private final InMemoryDeviceSecrets secrets = new InMemoryDeviceSecrets();

    @BeforeEach
    void startTv() throws IOException {
        tv = new FakeSsapServer(false);
        receiver = new FakeWakeOnLanReceiver();
        registry = new JsonFileDeviceRegistry(dir.resolve("devices.json"));
    }

    @AfterEach
    void closeEverything() {
        if (session != null) {
            session.close();
        }
        tv.close();
        receiver.close();
    }

    /** Stands in for {@code AdapterSettingsStore}: merges what the session learned into the registry. */
    private LearnedSettings learned() {
        return updates -> registry.findById("lg").ifPresent(stored -> {
            Map<String, String> settings = new LinkedHashMap<>(stored.adapterSettings(WebOsAdapter.ADAPTER_ID));
            settings.putAll(updates);
            registry.save(stored.withAdapter(WebOsAdapter.ADAPTER_ID, settings));
        });
    }

    private WebOsSession session(Map<String, String> settings) throws IOException {
        return session(settings, states);
    }

    private WebOsSession session(Map<String, String> settings, Consumer<DeviceState> listener) throws IOException {
        return session(settings, listener, TIMINGS);
    }

    private WebOsSession session(Map<String, String> settings, Consumer<DeviceState> listener, WebOsTimings timings)
            throws IOException {
        return session(settings, listener, timings, secrets);
    }

    private WebOsSession session(Map<String, String> settings, Consumer<DeviceState> listener, WebOsTimings timings,
                                 DeviceSecrets keys) throws IOException {
        Device device = new Device("lg", "LG TV", DeviceKind.WEBOS, "127.0.0.1", Map.of("webos", stored(settings)),
                Instant.now());
        registry.save(device);
        WebOsProperties properties = new WebOsProperties(true, tv.port(), FakeWebSocketServer.closedPort(),
                Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(1),
                Duration.ofSeconds(2), Duration.ofSeconds(0));
        session = new WebOsSession(device, properties, timings, InsecureTls.httpClient(Duration.ofSeconds(2)), registry,
                learned(), keys, new WakeOnLan(receiver.address()), listener, () -> { });
        return session;
    }

    private WebOsSession started() throws IOException {
        WebOsSession started = session(Map.of("clientKey", FakeSsapServer.CLIENT_KEY));
        started.start();
        return started;
    }

    /**
     * For tests in which the TV drops the connection: the fake drops it right after a frame, and when that end of
     * stream arrives while the JDK WebSocket still hands the frame to the listener, the JDK loses it (neither onClose
     * nor onError runs). Then only the liveness check notices the dead connection, as it would with a real TV.
     */
    private WebOsSession startedWithLivenessCheck() throws IOException {
        WebOsSession started = session(Map.of("clientKey", FakeSsapServer.CLIENT_KEY), states, LIVENESS);
        started.start();
        return started;
    }

    private void connected() {
        await().atMost(Duration.ofSeconds(5)).until(() -> session.state().status() == DeviceStatus.CONNECTED);
    }

    private void awaitStatus(DeviceStatus status) {
        await().atMost(Duration.ofSeconds(5)).until(() -> session.state().status() == status);
    }

    /** Settings as the registry keeps them since 2B: the client key as a device secret, named by keyRef. */
    private Map<String, String> stored(Map<String, String> settings) {
        Map<String, String> stored = new LinkedHashMap<>(settings);
        String key = stored.remove("clientKey");
        if (key != null) {
            secrets.putDeviceSecret(WebOsSettings.secretName(KEY_REF), key);
            stored.put("keyRef", KEY_REF);
        }
        return stored;
    }

    private String storedSetting(String key) {
        return registry.findById("lg").orElseThrow().adapterSettings(WebOsAdapter.ADAPTER_ID).get(key);
    }

    @Test
    void connectsWithTheStoredKeyAndMirrorsAppVolumeAndPower() throws IOException {
        started();
        connected();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            DeviceState state = session.state();
            assertThat(state.currentApp()).isEqualTo("com.webos.app.home");
            assertThat(state.volumeLevel()).isEqualTo(12);
            assertThat(state.volumeMax()).isEqualTo(100);
            assertThat(state.muted()).isFalse();
            assertThat(state.powerOn()).isTrue();
        });
        List<DeviceStatus> statuses = states.all().stream().map(DeviceState::status).toList();
        assertThat(statuses).contains(DeviceStatus.CONNECTING);
        assertThat(statuses.indexOf(DeviceStatus.CONNECTING)).isLessThan(statuses.indexOf(DeviceStatus.CONNECTED));
    }

    @Test
    void aKeyPressGoesThroughThePointerInputSocket() throws Exception {
        started();
        connected();

        session.execute(new Action.PressKey(RemoteKey.DPAD_UP));

        assertThat(tv.nextButton()).isEqualTo("type:button\nname:UP\n\n");
    }

    @Test
    void playPauseAlternatesPauseAndPlay() throws Exception {
        started();
        connected();

        session.execute(new Action.PressKey(RemoteKey.PLAY_PAUSE));
        session.execute(new Action.PressKey(RemoteKey.PLAY_PAUSE));

        assertThat(tv.nextButton()).isEqualTo("type:button\nname:PAUSE\n\n");
        assertThat(tv.nextButton()).isEqualTo("type:button\nname:PLAY\n\n");
    }

    @Test
    void aKeyWithoutAButtonIsUnsupported() throws IOException {
        started();
        connected();

        var nextTrack = new Action.PressKey(RemoteKey.MEDIA_NEXT);
        assertThatThrownBy(() -> session.execute(nextTrack))
                .isInstanceOf(UnsupportedActionException.class)
                .hasMessageContaining("LG TV");
    }

    @Test
    void volumeKeysAndAbsoluteVolumeUseSsapAudio() throws Exception {
        started();
        connected();
        await().atMost(Duration.ofSeconds(5)).until(() -> session.state().volumeLevel() == 12);

        session.execute(new Action.PressKey(RemoteKey.VOLUME_UP));
        assertThat(tv.nextRequest("ssap://audio/volumeUp")).isNotNull();

        session.execute(new Action.SetVolume(20));
        JsonNode setVolume = tv.nextRequest("ssap://audio/setVolume");
        assertThat(setVolume.path("payload").path("volume").asInt()).isEqualTo(20);
        await().atMost(Duration.ofSeconds(5)).until(() -> session.state().volumeLevel() == 20);

        session.execute(new Action.PressKey(RemoteKey.VOLUME_MUTE));
        assertThat(tv.nextRequest("ssap://audio/setMute").path("payload").path("mute").asBoolean()).isTrue();

        session.execute(new Action.Mute(false));
        assertThat(tv.nextRequest("ssap://audio/setMute").path("payload").path("mute").asBoolean(true)).isFalse();
    }

    /** Stop needs a cast to stop, which a webOS TV does not offer; its stop button is a plain key press. */
    @Test
    void stopIsRefused() throws Exception {
        started();
        connected();
        var stop = new Action.Stop();

        assertThatThrownBy(() -> session.execute(stop))
                .isInstanceOf(UnsupportedActionException.class).hasMessage("LG TV cannot stop a cast");
    }

    static Stream<Arguments> whatAWebOsTvCannotDo() {
        return Stream.of(
                Arguments.of(new Action.CastLoad("CC1AD845", Map.of()), "LG TV is not a Cast receiver"),
                Arguments.of(new Action.CastMessage("CC1AD845", "urn:x-cast:com.example", Map.of()),
                        "LG TV is not a Cast receiver"),
                Arguments.of(new Action.PlayMedia(URI.create("http://nas/film.mp4"), "video/mp4", "Film", null),
                        "LG TV cannot play a direct stream"),
                Arguments.of(new Action.Pause(), "LG TV cannot pause a direct stream"),
                Arguments.of(new Action.Resume(), "LG TV cannot resume a direct stream"),
                Arguments.of(new Action.JoinGroup("kitchen"), "LG TV cannot be grouped"),
                Arguments.of(new Action.LeaveGroup(), "LG TV cannot be grouped"));
    }

    @ParameterizedTest
    @MethodSource("whatAWebOsTvCannotDo")
    void refusesWhatTheTvCannotDoWithAReason(Action action, String reason) throws IOException {
        started();
        connected();

        assertThatThrownBy(() -> session.execute(action))
                .isInstanceOf(UnsupportedActionException.class)
                .hasMessage(reason);
    }

    @Test
    void powerWhileOnTurnsTheTvOff() throws Exception {
        started();
        connected();
        // The first power-state answer says Active. MAC learning comes after it, so once the MAC is stored that
        // answer cannot land after the turnOff and switch the power back on.
        await().atMost(Duration.ofSeconds(5)).until(() -> storedSetting("macAddress") != null);
        assertThat(session.state().powerOn()).isTrue();

        session.execute(new Action.PressKey(RemoteKey.POWER));

        assertThat(tv.nextRequest("ssap://system/turnOff")).isNotNull();
        assertThat(session.state().powerOn()).isFalse();
    }

    @Test
    void learnsTheMacAddressAfterConnecting() throws IOException {
        started();

        await().atMost(Duration.ofSeconds(5)).until(() -> "A8:23:FE:01:02:03".equals(storedSetting("macAddress")));
    }

    @Test
    void aHandEnteredMacIsNotOverwritten() throws Exception {
        session(Map.of("clientKey", FakeSsapServer.CLIENT_KEY,
                "macAddress", "11:22:33:44:55:66", "macAddressManual", "true")).start();
        connected();

        assertThat(tv.nextRequest(SsapUris.CONNECTION_INFO)).isNotNull();

        // The TV reports A8:23:FE:01:02:03; the hand-entered MAC must survive that answer.
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2))
                .until(() -> "11:22:33:44:55:66".equals(storedSetting("macAddress")));
    }

    @Test
    void powerWhileOffWakesTheTvAndReconnects() throws Exception {
        startedWithLivenessCheck();
        connected();
        await().atMost(Duration.ofSeconds(5)).until(() -> storedSetting("macAddress") != null);
        tv.refuseConnections(true);
        awaitStatus(DeviceStatus.DISCONNECTED);

        session.execute(new Action.PressKey(RemoteKey.POWER));

        assertThat(receiver.nextPacket()).containsExactly(WakeOnLan.magicPacket("A8:23:FE:01:02:03"));
        tv.refuseConnections(false);
        connected();
    }

    @Test
    void powerOnAClosedSessionWakesNothing() throws Exception {
        startedWithLivenessCheck();
        connected();
        await().atMost(Duration.ofSeconds(5)).until(() -> storedSetting("macAddress") != null);
        session.close();

        var power = new Action.PressKey(RemoteKey.POWER);
        assertThatThrownBy(() -> session.execute(power))
                .isInstanceOf(DeviceOfflineException.class).hasMessageContaining("not connected");
        assertThat(receiver.received()).isZero();
    }

    @Test
    void powerWhileOffWithoutAMacExplainsTheFix() throws IOException {
        tv.refuseConnections(true);
        started();
        awaitStatus(DeviceStatus.DISCONNECTED);

        var power = new Action.PressKey(RemoteKey.POWER);
        assertThatThrownBy(() -> session.execute(power))
                .isInstanceOf(DeviceOfflineException.class)
                .hasMessageContaining("MAC address")
                .hasMessageContaining("setup page");
        assertThat(receiver.received()).isZero();
    }

    @Test
    void keysWhileDisconnectedFailNowAndAreNotReplayed() throws Exception {
        tv.refuseConnections(true);
        started();

        var home = new Action.PressKey(RemoteKey.HOME);
        assertThatThrownBy(() -> session.execute(home))
                .isInstanceOf(DeviceOfflineException.class)
                .hasMessageContaining("not connected");
        tv.refuseConnections(false);
        connected();

        assertThat(tv.nextButton()).isNull();
    }

    @Test
    void opensAYouTubeLinkWithContentTarget() throws Exception {
        started();
        connected();

        session.execute(new Action.OpenAppLink(URI.create("https://www.youtube.com/watch?v=aqz-KE-bpKQ")));

        JsonNode launch = tv.nextRequest("ssap://system.launcher/launch");
        assertThat(launch.path("payload").path("params").path("contentTarget").asString())
                .isEqualTo("https://www.youtube.com/tv?v=aqz-KE-bpKQ");
        await().atMost(Duration.ofSeconds(5)).until(() -> "youtube.leanback.v4".equals(session.state().currentApp()));
    }

    @Test
    void aCastLoadIsNotForTvs() throws IOException {
        started();
        connected();

        var castLoad = new Action.CastLoad("CC1AD845", Map.of());
        assertThatThrownBy(() -> session.execute(castLoad))
                .isInstanceOf(UnsupportedActionException.class);
    }

    @Test
    void anOrdinaryWebLinkOpensInTheTvBrowser() throws Exception {
        started();
        connected();

        session.execute(new Action.OpenAppLink(URI.create("https://example.org/page")));

        assertThat(tv.nextRequest("ssap://system.launcher/open").path("payload").path("target").asString())
                .isEqualTo("https://example.org/page");
    }

    /** The failure reaches the browser and the log: the link's query, which may carry a key, does not. */
    @Test
    void aLinkTheTvDoesNotOpenIsNamedWithoutItsQuery() throws Exception {
        started();
        connected();
        tv.ignoreRequests("ssap://system.launcher/open");

        var link = new Action.OpenAppLink(URI.create("https://media.example.org/watch?v=1&api_key=CANARY-77"));
        assertThatThrownBy(() -> session.execute(link))
                .isInstanceOf(ActionFailedException.class)
                .hasMessage("LG TV did not answer in time when asked to open https://media.example.org/watch?…");
    }

    @Test
    void listsAndSwitchesInputs() throws Exception {
        startedWithLivenessCheck();
        connected();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(session.inputs())
                .containsExactly(new TvInput("HDMI_1", "HDMI 1"), new TvInput("HDMI_2", "PlayStation")));
        assertThat(session.feature(InputListing.class)).containsSame(session);
        session.execute(new Action.SelectInput("HDMI_2"));
        assertThat(tv.nextRequest("ssap://tv/switchInput").path("payload").path("inputId").asString())
                .isEqualTo("HDMI_2");

        tv.refuseConnections(true);
        awaitStatus(DeviceStatus.DISCONNECTED);
        assertThat(session.inputs()).isEmpty();
    }

    /** A reset TV asks again for the stored key: the household's Allow there is all it takes. */
    @Test
    void aTvThatForgotThePairingConnectsOnceTheHouseholdAllowsItOnTheTv() throws Exception {
        tv.setPrompt(FakeSsapServer.Prompt.IGNORE);
        tv.forgetClients(NEW_KEY);
        try (var log = new LoggedLines(WebOsSession.class)) {
            started();
            awaitStatus(DeviceStatus.UNPAIRED);

            assertThat(session.state().statusHint()).isEqualTo(WAITING);
            var home = new Action.PressKey(RemoteKey.HOME);
            assertThatThrownBy(() -> session.execute(home))
                    .isInstanceOf(DeviceOfflineException.class)
                    .hasMessage("LG TV must be paired again before it can be controlled: " + WAITING);

            tv.answerPrompt(FakeSsapServer.Prompt.ACCEPT);
            connected();

            assertThat(session.state().statusHint()).isNull();
            assertThat(secrets.deviceSecret(WebOsSettings.secretName(KEY_REF))).contains(NEW_KEY);
            assertThat(tv.registrations()).isEqualTo(1);
            assertThat(log.all()).anyMatch(line -> line.contains("LG TV asks on its screen"))
                    .contains("LG TV accepts this server again")
                    .noneMatch(line -> line.contains(NEW_KEY) || line.contains(FakeSsapServer.CLIENT_KEY));
        }
    }

    /** The key the household just allowed is the one the next connection uses, so the TV asks nothing then. */
    @Test
    void theNewKeyReconnectsWithoutAnotherPrompt() throws Exception {
        tv.forgetClients(NEW_KEY);
        startedWithLivenessCheck();
        connected();
        await().atMost(Duration.ofSeconds(5)).until(() -> storedSetting("macAddress") != null);
        tv.setPrompt(FakeSsapServer.Prompt.DECLINE);
        states.clear();

        tv.dropConnections();

        states.awaitStatus(DeviceStatus.CONNECTED, Duration.ofSeconds(5));
        assertThat(states.all()).extracting(DeviceState::status).doesNotContain(DeviceStatus.UNPAIRED);
        assertThat(tv.registrations()).isEqualTo(2);
    }

    /** Asked once, whatever comes of it: a TV left alone must not get the question again and again. */
    private void staysUnpairedAfterOneQuestion() {
        await().atMost(Duration.ofSeconds(5)).until(() -> session.state().status() == DeviceStatus.UNPAIRED
                && session.state().statusHint() == null);
        session.reconnectNow();

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(2)).until(() -> tv.registrations() == 1);
        assertThat(session.state().status()).isEqualTo(DeviceStatus.UNPAIRED);
        assertThat(secrets.deviceSecret(WebOsSettings.secretName(KEY_REF))).contains("stale");
    }

    @Test
    void aForgottenPairingTheHouseholdDeclinesIsUnpairedAndStopsReconnecting() throws Exception {
        tv.setPrompt(FakeSsapServer.Prompt.DECLINE);
        session(Map.of("clientKey", "stale")).start();

        staysUnpairedAfterOneQuestion();
    }

    @Test
    void aForgottenPairingNobodyAnswersIsUnpairedAndStopsReconnecting() throws Exception {
        tv.setPrompt(FakeSsapServer.Prompt.IGNORE);
        session(Map.of("clientKey", "stale"), states, SHORT_PROMPT).start();

        staysUnpairedAfterOneQuestion();
    }

    /** Some sets close the socket with their prompt. Connecting again would put it straight back on the screen. */
    @Test
    void aTvThatHangsUpOnItsPromptIsNotAskedAgain() throws Exception {
        tv.setPrompt(FakeSsapServer.Prompt.IGNORE);
        session(Map.of("clientKey", "stale")).start();
        await().atMost(Duration.ofSeconds(5)).until(() -> WAITING.equals(session.state().statusHint()));

        tv.resetConnections();

        staysUnpairedAfterOneQuestion();
    }

    /** A re-pair or a removal replaces the session while the TV still asks: it says nothing more and stores nothing. */
    @Test
    void closingWhileTheTvAsksEndsTheWaitAtOnce() throws Exception {
        tv.setPrompt(FakeSsapServer.Prompt.IGNORE);
        tv.forgetClients(NEW_KEY);
        try (var log = new LoggedLines(WebOsSession.class)) {
            started();
            // It logs that the TV asks only after it has published it, so nothing of that comes after this.
            await().atMost(Duration.ofSeconds(5)).until(() -> !log.all().isEmpty());
            states.clear();
            session.close();
            await().atMost(Duration.ofSeconds(5)).until(() -> tv.openConnections() == 0);
            tv.answerPrompt(FakeSsapServer.Prompt.ACCEPT);

            await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2)).until(() -> states.all().isEmpty());
            assertThat(secrets.deviceSecret(WebOsSettings.secretName(KEY_REF))).contains(FakeSsapServer.CLIENT_KEY);
            assertThat(log.all()).singleElement().asString().startsWith("LG TV asks on its screen");
        }
    }

    /** With /data full the new key is lost, but the TV that just allowed this server is not asked again at once. */
    @Test
    void aNewKeyThatCannotBeStoredKeepsTheConnection() throws Exception {
        tv.forgetClients(NEW_KEY);
        DeviceSecrets full = mock(DeviceSecrets.class);
        given(full.deviceSecret(any())).willReturn(Optional.of(FakeSsapServer.CLIENT_KEY));
        willThrow(new StorageException("Could not write /data/secrets.json", null)).given(full).putDeviceSecret(any(), any());
        try (var log = new LoggedLines(WebOsSession.class)) {
            session(Map.of("clientKey", FakeSsapServer.CLIENT_KEY), states, TIMINGS, full).start();
            connected();

            await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).until(() -> tv.registrations() == 1);
            assertThat(session.state().status()).isEqualTo(DeviceStatus.CONNECTED);
            assertThat(log.all()).anyMatch(line -> line.contains("Could not write /data/secrets.json"))
                    .noneMatch(line -> line.contains(NEW_KEY));
        }
    }

    @Test
    void anUnpairedTvRefusesCommandsUntilItIsPairedAgain() throws Exception {
        tv.setPrompt(FakeSsapServer.Prompt.DECLINE);
        session(Map.of("clientKey", "stale")).start();
        await().atMost(Duration.ofSeconds(5)).until(() -> session.state().status() == DeviceStatus.UNPAIRED
                && session.state().statusHint() == null);
        var home = new Action.PressKey(RemoteKey.HOME);

        assertThatThrownBy(() -> session.execute(home))
                .isInstanceOf(DeviceOfflineException.class)
                .hasMessage("LG TV must be paired again before it can be controlled");
    }

    @Test
    void aHoldSendsItsButtonOnceAndItsEndNothing() throws Exception {
        started();
        connected();

        session.execute(new Action.PressKey(RemoteKey.DPAD_UP, KeyPress.START_LONG));
        session.execute(new Action.PressKey(RemoteKey.DPAD_UP, KeyPress.END_LONG));
        session.execute(new Action.PressKey(RemoteKey.DPAD_DOWN));

        assertThat(tv.nextButton()).isEqualTo("type:button\nname:UP\n\n");
        assertThat(tv.nextButton()).isEqualTo("type:button\nname:DOWN\n\n");
    }

    @Test
    void theEndOfAHoldOnATvThatIsNotConnectedFails() throws IOException {
        session(Map.of("clientKey", FakeSsapServer.CLIENT_KEY));
        var endOfHold = new Action.PressKey(RemoteKey.DPAD_UP, KeyPress.END_LONG);

        assertThatThrownBy(() -> session.execute(endOfHold))
                .isInstanceOf(DeviceOfflineException.class)
                .hasMessage("LG TV is not connected");
    }

    @Test
    void theVolumeDownKeyLowersTheVolume() throws Exception {
        started();
        connected();

        session.execute(new Action.PressKey(RemoteKey.VOLUME_DOWN));

        assertThat(tv.nextRequest("ssap://audio/volumeDown")).isNotNull();
    }

    @Test
    void withoutAClientKeyItNeverConnects() throws Exception {
        session(Map.of()).start();

        awaitStatus(DeviceStatus.UNPAIRED);

        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).until(() -> tv.connections() == 0);
    }

    @Test
    void reconnectsAfterTheTvDropsTheConnection() throws Exception {
        startedWithLivenessCheck();
        connected();
        // CONNECTED precedes the initial subscriptions and requests. MAC learning is last;
        // wait for setup to finish so dropping the socket tests an established session.
        await().atMost(Duration.ofSeconds(5)).until(() -> storedSetting("macAddress") != null);
        int initialConnections = tv.connections();

        tv.dropConnections();

        states.awaitStatus(DeviceStatus.DISCONNECTED, Duration.ofSeconds(5));
        connected();
        int connections = tv.connections();
        assertThat(connections).isGreaterThan(initialConnections);
        session.reconnectNow();
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).until(() -> tv.connections() == connections);
    }

    /** The log answers "why is it disconnected" once at INFO; the retries that follow are there only at DEBUG. */
    @Test
    void aTvThatGoesAwaySaysWhyOnceAndItsRetriesOnlyAtDebug() throws Exception {
        try (var lines = new UnreachableLines(WebOsSession.class, "lg")) {
            startedWithLivenessCheck();
            connected();

            tv.close();
            lines.awaitTwoRetries();

            assertThat(lines.at(Level.INFO)).singleElement().asString()
                    .startsWith("Cannot reach LG TV (lg) since it was connected: ");
        }
    }

    @Test
    void aResetConnectionIsNoticedWithoutTheLivenessCheck() throws Exception {
        started();
        connected();
        // MAC learning is the last setup request: after it, the TV resets an established, idle session.
        await().atMost(Duration.ofSeconds(5)).until(() -> storedSetting("macAddress") != null);
        int initialConnections = tv.connections();

        tv.resetConnections();

        // TIMINGS checks liveness every 30 s, so noticing the reset in time takes the connection's own close report.
        states.awaitStatus(DeviceStatus.DISCONNECTED, Duration.ofSeconds(5));
        await().atMost(Duration.ofSeconds(5)).until(() -> tv.connections() > initialConnections);
    }

    @Test
    void aButtonIsNamedForPeopleWhenTheTvDoesNotAnswerOrLacksIt() throws Exception {
        started();
        connected();
        tv.ignoreRequests(SsapUris.POINTER_INPUT_SOCKET);
        var home = new Action.PressKey(RemoteKey.HOME);
        var next = new Action.PressKey(RemoteKey.MEDIA_NEXT);

        assertThatThrownBy(() -> session.execute(home))
                .isInstanceOf(ActionFailedException.class)
                .hasMessage("LG TV did not answer in time when asked to press home");
        assertThatThrownBy(() -> session.execute(next))
                .isInstanceOf(UnsupportedActionException.class).hasMessage("LG TV has no next track button");
    }

    @Test
    void aTvThatStopsAnsweringFailsTheCommandButStaysConnected() throws Exception {
        started();
        connected();
        tv.ignoreRequests(SsapUris.LAUNCH);

        var youTubeVideo = new Action.OpenAppLink(URI.create("https://www.youtube.com/watch?v=aqz-KE-bpKQ"));
        assertThatThrownBy(() -> session.execute(youTubeVideo))
                .isInstanceOf(ActionFailedException.class)
                .hasMessageContaining("did not answer in time");
        assertThat(session.state().status()).isEqualTo(DeviceStatus.CONNECTED);
    }

    /** The message reaches the toast; the query and the user info of a link can carry a key or a password. */
    @Test
    void aLinkTheTvDoesNotOpenIsNamedWithoutItsQueryAndUserInfo() throws Exception {
        started();
        connected();
        tv.ignoreRequests(SsapUris.OPEN);

        var link = new Action.OpenAppLink(URI.create("https://andre:hunter2@nas.example/clip?api_key=s3cret"));
        assertThatThrownBy(() -> session.execute(link))
                .isInstanceOf(ActionFailedException.class)
                .hasMessage("LG TV did not answer in time when asked to open https://nas.example/clip?…");
        assertThat(tv.nextRequest(SsapUris.OPEN).path("payload").path("target").asString())
                .isEqualTo("https://andre:hunter2@nas.example/clip?api_key=s3cret");
    }

    @Test
    void aConnectionThatAnswersNothingIsDetectedByTheLivenessCheckAndReopened() throws Exception {
        Device device = new Device("lg", "LG TV", DeviceKind.WEBOS, "127.0.0.1",
                Map.of("webos", stored(Map.of("clientKey", FakeSsapServer.CLIENT_KEY))), Instant.now());
        registry.save(device);
        WebOsProperties properties = new WebOsProperties(true, tv.port(), FakeWebSocketServer.closedPort(),
                Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(1),
                Duration.ofSeconds(2), Duration.ofSeconds(0), Duration.ofSeconds(1));
        session = new WebOsSession(device, properties, LIVENESS, InsecureTls.httpClient(Duration.ofSeconds(2)),
                registry,
                learned(), secrets, new WakeOnLan(receiver.address()), states, () -> { });
        session.start();
        connected();
        int connections = tv.connections();

        tv.ignoreRequests(SsapUris.SYSTEM_INFO);

        states.awaitStatus(DeviceStatus.DISCONNECTED, Duration.ofSeconds(6));
        tv.answerRequests(SsapUris.SYSTEM_INFO);
        connected();
        assertThat(tv.connections()).isGreaterThan(connections);
    }

    @Test
    void aLivenessCheckTheTvAnswersKeepsTheConnection() throws Exception {
        Device device = new Device("lg", "LG TV", DeviceKind.WEBOS, "127.0.0.1",
                Map.of("webos", stored(Map.of("clientKey", FakeSsapServer.CLIENT_KEY))), Instant.now());
        registry.save(device);
        WebOsProperties properties = new WebOsProperties(true, tv.port(), FakeWebSocketServer.closedPort(),
                Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(1),
                Duration.ofSeconds(2), Duration.ofSeconds(0), Duration.ofSeconds(1));
        session = new WebOsSession(device, properties, LIVENESS, InsecureTls.httpClient(Duration.ofSeconds(2)),
                registry,
                learned(), secrets, new WakeOnLan(receiver.address()), states, () -> { });
        session.start();
        connected();
        int connections = tv.connections();

        assertThat(tv.nextRequest(SsapUris.SYSTEM_INFO)).isNotNull();

        // Five more liveness checks (200 ms interval, 1 s request timeout) come and go.
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            assertThat(tv.connections()).isEqualTo(connections);
            assertThat(session.state().status()).isEqualTo(DeviceStatus.CONNECTED);
        });
    }

    @Test
    void closeStopsEverything() throws Exception {
        started();
        connected();

        session.close();
        states.clear();
        tv.dropConnections();

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(2)).until(() -> states.all().isEmpty());
    }

    @Test
    void aFailingStateListenerDoesNotLeaveTheSessionHalfConnected() throws IOException {
        // The real listener publishes a Spring event synchronously, so any subscriber's failure lands here.
        session(Map.of("clientKey", FakeSsapServer.CLIENT_KEY), state -> {
            states.accept(state);
            throw new IllegalStateException("a subscriber failed");
        }).start();
        connected();

        // Everything connect() does after publishing CONNECTED still happened.
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(session.state().currentApp()).isEqualTo("com.webos.app.home");
            assertThat(session.inputs()).isNotEmpty();
            assertThat(storedSetting("macAddress")).isEqualTo("A8:23:FE:01:02:03");
        });
    }

    @Test
    void anAnnouncementWhileConnectedOpensNoSecondConnection() throws Exception {
        started();
        connected();
        int opened = tv.connections();

        session.reconnectNow();
        session.reconnectNow();

        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).until(() -> tv.connections() == opened);
        assertThat(session.state().status()).isEqualTo(DeviceStatus.CONNECTED);
    }
}
