package dev.andre.homecontrol.adapters.cast;

import ch.qos.logback.classic.Level;
import dev.andre.homecontrol.adapters.cast.protocol.CastIncoming;
import dev.andre.homecontrol.adapters.cast.protocol.FakeCastReceiver;
import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.ActionFailedException;
import dev.andre.homecontrol.core.CastAppQuery;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.NowPlaying;
import dev.andre.homecontrol.core.PlaybackState;
import dev.andre.homecontrol.core.ReceiverApps;
import dev.andre.homecontrol.core.RemoteKey;
import dev.andre.homecontrol.core.UnsupportedActionException;
import dev.andre.homecontrol.core.playback.CastLoads;
import dev.andre.homecontrol.core.playback.PlayableRef;
import dev.andre.homecontrol.testsupport.RecordingStateListener;
import dev.andre.homecontrol.testsupport.UnreachableLines;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static dev.andre.homecontrol.adapters.cast.protocol.CastNamespaces.CONNECTION;
import static dev.andre.homecontrol.adapters.cast.protocol.CastNamespaces.MEDIA;
import static dev.andre.homecontrol.adapters.cast.protocol.CastNamespaces.RECEIVER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class CastSessionTest {

    /**
     * Heartbeat 200 ms, stale 1 s, backoff 50–100 ms, command 1 s, load 5 s, media poll 100 ms, custom-message
     * window 200 ms.
     */
    static final CastTimings TIMINGS = new CastTimings(Duration.ofMillis(200), Duration.ofSeconds(1),
            Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofSeconds(1), Duration.ofSeconds(5),
            Duration.ofMillis(100), Duration.ofMillis(200));

    private final RecordingStateListener seen = new RecordingStateListener();
    private FakeCastReceiver receiver;
    private CastSession session;

    static Device device(int port) {
        return new Device("cast-127-0-0-1", "Living Room TV", DeviceKind.CAST, "127.0.0.1",
                Map.of("cast", Map.of("port", String.valueOf(port))), Instant.now());
    }

    @BeforeEach
    void startReceiver() throws Exception {
        receiver = new FakeCastReceiver();
    }

    @AfterEach
    void stop() throws Exception {
        if (session != null) {
            session.close();
        }
        receiver.close();
    }

    private CastSession start(int port) {
        session = new CastSession(device(port), TIMINGS, seen);
        session.start();
        return session;
    }

    private void awaitStatus() {
        await().until(() -> session.state().connected() && session.state().volumeMax() == 100);
    }

    @Test
    void connectsAndReportsVolumeMuteAndTheForegroundApp() {
        receiver.setVolume(0.25, true);
        receiver.runApp("233637DE", "YouTube");

        start(receiver.port());

        await().until(() -> "YouTube".equals(session.state().currentApp()));
        DeviceState state = session.state();
        assertThat(state.status()).isEqualTo(DeviceStatus.CONNECTED);
        assertThat(state.powerOn()).isTrue();
        assertThat(state.volumeLevel()).isEqualTo(25);
        assertThat(state.volumeMax()).isEqualTo(100);
        assertThat(state.muted()).isTrue();
        assertThat(seen.all()).extracting(DeviceState::status).startsWith(DeviceStatus.CONNECTING);
        assertThat(session.feature(ReceiverApps.class)).containsSame(session);
    }

    @Test
    void theIdleScreenIsNotACurrentApp() {
        start(receiver.port());

        awaitStatus();

        assertThat(session.state().currentApp()).isNull();
    }

    @Test
    void followsUnsolicitedReceiverStatus() throws Exception {
        start(receiver.port());
        awaitStatus();

        receiver.setVolume(0.8, false);
        receiver.pushReceiverStatus();

        await().until(() -> session.state().volumeLevel() == 80);
    }

    @Test
    void aReceiverIsConnectedOnlyOnceItHasAnswered() throws Exception {
        receiver.ignore("GET_STATUS");
        // A 5 s command timeout: the receiver has that long to answer before the connection counts as lost.
        CastTimings patient = new CastTimings(Duration.ofMillis(200), Duration.ofSeconds(1), Duration.ofMillis(50),
                Duration.ofMillis(100), Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofMillis(100),
                Duration.ofMillis(200));
        session = new CastSession(device(receiver.port()), patient, seen);
        session.start();
        await().until(() -> !receiver.received(RECEIVER, "GET_STATUS").isEmpty());

        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2))
                .until(() -> session.state().status() == DeviceStatus.CONNECTING);
        // Nothing is known about the receiver yet, so a Stop has nothing it could stop.
        Action.Stop stop = new Action.Stop();
        assertThatThrownBy(() -> session.execute(stop))
                .isInstanceOf(DeviceOfflineException.class).hasMessage("Living Room TV is not connected");

        receiver.pushReceiverStatus();
        await().until(() -> session.state().connected());
    }

    @Test
    void aReceiverThatNeverAnswersIsDroppedAndTriedAgain() {
        // It answers every heartbeat, so only the wait for its first status can end the connection.
        receiver.ignore("GET_STATUS");

        start(receiver.port());

        seen.awaitStatus(DeviceStatus.DISCONNECTED);
        await().until(() -> receiver.connections() >= 2);
        assertThat(receiver.received(RECEIVER, "GET_STATUS"))
                .allMatch(request -> request.payload().has("requestId"));
    }

    @Test
    void reconnectsAfterTheReceiverHangsUp() throws Exception {
        start(receiver.port());
        awaitStatus();

        receiver.dropConnection();

        seen.awaitStatus(DeviceStatus.DISCONNECTED);
        await().until(() -> receiver.connections() == 2 && session.state().connected());
    }

    /** The log answers "why is it disconnected" once at INFO; the retries that follow are there only at DEBUG. */
    @Test
    void aReceiverThatGoesAwaySaysWhyOnceAndItsRetriesOnlyAtDebug() throws Exception {
        try (var lines = new UnreachableLines(CastSession.class, "cast-127-0-0-1")) {
            start(receiver.port());
            awaitStatus();

            receiver.close();
            lines.awaitTwoRetries();

            assertThat(lines.at(Level.INFO)).singleElement().asString()
                    .startsWith("Cannot reach Living Room TV (cast-127-0-0-1) since it was connected: ");
        }
    }

    @Test
    void aSilentReceiverIsDetectedAndReconnectedWhenItAnswersAgain() {
        start(receiver.port());
        awaitStatus();

        receiver.goSilent();
        seen.awaitStatus(DeviceStatus.DISCONNECTED, Duration.ofSeconds(10));

        receiver.setVolume(0.9, false);
        receiver.resume();
        // A receiver announces a volume change. The session may have reconnected while the receiver was still silent,
        // which dropped that connection's status request: the announcement reaches it. Without a live connection the
        // announcement is lost, but then the next connection asks for the status after resume() and gets an answer.
        try {
            receiver.pushReceiverStatus();
        } catch (IOException _) {
            // No sender connected at this moment.
        }

        await().atMost(Duration.ofSeconds(15)).until(() -> session.state().connected() && session.state().volumeLevel() == 90);
    }

    @Test
    void anUnreachableReceiverIsDisconnectedAndRetriedUntilItAppears() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        start(port);

        await().until(() -> session.state().status() == DeviceStatus.DISCONNECTED
                && seen.all().stream().anyMatch(state -> state.status() == DeviceStatus.CONNECTING));

        try (var _ = new FakeCastReceiver(port)) {
            await().atMost(Duration.ofSeconds(10)).until(() -> session.state().connected());
        }
    }

    @Test
    void connectsToTheReceiversOwnAddressNotTheDevices() {
        // Merged into a TV by name: the TV's address (TEST-NET, unroutable) is not the receiver's.
        Device tv = new Device("10-0-0-5", "Living Room TV", DeviceKind.ANDROID_TV, "192.0.2.1",
                Map.of("androidtv", Map.of("port", "6466"),
                        "cast", Map.of("host", "127.0.0.1", "port", String.valueOf(receiver.port()))), Instant.now());
        session = new CastSession(tv, TIMINGS, seen);
        session.start();

        awaitStatus();
    }

    @Test
    void aClosedSessionPublishesNothingAndDoesNotReconnect() {
        start(receiver.port());
        awaitStatus();

        session.close();
        int published = seen.all().size();

        // Five times the 50–100 ms reconnect backoff.
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            assertThat(seen.all()).hasSize(published);
            assertThat(receiver.connections()).isEqualTo(1);
        });
    }

    @Test
    void remoteKeysAndAppLinksAreNotCastActions() {
        start(receiver.port());

        var homeKey = new Action.PressKey(RemoteKey.HOME);
        assertThatThrownBy(() -> session.execute(homeKey))
                .isInstanceOf(UnsupportedActionException.class);
        var appLink = new Action.OpenAppLink(URI.create("https://youtube.com"));
        assertThatThrownBy(() -> session.execute(appLink))
                .isInstanceOf(UnsupportedActionException.class);
    }

    static Stream<Arguments> whatACastReceiverCannotDo() {
        return Stream.of(
                Arguments.of(new Action.SelectInput("HDMI_1"), "Living Room TV is a Cast receiver and has no inputs"),
                Arguments.of(new Action.PlayMedia(URI.create("http://nas/film.mp4"), "video/mp4", "Film", null),
                        "Living Room TV cannot play a direct stream"),
                Arguments.of(new Action.JoinGroup("kitchen"), "Living Room TV cannot be grouped"),
                Arguments.of(new Action.LeaveGroup(), "Living Room TV cannot be grouped"));
    }

    @ParameterizedTest
    @MethodSource("whatACastReceiverCannotDo")
    void refusesWhatACastReceiverCannotDoWithAReason(Action action, String reason) {
        start(receiver.port());

        assertThatThrownBy(() -> session.execute(action))
                .isInstanceOf(UnsupportedActionException.class)
                .hasMessage(reason);
    }

    @Test
    void setsTheVolumeAsAFractionOfOne() {
        start(receiver.port());
        awaitStatus();

        session.execute(new Action.SetVolume(30));

        assertThat(receiver.last(RECEIVER, "SET_VOLUME").orElseThrow().payload().path("volume").path("level").asDouble(-1))
                .isEqualTo(0.3);
        await().until(() -> session.state().volumeLevel() == 30);
    }

    @Test
    void mutesAndUnmutes() {
        start(receiver.port());
        awaitStatus();

        session.execute(new Action.Mute(true));
        await().until(() -> session.state().muted());
        session.execute(new Action.Mute(false));

        await().until(() -> !session.state().muted());
        assertThat(receiver.muted()).isFalse();
    }

    @Test
    void stopsTheForegroundApp() {
        receiver.runApp(FakeCastReceiver.DEFAULT_MEDIA_RECEIVER, "Default Media Receiver");
        start(receiver.port());
        await().until(() -> "Default Media Receiver".equals(session.state().currentApp()));

        session.execute(new Action.Stop());

        assertThat(receiver.last(RECEIVER, "STOP").orElseThrow().payload().path("sessionId").asString(""))
                .isEqualTo("session-1");
        await().until(() -> session.state().currentApp() == null);
    }

    @Test
    void stoppingWhileNothingIsCastingSendsNothing() {
        start(receiver.port());
        awaitStatus();

        session.execute(new Action.Stop());

        assertThat(receiver.received(RECEIVER, "STOP")).isEmpty();
    }

    @Test
    void aStopTheReceiverRejectsIsAFailureWithItsReason() {
        receiver.runApp(FakeCastReceiver.DEFAULT_MEDIA_RECEIVER, "Default Media Receiver");
        start(receiver.port());
        await().until(() -> "Default Media Receiver".equals(session.state().currentApp()));
        // Another sender replaced the app; the session still knows only the old session id.
        receiver.runApp("233637DE", "YouTube");

        var staleStop = new Action.Stop();
        assertThatThrownBy(() -> session.execute(staleStop))
                .isInstanceOf(ActionFailedException.class)
                .hasMessage("Living Room TV refused to stop Default Media Receiver: INVALID_REQUEST: INVALID_SESSION_ID");
    }

    @Test
    void aCommandTheReceiverNeverAnswersFailsWithAReason() {
        receiver.ignore("SET_VOLUME");
        start(receiver.port());
        awaitStatus();

        var unansweredVolume = new Action.SetVolume(10);
        assertThatThrownBy(() -> session.execute(unansweredVolume))
                .isInstanceOf(ActionFailedException.class)
                .hasMessageContaining("did not answer");
    }

    @Test
    void commandsWhileDisconnectedAreRejectedNotQueued() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        start(port);
        await().until(() -> session.state().status() == DeviceStatus.DISCONNECTED);

        var offlineVolume = new Action.SetVolume(10);
        assertThatThrownBy(() -> session.execute(offlineVolume))
                .isInstanceOf(DeviceOfflineException.class)
                .hasMessageContaining("not connected");
    }

    @Test
    void aRefusalNamesTheAppIdWhenTheAppHasNoDisplayName() {
        receiver.runApp(FakeCastReceiver.DEFAULT_MEDIA_RECEIVER, "");
        start(receiver.port());
        await().until(() -> session.state().connected() && session.state().currentApp() != null);
        receiver.runApp("233637DE", "YouTube");

        var staleStop = new Action.Stop();
        assertThatThrownBy(() -> session.execute(staleStop))
                .isInstanceOf(ActionFailedException.class)
                .hasMessage("Living Room TV refused to stop CC1AD845: INVALID_REQUEST: INVALID_SESSION_ID");
    }

    private static Action.CastLoad bunny() {
        return new Action.CastLoad(CastLoads.DEFAULT_MEDIA_RECEIVER, CastLoads.defaultMediaReceiver(
                new PlayableRef.StreamUrl(URI.create("http://nas.local/films/bunny.mp4"), "video/mp4"), "Big Buck Bunny"));
    }

    private void awaitFollowing(String title) {
        await().until(() -> session.state().nowPlaying() != null && title.equals(session.state().nowPlaying().title()));
    }

    @Test
    void launchesTheDefaultMediaReceiverAndLoadsTheStream() {
        start(receiver.port());
        awaitStatus();

        session.execute(bunny());

        assertThat(receiver.last(RECEIVER, "LAUNCH").orElseThrow().payload().path("appId").asString("")).isEqualTo("CC1AD845");
        CastIncoming load = receiver.last(MEDIA, "LOAD").orElseThrow();
        assertThat(load.destinationId()).isEqualTo("transport-1");
        assertThat(load.payload().path("sessionId").asString("")).isEqualTo("session-1");
        assertThat(load.payload().path("media").path("contentId").asString("")).isEqualTo("http://nas.local/films/bunny.mp4");
        assertThat(load.payload().path("media").path("contentType").asString("")).isEqualTo("video/mp4");
        assertThat(load.payload().path("autoplay").asBoolean(false)).isTrue();
        assertThat(receiver.virtualConnections()).contains("transport-1");
        awaitFollowing("Big Buck Bunny");
        NowPlaying playing = session.state().nowPlaying();
        assertThat(playing.state()).isEqualTo(PlaybackState.PLAYING);
        assertThat(playing.durationSeconds()).isEqualTo(596.5);
        assertThat(session.state().currentApp()).isEqualTo("Default Media Receiver");
    }

    @Test
    void reusesTheReceiverAppWhenItIsAlreadyRunning() {
        receiver.runApp(FakeCastReceiver.DEFAULT_MEDIA_RECEIVER, "Default Media Receiver");
        start(receiver.port());
        await().until(() -> "Default Media Receiver".equals(session.state().currentApp()));

        session.execute(bunny());

        assertThat(receiver.received(RECEIVER, "LAUNCH")).isEmpty();
        assertThat(receiver.last(MEDIA, "LOAD").orElseThrow().destinationId()).isEqualTo("transport-1");
    }

    @Test
    void aRefusedLaunchFailsWithTheReceiversReason() {
        receiver.refuseLaunch(FakeCastReceiver.DEFAULT_MEDIA_RECEIVER);
        start(receiver.port());
        awaitStatus();

        var refusedLaunch = bunny();
        assertThatThrownBy(() -> session.execute(refusedLaunch))
                .isInstanceOf(ActionFailedException.class)
                .hasMessageContaining("LAUNCH_ERROR: NOT_FOUND");
        assertThat(receiver.received(MEDIA, "LOAD")).isEmpty();
    }

    @Test
    void aFailedLoadFailsWithTheReceiversAnswer() {
        receiver.failNextLoad();
        start(receiver.port());
        awaitStatus();

        var failedLoad = bunny();
        assertThatThrownBy(() -> session.execute(failedLoad))
                .isInstanceOf(ActionFailedException.class)
                .hasMessageContaining("LOAD_FAILED");
    }

    @Test
    void loadingWhileDisconnectedIsRejectedNotQueued() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        start(port);
        await().until(() -> session.state().status() == DeviceStatus.DISCONNECTED);

        var offlineLoad = bunny();
        assertThatThrownBy(() -> session.execute(offlineLoad)).isInstanceOf(DeviceOfflineException.class);
    }

    @Test
    void followsMediaStartedByAnotherSender() throws Exception {
        start(receiver.port());
        awaitStatus();

        receiver.runApp(FakeCastReceiver.DEFAULT_MEDIA_RECEIVER, "Default Media Receiver");
        receiver.startMedia("Song", "PLAYING", 12.0);
        receiver.pushReceiverStatus();

        awaitFollowing("Song");
        assertThat(session.state().nowPlaying().positionSeconds()).isGreaterThanOrEqualTo(12.0);
        assertThat(receiver.last(CONNECTION, "CONNECT").orElseThrow().destinationId()).isEqualTo("transport-1");
    }

    /** Somebody casts from a phone: a second title, so the session has to use the id of the one that plays now. */
    private void aPhoneCasts(String title, String playerState) throws IOException {
        start(receiver.port());
        awaitStatus();
        receiver.runApp(FakeCastReceiver.DEFAULT_MEDIA_RECEIVER, "Default Media Receiver");
        receiver.startMedia("Trailer", "PLAYING", 0);
        receiver.startMedia(title, playerState, 12.0);
        receiver.pushReceiverStatus();
    }

    private static final Action PAUSE = new Action.Pause();
    private static final Action RESUME = new Action.Resume();

    @Test
    void pausesAndResumesWhatAPhoneCast() throws Exception {
        aPhoneCasts("Song", "PLAYING");
        awaitFollowing("Song");

        session.execute(PAUSE);

        await().until(() -> session.state().nowPlaying().state() == PlaybackState.PAUSED);
        assertThat(receiver.received(MEDIA, "PAUSE")).singleElement()
                .returns("transport-1", CastIncoming::destinationId)
                .returns(2L, sent -> sent.payload().path("mediaSessionId").asLong(0));

        session.execute(RESUME);

        await().until(() -> session.state().nowPlaying().state() == PlaybackState.PLAYING);
        assertThat(receiver.received(MEDIA, "PLAY")).singleElement()
                .returns("transport-1", CastIncoming::destinationId)
                .returns(2L, sent -> sent.payload().path("mediaSessionId").asLong(0));
    }

    static Stream<Arguments> pauseAndResume() {
        return Stream.of(Arguments.of(PAUSE, "PAUSE", "pause"), Arguments.of(RESUME, "PLAY", "resume playback"));
    }

    /** Unsupported, not failed: a renderer on the same device may be what plays. */
    @ParameterizedTest
    @MethodSource("pauseAndResume")
    void withNothingCastingThereIsNothingToPauseOrResume(Action action, String type) {
        start(receiver.port());
        awaitStatus();

        assertThatThrownBy(() -> session.execute(action))
                .isInstanceOf(UnsupportedActionException.class)
                .hasMessage("Nothing is casting to Living Room TV");
        assertThat(receiver.received(MEDIA, type)).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("pauseAndResume")
    void anAppThatReportsNoMediaIsNamed(Action action, String type) {
        receiver.runApp("233637DE", "YouTube");
        start(receiver.port());
        await().until(() -> "YouTube".equals(session.state().currentApp()));

        assertThatThrownBy(() -> session.execute(action))
                .isInstanceOf(UnsupportedActionException.class)
                .hasMessage("YouTube on Living Room TV does not report anything that is playing");
        assertThat(receiver.received(MEDIA, type)).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("pauseAndResume")
    void mediaThatHasEndedIsNotPausedOrResumed(Action action, String type) throws Exception {
        aPhoneCasts("Song", "PLAYING");
        awaitFollowing("Song");
        receiver.setMediaState("IDLE", 0);
        receiver.pushMediaStatus(false);
        await().until(() -> session.state().nowPlaying() == null);

        assertThatThrownBy(() -> session.execute(action))
                .isInstanceOf(UnsupportedActionException.class)
                .hasMessage("Default Media Receiver on Living Room TV does not report anything that is playing");
        assertThat(receiver.received(MEDIA, type)).isEmpty();
    }

    /** A failure, not unsupported: it is what plays, so a renderer on the same device must not be asked instead. */
    @Test
    void mediaThatCannotBePausedSaysSoWithoutAskingTheReceiver() throws Exception {
        receiver.supportMediaCommands(12);
        aPhoneCasts("Evening News", "PLAYING");
        awaitFollowing("Evening News");

        assertThatThrownBy(() -> session.execute(PAUSE))
                .isInstanceOf(ActionFailedException.class)
                .hasMessage("Living Room TV cannot pause what is casting: it does not support pausing, as is usual"
                        + " for a live stream");
        assertThat(receiver.received(MEDIA, "PAUSE")).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("pauseAndResume")
    void aPauseOrResumeTheReceiverNeverAnswersFailsWithAReason(Action action, String type, String what) throws Exception {
        receiver.ignore(type);
        aPhoneCasts("Song", "PLAYING");
        awaitFollowing("Song");

        assertThatThrownBy(() -> session.execute(action))
                .isInstanceOf(ActionFailedException.class)
                .hasMessage("Living Room TV did not answer in time when asked to " + what);
    }

    @ParameterizedTest
    @MethodSource("pauseAndResume")
    void aPauseOrResumeTheReceiverRejectsFailsWithItsReason(Action action, String type, String what) throws Exception {
        aPhoneCasts("Song", "PAUSED");
        awaitFollowing("Song");
        // Another title came on, which the receiver has not announced yet: the session knows only the old one.
        receiver.startMedia("Next Song", "PLAYING", 0);

        assertThatThrownBy(() -> session.execute(action))
                .isInstanceOf(ActionFailedException.class)
                .hasMessage("Living Room TV refused to " + what + ": INVALID_PLAYER_STATE");
        assertThat(receiver.received(MEDIA, type)).hasSize(1);
    }

    @ParameterizedTest
    @MethodSource("pauseAndResume")
    void pauseAndResumeWhileDisconnectedAreRejectedNotQueued(Action action) throws Exception {
        aPhoneCasts("Song", "PLAYING");
        awaitFollowing("Song");
        receiver.close();
        await().until(() -> session.state().status() == DeviceStatus.DISCONNECTED);

        assertThatThrownBy(() -> session.execute(action))
                .isInstanceOf(DeviceOfflineException.class)
                .hasMessage("Living Room TV is not connected");
    }

    @Test
    void aPartialStatusKeepsTheTitleAndIdleClearsNowPlaying() throws Exception {
        start(receiver.port());
        awaitStatus();
        receiver.runApp(FakeCastReceiver.DEFAULT_MEDIA_RECEIVER, "Default Media Receiver");
        receiver.startMedia("Song", "PLAYING", 12.0);
        receiver.pushReceiverStatus();
        awaitFollowing("Song");

        receiver.setMediaState("PAUSED", 30.0);
        receiver.pushMediaStatus(false);

        await().until(() -> session.state().nowPlaying().state() == PlaybackState.PAUSED);
        assertThat(session.state().nowPlaying().title()).isEqualTo("Song");
        assertThat(session.state().nowPlaying().positionSeconds()).isEqualTo(30.0);

        receiver.setMediaState("IDLE", 0);
        receiver.pushMediaStatus(false);

        await().until(() -> session.state().nowPlaying() == null);
    }

    @Test
    void theIdleScreenComingToTheFrontClearsNowPlaying() throws Exception {
        start(receiver.port());
        awaitStatus();
        receiver.runApp(FakeCastReceiver.DEFAULT_MEDIA_RECEIVER, "Default Media Receiver");
        receiver.startMedia("Song", "PLAYING", 12.0);
        receiver.pushReceiverStatus();
        awaitFollowing("Song");

        receiver.showBackdrop();
        receiver.pushReceiverStatus();

        await().until(() -> session.state().nowPlaying() == null && session.state().currentApp() == null);
    }

    @Test
    void pollsThePositionWhilePlaying() throws Exception {
        start(receiver.port());
        awaitStatus();
        receiver.runApp(FakeCastReceiver.DEFAULT_MEDIA_RECEIVER, "Default Media Receiver");
        receiver.startMedia("Song", "PLAYING", 12.0);
        receiver.pushReceiverStatus();
        awaitFollowing("Song");
        int before = receiver.received(MEDIA, "GET_STATUS").size();

        await().until(() -> receiver.received(MEDIA, "GET_STATUS").size() >= before + 2);
    }

    @Test
    void stoppingTheAppClearsNowPlaying() {
        start(receiver.port());
        awaitStatus();
        session.execute(bunny());
        awaitFollowing("Big Buck Bunny");

        session.execute(new Action.Stop());

        await().until(() -> session.state().nowPlaying() == null && session.state().currentApp() == null);
    }

    @Test
    void aDroppedConnectionClearsNowPlaying() throws Exception {
        start(receiver.port());
        awaitStatus();
        session.execute(bunny());
        awaitFollowing("Big Buck Bunny");

        receiver.dropConnection();

        await().until(() -> seen.all().stream().anyMatch(state -> state.status() == DeviceStatus.DISCONNECTED
                && state.nowPlaying() == null));
    }

    private static final String NS = "urn:x-cast:com.connectsdk";

    private static Action.CastMessage playNow() {
        return new Action.CastMessage("F007D354", NS,
                Map.of("command", "PlayNow", "options", Map.of("items", List.of(Map.of("Id", "abc")))));
    }

    @Test
    void aCustomMessageLaunchesTheReceiverAndIsSentUnchanged() {
        receiver.appSpeaks("F007D354", NS);
        start(receiver.port());
        awaitStatus();

        session.execute(playNow());

        assertThat(receiver.last(RECEIVER, "LAUNCH").orElseThrow().payload().path("appId").asString("")).isEqualTo("F007D354");
        assertThat(receiver.virtualConnections()).contains("transport-1");
        List<CastIncoming> sent = receiver.received(NS, "");
        assertThat(sent).hasSize(1);
        CastIncoming message = sent.getFirst();
        assertThat(message.payload().path("command").asString("")).isEqualTo("PlayNow");
        assertThat(message.payload().path("options").path("items").get(0).path("Id").asString("")).isEqualTo("abc");
        assertThat(message.payload().has("requestId")).isFalse();
        assertThat(message.payload().has("sessionId")).isFalse();
        assertThat(message.payload().has("type")).isFalse();
    }

    @Test
    void aRunningReceiverIsReused() {
        receiver.appSpeaks("F007D354", NS);
        receiver.runApp("F007D354", "Jellyfin");
        start(receiver.port());
        await().until(() -> "Jellyfin".equals(session.state().currentApp()));

        session.execute(playNow());

        assertThat(receiver.received(RECEIVER, "LAUNCH")).isEmpty();
    }

    @Test
    void aSynchronousReceiverErrorFailsTheAction() {
        receiver.appSpeaks("F007D354", NS);
        receiver.answerCustom(NS, (ObjectNode) JsonMapper.builder().build().readTree("""
                {"type":"error","message":"Missing one or more required params - command,options,userId,accessToken,serverAddress"}
                """));
        start(receiver.port());
        awaitStatus();

        var rejectedPlayback = playNow();
        assertThatThrownBy(() -> session.execute(rejectedPlayback))
                .isInstanceOf(ActionFailedException.class)
                .hasMessageContaining("refused to start playback: Missing one or more required params");
    }

    @Test
    void aReceiverThatNeverSpeaksTheNamespaceTimesOut() {
        start(receiver.port());
        awaitStatus();

        var unansweredPlayback = playNow();
        assertThatThrownBy(() -> session.execute(unansweredPlayback))
                .isInstanceOf(ActionFailedException.class)
                .hasMessageContaining("did not answer in time");
    }

    @Test
    void anOfflineReceiverRejectsTheMessage() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        start(port);
        await().until(() -> session.state().status() == DeviceStatus.DISCONNECTED);

        var offlinePlayback = playNow();
        assertThatThrownBy(() -> session.execute(offlinePlayback))
                .isInstanceOf(DeviceOfflineException.class);
    }

    private static final String MDX = "urn:x-cast:com.google.youtube.mdx";
    private static final CastAppQuery MDX_STATUS = new CastAppQuery("233637DE", MDX,
            Map.of("type", "getMdxSessionStatus"), "mdxSessionStatus");

    private static ObjectNode mdxFixture() throws Exception {
        try (var in = CastSessionTest.class.getResourceAsStream("/fixtures/youtube/cast-mdx-session-status.json")) {
            return (ObjectNode) JsonMapper.builder().build().readTree(in);
        }
    }

    @Test
    void aQueryLaunchesTheAppAndReturnsItsReply() throws Exception {
        receiver.appSpeaks("233637DE", MDX);
        receiver.answerCustom(MDX, mdxFixture());
        start(receiver.port());
        awaitStatus();

        Map<String, Object> reply = session.query(MDX_STATUS);

        assertThat(reply).containsEntry("type", "mdxSessionStatus");
        assertThat(reply.get("data")).isInstanceOfSatisfying(Map.class,
                data -> assertThat(data).containsEntry("screenId", "fixture-screen-6hq3r1ukd0n5mc3t2v8p"));
        assertThat(receiver.last(RECEIVER, "LAUNCH").orElseThrow().payload().path("appId").asString("")).isEqualTo("233637DE");
        List<CastIncoming> sent = receiver.received(MDX, "getMdxSessionStatus");
        assertThat(sent).hasSize(1);
        assertThat(sent.getFirst().payload().size()).isEqualTo(1);
    }

    @Test
    void anErrorReplyFailsTheQuery() {
        receiver.appSpeaks("233637DE", MDX);
        receiver.answerCustom(MDX, (ObjectNode) JsonMapper.builder().build().readTree("""
                {"type":"error","message":"nope"}
                """));
        start(receiver.port());
        awaitStatus();

        assertThatThrownBy(() -> session.query(MDX_STATUS))
                .isInstanceOf(ActionFailedException.class)
                .hasMessageContaining("refused to answer mdxSessionStatus: nope");
    }

    @Test
    void noReplyTimesOut() {
        receiver.appSpeaks("233637DE", MDX);
        start(receiver.port());
        awaitStatus();

        assertThatThrownBy(() -> session.query(MDX_STATUS))
                .isInstanceOf(ActionFailedException.class)
                .hasMessage("Living Room TV did not answer in time when asked to answer mdxSessionStatus");
    }

    @Test
    void aDisconnectedSessionIsOffline() {
        session = new CastSession(device(receiver.port()), TIMINGS, seen);

        assertThatThrownBy(() -> session.query(MDX_STATUS)).isInstanceOf(DeviceOfflineException.class);
    }

    @Test
    void aStatusThatChangesNothingIsNotPublishedAgain() throws Exception {
        start(receiver.port());
        awaitStatus();
        int published = seen.all().size();

        receiver.pushReceiverStatus();
        receiver.setVolume(0.8, false);
        receiver.pushReceiverStatus();

        await().until(() -> session.state().volumeLevel() == 80);
        assertThat(seen.all()).hasSize(published + 1);
    }

    @Test
    void aCommandAfterCloseIsOfflineAndClosingTwiceIsQuiet() {
        start(receiver.port());
        awaitStatus();

        session.close();
        session.close();

        var volume = new Action.SetVolume(30);
        assertThatThrownBy(() -> session.execute(volume))
                .isInstanceOf(DeviceOfflineException.class)
                .hasMessage("Living Room TV is not connected");
    }

    @Test
    void aStateListenerThatThrowsDoesNotStopReconnecting() throws Exception {
        session = new CastSession(device(receiver.port()), TIMINGS, state -> {
            seen.accept(state);
            throw new IllegalStateException("a subscriber failed");
        });
        session.start();
        awaitStatus();

        receiver.dropConnection();

        await().until(() -> receiver.connections() == 2 && session.state().connected());
    }
}
