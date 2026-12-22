package dev.andre.homecontrol.adapters.bluetooth.player;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

class MpvPlayerTest {

    private static final int VOLUME = 40;

    @TempDir
    Path dir;

    private final InProcessMpvLauncher launcher = new InProcessMpvLauncher();
    private MpvPlayer player;

    @BeforeEach
    void setUp() {
        player = new MpvPlayer(launcher, MpvPlayer.socketFor(dir, "bluetooth-aa-bb-cc-dd-ee-ff"),
                Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(1), VOLUME);
    }

    @AfterEach
    void tearDown() {
        player.close();
        launcher.close();
    }

    private void play(String url) throws IOException, MpvException {
        play(player, url, "pulse/x");
    }

    private static void play(MpvPlayer player, String url, String audioDevice) throws IOException, MpvException {
        player.play(player.ticket(), URI.create(url), audioDevice);
    }

    @Test
    void socketPathsAreShortAndStable() {
        Path a = MpvPlayer.socketFor(Path.of("/tmp/x"), "bluetooth-aa-bb-cc-dd-ee-ff");
        Path b = MpvPlayer.socketFor(Path.of("/tmp/x"), "bluetooth-aa-bb-cc-dd-ee-ff");
        Path c = MpvPlayer.socketFor(Path.of("/tmp/x"), "bluetooth-11-22-33-44-55-66");
        assertThat(a.toString()).matches("/tmp/x/mpv-[0-9a-f]{12}\\.sock");
        assertThat(a).isEqualTo(b).isNotEqualTo(c);
    }

    @Test
    void refusesToPlayWhenTheRuntimeDirIsNotPrivate() throws Exception {
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxrwxrwx"));

        assertThatThrownBy(() -> play("http://nas/a.mp3"))
                .isInstanceOf(dev.andre.homecontrol.core.ActionFailedException.class)
                .hasMessageContaining(dir.toString());
        assertThat(launcher.starts).isEmpty();
    }

    @Test
    void aClosedPlayerStartsNoMpv() {
        player.close();

        assertThatThrownBy(() -> play("http://nas/a.mp3"))
                .isInstanceOf(IOException.class).hasMessage("the player is closed");
        assertThat(launcher.starts).isEmpty();
    }

    @Test
    void playsAfterTheFileLoaded() throws Exception {
        play(player, "http://nas/a.mp3?ApiKey=secret", "pulse/bluez_output.AA_BB_CC_DD_EE_FF.1");

        assertThat(player.active()).isTrue();
        assertThat(launcher.starts).hasSize(1);
        assertThat(launcher.starts.getFirst()).isEqualTo(MpvCommandLine.arguments(
                MpvPlayer.socketFor(dir, "bluetooth-aa-bb-cc-dd-ee-ff"), "pulse/bluez_output.AA_BB_CC_DD_EE_FF.1", 40));
        assertThat(launcher.starts.getFirst()).noneMatch(argument -> argument.contains("nas"));
        assertThat(launcher.latest().commands()).contains(List.of("loadfile", "http://nas/a.mp3?ApiKey=secret", "replace"));
        assertThat(Files.getPosixFilePermissions(dir)).isEqualTo(PosixFilePermissions.fromString("rwx------"));
    }

    @Test
    void playsARadioPlaylistThatMpvExpandsFirst() throws Exception {
        play("http://radio.example/live.m3u");

        assertThat(player.active()).isTrue();
        assertThat(launcher.latest().path()).isEqualTo("http://radio.example/live.m3u");
    }

    @Test
    void mutesBeforeLoadingWhenAsked() throws Exception {
        player.mute(true);

        play("http://nas/a.mp3");

        assertThat(launcher.latest().commands().get(0)).isEqualTo(List.of("set_property", "mute", "true"));
    }

    @Test
    void reportsStatus() throws Exception {
        play("http://nas/a.mp3");

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(player.status()).isPresent());
        PlayerStatus status = player.status().orElseThrow();
        assertThat(status.paused()).isFalse();
        assertThat(status.buffering()).isFalse();
        assertThat(status.positionSeconds()).isGreaterThanOrEqualTo(0);
        assertThat(status.durationSeconds()).isEqualTo(187.0);
        assertThat(status.volume()).isEqualTo(40);
        assertThat(status.muted()).isFalse();
        assertThat(status.metadataTitle()).isNull();

        player.stop();
        launcher.options = FakeMpv.Options.defaults().withMetadataTitle("Meta Song").withDuration(0);
        play("http://nas/b.mp3");
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(player.status()).isPresent());
        PlayerStatus second = player.status().orElseThrow();
        assertThat(second.metadataTitle()).isEqualTo("Meta Song");
        assertThat(second.durationSeconds()).isNull();
    }

    @Test
    void toleratesOneFailedStatusPollBeforeStopping() throws Exception {
        MpvPlayer quick = new MpvPlayer(launcher, MpvPlayer.socketFor(dir, "quick"), Duration.ofSeconds(2),
                Duration.ofSeconds(2), Duration.ofMillis(200), VOLUME);
        play(quick, "http://nas/a.mp3", "pulse/x");
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(quick.status()).isPresent());

        launcher.latest().dropNextGetProperty(1);
        assertThat(quick.status()).isEmpty();
        assertThat(quick.active()).isTrue();

        assertThat(quick.status()).isPresent();
        assertThat(quick.active()).isTrue();
        quick.close();
    }

    @Test
    void aSecondConsecutiveFailedStatusPollStopsThePlayer() throws Exception {
        MpvPlayer quick = new MpvPlayer(launcher, MpvPlayer.socketFor(dir, "quick2"), Duration.ofSeconds(2),
                Duration.ofSeconds(2), Duration.ofMillis(200), VOLUME);
        play(quick, "http://nas/a.mp3", "pulse/x");
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(quick.status()).isPresent());

        launcher.latest().dropNextGetProperty(2);
        assertThat(quick.status()).isEmpty();
        assertThat(quick.active()).isTrue();
        assertThat(quick.status()).isEmpty();
        assertThat(quick.active()).isFalse();
        quick.close();
    }

    @Test
    void pausesResumesAndSetsVolume() throws Exception {
        play("http://nas/a.mp3");

        player.pause(true);
        assertThat(launcher.latest().paused()).isTrue();
        assertThat(player.status().orElseThrow().paused()).isTrue();

        player.pause(false);
        assertThat(launcher.latest().paused()).isFalse();

        player.volume(25);
        assertThat(launcher.latest().volume()).isEqualTo(25.0);

        player.mute(true);
        assertThat(launcher.latest().muted()).isTrue();
    }

    @Test
    void aLoadFailureStopsThePlayer() {
        launcher.options = FakeMpv.Options.defaults().failingFor("broken");

        assertThatThrownBy(() -> play("http://nas/broken.mp3?ApiKey=secret"))
                .isInstanceOf(MpvException.class).hasMessage("the stream could not be loaded (loading failed)");
        assertThat(player.active()).isFalse();
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(launcher.alive()).isZero());
    }

    @Test
    void anAcknowledgedLoadThatNeverFinishesStopsThePlayer() {
        launcher.beforeServing = FakeMpv::holdFileLoaded;
        player = new MpvPlayer(launcher, MpvPlayer.socketFor(dir, "load-timeout"), Duration.ofSeconds(2),
                Duration.ofMillis(200), Duration.ofSeconds(1), VOLUME);

        assertThatThrownBy(() -> play("http://nas/a.mp3"))
                .isInstanceOf(IOException.class).hasMessageContaining("the stream did not start");

        assertStoppedAfterFailedPlay();
    }

    @Test
    void aRefusedLoadCommandStopsThePlayer() {
        launcher.beforeServing = fake -> fake.rejectLoadCommands("invalid parameter");

        assertThatThrownBy(() -> play("http://nas/a.mp3"))
                .isInstanceOf(MpvException.class).hasMessageContaining("mpv refused loadfile");

        assertStoppedAfterFailedPlay();
    }

    @Test
    void anUnansweredLoadCommandStopsThePlayer() {
        launcher.beforeServing = fake -> fake.leaveUnanswered("loadfile");
        player = new MpvPlayer(launcher, MpvPlayer.socketFor(dir, "command-timeout"), Duration.ofSeconds(2),
                Duration.ofSeconds(2), Duration.ofMillis(200), VOLUME);

        assertThatThrownBy(() -> play("http://nas/a.mp3"))
                .isInstanceOf(IOException.class).hasMessageContaining("mpv did not answer loadfile");

        assertStoppedAfterFailedPlay();
    }

    @Test
    void interruptingAnUnfinishedLoadStopsThePlayerAndPreservesTheInterrupt() throws Exception {
        launcher.beforeServing = FakeMpv::holdFileLoaded;
        player = new MpvPlayer(launcher, MpvPlayer.socketFor(dir, "interrupted-load"), Duration.ofSeconds(2),
                Duration.ofSeconds(30), Duration.ofSeconds(1), VOLUME);
        record InterruptedPlay(Exception failure, boolean interrupted) { }
        CompletableFuture<InterruptedPlay> result = new CompletableFuture<>();
        Thread playback = Thread.ofVirtual().start(() -> {
            try {
                play("http://nas/a.mp3");
                result.complete(new InterruptedPlay(null, Thread.currentThread().isInterrupted()));
            } catch (Exception failure) {
                result.complete(new InterruptedPlay(failure, Thread.currentThread().isInterrupted()));
            }
        });
        try {
            // Interrupt the file-loaded wait, after the loadfile command has been acknowledged.
            await().atMost(Duration.ofSeconds(3)).until(() -> playback.getState() == Thread.State.TIMED_WAITING
                    && Arrays.stream(playback.getStackTrace()).anyMatch(frame -> frame.getClassName().equals(MpvPlayer.class.getName()))
                    && Arrays.stream(playback.getStackTrace()).noneMatch(frame -> frame.getClassName().equals(MpvIpc.class.getName())));

            playback.interrupt();
            InterruptedPlay interrupted = result.get(3, TimeUnit.SECONDS);

            assertThat(interrupted.failure()).isInstanceOf(InterruptedIOException.class)
                    .hasMessage("interrupted while starting playback");
            assertThat(interrupted.interrupted()).isTrue();
            assertStoppedAfterFailedPlay();
        } finally {
            playback.interrupt();
            playback.join(Duration.ofSeconds(3));
        }
    }

    /** A player that gives mpv so much time to start, load and answer that no wait runs out within the test. */
    private MpvPlayer patientPlayer(String name) {
        return new MpvPlayer(launcher, MpvPlayer.socketFor(dir, name), Duration.ofSeconds(60), Duration.ofSeconds(60),
                Duration.ofSeconds(60), VOLUME);
    }

    private CompletableFuture<Throwable> playInBackground() {
        return inBackground(() -> play("http://nas/a.mp3"));
    }

    /** Completes with why {@code call} failed, or with null. */
    private static CompletableFuture<Throwable> inBackground(ThrowingCallable call) {
        CompletableFuture<Throwable> outcome = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                call.call();
                outcome.complete(null);
            } catch (Throwable failure) {
                outcome.complete(failure);
            }
        });
        return outcome;
    }

    private static void assertStopped(CompletableFuture<Throwable> playing) {
        assertThat(playing).succeedsWithin(Duration.ofSeconds(3)).asInstanceOf(InstanceOfAssertFactories.THROWABLE)
                .isInstanceOf(IOException.class).hasMessage("stopped before the stream started");
    }

    @Test
    void stopEndsAnMpvThatHasNotOpenedItsSocket() {
        launcher.startDelay = Duration.ofSeconds(60);
        player = patientPlayer("starting");
        var playing = playInBackground();
        await().atMost(Duration.ofSeconds(3)).until(() -> !launcher.starts.isEmpty());

        player.stop();

        assertStopped(playing);
        assertThat(player.active()).isFalse();
        assertThat(launcher.players).as("mpv never got to its socket").isEmpty();
    }

    @Test
    void stopEndsAnMpvWhoseStreamIsLoading() {
        launcher.beforeServing = FakeMpv::holdFileLoaded;
        player = patientPlayer("loading");
        var playing = playInBackground();
        await().atMost(Duration.ofSeconds(3)).until(() -> player.active());

        player.stop();

        assertStopped(playing);
        assertStoppedAfterFailedPlay();
    }

    /** Its play looks after it; a poll that gave up on a busy mpv, or cleaned it up, would take the reason away. */
    @Test
    void anMpvWhoseStreamIsLoadingHasNoStatusAndIsNotAsked() {
        launcher.beforeServing = FakeMpv::holdFileLoaded;
        player = patientPlayer("asked");
        playInBackground();
        await().atMost(Duration.ofSeconds(3)).until(() -> launcher.latest() != null
                && launcher.latest().commands().stream().anyMatch(command -> command.getFirst().equals("loadfile")));

        assertThat(player.status()).isEmpty();

        assertThat(launcher.latest().commands()).noneMatch(command -> command.getFirst().equals("get_property"));
    }

    @Test
    void aStopEndsOnlyThePlaysAskedForBeforeIt() throws Exception {
        long before = player.ticket();
        player.stop();

        assertThatThrownBy(() -> player.play(before, URI.create("http://nas/a.mp3"), "pulse/x"))
                .isInstanceOf(IOException.class).hasMessage("stopped before the stream started");
        assertThat(launcher.starts).isEmpty();

        play("http://nas/a.mp3");
        assertThat(player.active()).isTrue();
    }

    @Test
    void aPlayWaitsUntilTheMpvThatAStopEndsIsGone() throws Exception {
        play("http://nas/a.mp3");
        FakeMpv first = launcher.latest();
        Thread stopping = Thread.ofVirtual().start(player::stop);
        await().atMost(Duration.ofSeconds(3)).until(first::hasQuit);

        play("http://nas/b.mp3");

        assertThat(player.active()).isTrue();
        assertThat(launcher.alive()).isEqualTo(1);
        assertThat(stopping.join(Duration.ofSeconds(3))).isTrue();
    }

    @Test
    void aVolumeAndMuteAskedForWhileMpvStartsApplyBeforeItLoadsTheStream() {
        CountDownLatch asked = new CountDownLatch(1);
        launcher.opensSocketAfter = asked;
        player = patientPlayer("levels");
        var playing = playInBackground();
        await().atMost(Duration.ofSeconds(3)).until(() -> !launcher.starts.isEmpty());

        assertThatCode(() -> {
            player.volume(15);
            player.mute(true);
        }).doesNotThrowAnyException();
        asked.countDown();

        assertThat(playing).succeedsWithin(Duration.ofSeconds(5)).isNull();
        assertThat(launcher.starts.getFirst()).contains("--volume=40");
        assertThat(launcher.latest().commands()).startsWith(List.of("set_property", "volume", "15"),
                List.of("set_property", "mute", "true"), List.of("loadfile", "http://nas/a.mp3", "replace"));
    }

    @Test
    void aVolumeIsKeptForTheNextMpv() throws Exception {
        player.volume(70);
        assertThat(player.volume()).isEqualTo(70);

        play("http://nas/a.mp3");

        assertThat(launcher.starts.getFirst()).contains("--volume=70");
    }

    /** The old mpv has taken its quit and reads nothing more, while its connection still looks open. */
    @Test
    void aVolumeAskedForWhileANewPlayEndsTheOldMpvIsForTheNewOne() throws Exception {
        player = patientPlayer("replaced");
        play("http://nas/b.mp3");
        FakeMpv replaced = launcher.latest();
        replaced.leaveUnanswered("quit");
        var playing = playInBackground();
        await().atMost(Duration.ofSeconds(3)).until(() -> replaced.commands().contains(List.of("quit")));
        replaced.stopReading();

        Throwable failure = catchThrowable(() -> player.volume(15));
        replaced.close();

        assertThat(failure).isNull();
        assertThat(playing).succeedsWithin(Duration.ofSeconds(5)).isNull();
        assertThat(launcher.players).hasSize(2).last().extracting(FakeMpv::volume).isEqualTo(15.0);
    }

    @Test
    void aVolumeAskedForAsTheTrackEndsIsForTheNextOne() throws Exception {
        player = patientPlayer("ending");
        play("http://nas/a.mp3");
        FakeMpv ending = launcher.latest();
        ending.leaveUnanswered("set_property");
        var changing = inBackground(() -> player.volume(15));
        await().atMost(Duration.ofSeconds(3))
                .until(() -> ending.commands().contains(List.of("set_property", "volume", "15")));

        ending.finishTrack();

        assertThat(changing).succeedsWithin(Duration.ofSeconds(3)).isNull();
        play("http://nas/b.mp3");
        assertThat(launcher.latest().volume()).isEqualTo(15.0);
    }

    @Test
    void aVolumeThatARunningMpvDoesNotAnswerFails() throws Exception {
        play("http://nas/a.mp3");
        launcher.latest().leaveUnanswered("set_property");

        assertThatThrownBy(() -> player.volume(15))
                .isInstanceOf(IOException.class).hasMessage("mpv did not answer set_property within 1000 ms");
    }

    @Test
    void radioMetadataFallsBackToTheIcyTitleWhenTheTitleIsBlank() throws Exception {
        launcher.beforeServing = fake -> fake.metadata(Map.of("title", "   ", "ICY-TITLE", "  Radio Song  "));

        play("http://nas/radio");

        assertThat(player.status().orElseThrow().metadataTitle()).isEqualTo("Radio Song");
    }

    @Test
    void theTrackTitleTakesPrecedenceOverTheIcyTitle() throws Exception {
        launcher.beforeServing = fake -> fake.metadata(Map.of("TITLE", "  Track Song  ", "icy-title", "Radio Song"));

        play("http://nas/radio");

        assertThat(player.status().orElseThrow().metadataTitle()).isEqualTo("Track Song");
    }

    @Test
    void startupFailureIncludesMpvDiagnosticsWithoutStreamCredentials() throws Exception {
        Path binary = FakeMpvScript.create(dir.resolve("bin"), Map.of("FAKE_MPV_EXIT_AT_START",
                "2:Failed to open http://user:password@nas/a.mp3?ApiKey=private-token"));
        try (ProcessMpvLauncher processLauncher = new ProcessMpvLauncher(binary.toString());
             MpvPlayer failing = new MpvPlayer(processLauncher, MpvPlayer.socketFor(dir, "diagnostics"),
                     Duration.ofSeconds(15), Duration.ofSeconds(2), Duration.ofSeconds(1), VOLUME)) {

            assertThatThrownBy(() -> play(failing, "http://nas/a.mp3?ApiKey=private-token", "pulse/x"))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("mpv exited before opening its control socket")
                    .hasMessageContaining("Failed to open http://…@nas/a.mp3?…")
                    .hasMessageNotContaining("private-token")
                    .hasMessageNotContaining("password");
            assertThat(failing.active()).isFalse();
            assertThat(failing.status()).isEmpty();
        }
    }

    private void assertStoppedAfterFailedPlay() {
        assertThat(player.active()).isFalse();
        assertThat(player.status()).isEmpty();
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            assertThat(launcher.latest().hasQuit()).isTrue();
            assertThat(launcher.alive()).isZero();
        });
        assertThatThrownBy(() -> player.pause(true)).isInstanceOf(IOException.class).hasMessage("nothing is playing");
    }

    @Test
    void aSlowStartTimesOut() {
        launcher.startDelay = Duration.ofSeconds(5);
        MpvPlayer slow = new MpvPlayer(launcher, MpvPlayer.socketFor(dir, "slow"), Duration.ofMillis(500),
                Duration.ofSeconds(2), Duration.ofSeconds(1), VOLUME);

        assertThatThrownBy(() -> play(slow, "http://nas/a.mp3", "pulse/x"))
                .isInstanceOf(java.io.IOException.class).hasMessageContaining("did not open its control socket");
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertThat(launcher.alive()).isZero());
        slow.close();
    }

    @Test
    void aNewPlayReplacesTheOldProcess() throws Exception {
        play("http://nas/a.mp3");
        FakeMpv first = launcher.latest();
        play("http://nas/b.mp3");

        assertThat(launcher.starts).hasSize(2);
        assertThat(launcher.alive()).isEqualTo(1);
        assertThat(first.hasQuit()).isTrue();
    }

    @Test
    void stopEndsEverything() throws Exception {
        play("http://nas/a.mp3");
        Path socket = MpvPlayer.socketFor(dir, "bluetooth-aa-bb-cc-dd-ee-ff");

        player.stop();

        assertThat(player.active()).isFalse();
        assertThat(player.status()).isEmpty();
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(launcher.alive()).isZero());
        assertThat(Files.exists(socket)).isFalse();

        player.stop();

        assertThatThrownBy(() -> player.pause(true)).isInstanceOf(java.io.IOException.class).hasMessage("nothing is playing");
    }

    @Test
    void aTrackThatEndsLeavesNoPlayer() throws Exception {
        play("http://nas/a.mp3");

        launcher.latest().finishTrack();

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            assertThat(player.status()).isEmpty();
            assertThat(player.active()).isFalse();
        });
    }
}
