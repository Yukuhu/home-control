package dev.andre.homecontrol.playback;

import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.ActionFailedException;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceCommands;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.UnsupportedActionException;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.core.playback.DevicePlayback.Failure;
import dev.andre.homecontrol.core.playback.DevicePlayback.Outcome;
import dev.andre.homecontrol.core.playback.DevicePlayback.Playable;
import dev.andre.homecontrol.core.playback.DevicePlayback.Preview;
import dev.andre.homecontrol.core.playback.PlayableRef;
import dev.andre.homecontrol.core.playback.PlayableResolver;
import dev.andre.homecontrol.core.playback.ServiceLinks;
import dev.andre.homecontrol.sources.jellyfin.JellyfinPlayable;
import dev.andre.homecontrol.storage.StorageException;
import dev.andre.homecontrol.testsupport.Planners;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.net.URI;
import java.nio.file.AccessDeniedException;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class PlaybackServiceDevicePlaybackTest {

    private static final URI TITLE = URI.create("https://www.netflix.com/title/80100172");
    private static final ContentItem FILM = new ContentItem("80100172", "tmdb", ContentKind.MOVIE, "A Film", null, null,
            List.of(new PlayableRef.AppLink(TITLE, ServiceLinks.NETFLIX)));
    private static final ContentItem START_PAGE = new ContentItem("live-1", "sport", ContentKind.LIVE_EVENT, "A Match",
            null, null, List.of(new PlayableRef.AppLink(ServiceLinks.appHome(ServiceLinks.NETFLIX).orElseThrow(),
            ServiceLinks.NETFLIX)));
    private static final ContentItem EPISODE = new ContentItem("item-1", "jellyfin", ContentKind.EPISODE, "Northern Lights",
            null, null, List.of(new JellyfinPlayable.Item("srv", "item-1", 600L)));
    private static final ContentItem NOTHING = new ContentItem("x", "tmdb", ContentKind.MOVIE, "Nothing", null, null,
            List.of());

    private final DeviceQueries devices = mock(DeviceQueries.class);
    private final DeviceCommands commands = mock(DeviceCommands.class);
    private final Device mac = new Device("mac", "Living Room Mac", DeviceKind.MAC, "10.0.0.9", Map.of("mac", Map.of()),
            Instant.now());
    /** What the Jellyfin resolver was asked to resolve; it resolves nothing. */
    private final List<PlayableRef> resolved = new CopyOnWriteArrayList<>();
    private final PlayableResolver jellyfin = new PlayableResolver() {
        @Override
        public boolean resolves(PlayableRef ref) {
            return ref instanceof JellyfinPlayable.Item;
        }

        @Override
        public Resolution resolve(PlayableRef ref, ContentItem item, Device device, Set<Capability> capabilities) {
            resolved.add(ref);
            return new Resolution(List.of(), Set.of(), List.of("no Jellyfin session on " + device.name()));
        }
    };
    private PlaybackServiceDevicePlayback playback;

    @BeforeEach
    void macPlaysLinks() {
        given(devices.device("mac")).willReturn(Optional.of(mac));
        given(devices.capabilities("mac")).willReturn(EnumSet.of(Capability.REMOTE_KEYS, Capability.APP_LINK));
        PlaybackService service = new PlaybackService(devices, commands, Planners.production(), List.of(jellyfin),
                List.of());
        playback = new PlaybackServiceDevicePlayback(service, Planners.production(), devices);
    }

    @Test
    void aLinkPlaysHereAStartPageSaysSoAReferenceMayAndNothingElseDoes() {
        assertThat(playback.playableHere("mac", FILM)).isEqualTo(Playable.YES);
        assertThat(playback.playableHere("mac", START_PAGE)).isEqualTo(Playable.START_PAGE);
        assertThat(playback.playableHere("mac", EPISODE)).isEqualTo(Playable.MAYBE);
        assertThat(playback.playableHere("mac", NOTHING)).isEqualTo(Playable.NO);
        assertThat(resolved).as("playableHere is pure").isEmpty();
    }

    @Test
    void previewNamesTheFirstRouteWithoutPlaying() {
        Preview preview = playback.preview("mac", FILM);

        assertThat(preview.playable()).isEqualTo(Playable.YES);
        assertThat(preview.routeKey()).isEqualTo("app-link");
        assertThat(preview.description()).isNotBlank();
        assertThat(preview.reason()).isNull();
        verify(commands, never()).execute(any(), any());
    }

    @Test
    void previewOfWhatNothingRoutesSaysWhy() {
        Preview preview = playback.preview("mac", EPISODE);

        assertThat(preview.playable()).isEqualTo(Playable.NO);
        assertThat(preview.routeKey()).isNull();
        assertThat(preview.reason()).contains("no Jellyfin session on Living Room Mac");
    }

    @Test
    void previewOnAnUnknownDeviceIsNo() {
        assertThat(playback.preview("gone", FILM).playable()).isEqualTo(Playable.NO);
    }

    @Test
    void playsOnTheDeviceItWasAskedFor() {
        assertThat(playback.play("mac", FILM, false)).isEqualTo(new Outcome.Played("app-link"));

        verify(commands).execute(eq("mac"), any(Action.OpenAppLink.class));
    }

    @Test
    void fromTheStartDropsTheResumePoint() {
        playback.play("mac", EPISODE, true);
        playback.play("mac", EPISODE, false);

        assertThat(resolved).containsExactly(new JellyfinPlayable.Item("srv", "item-1", 0L),
                new JellyfinPlayable.Item("srv", "item-1", 600L));
    }

    @Test
    void whatNothingRoutesIsNotPlayableHere() {
        Outcome outcome = playback.play("mac", EPISODE, false);

        assertThat(outcome).isInstanceOf(Outcome.Failed.class);
        assertThat(((Outcome.Failed) outcome).failure()).isEqualTo(Failure.NOT_PLAYABLE_HERE);
    }

    @Test
    void eachFailureHasItsCode() {
        willThrow(new DeviceOfflineException("The Mac is offline")).given(commands).execute(any(), any());
        assertThat(playback.play("mac", FILM, false))
                .isEqualTo(new Outcome.Failed(Failure.UNREACHABLE, "The Mac is offline"));

        willThrow(new UnsupportedActionException("No links")).given(commands).execute(any(), any());
        assertThat(playback.play("mac", FILM, false))
                .isEqualTo(new Outcome.Failed(Failure.NOT_PLAYABLE_HERE, "No links"));

        willThrow(new ActionFailedException("Refused")).given(commands).execute(any(), any());
        assertThat(playback.play("mac", FILM, false))
                .isEqualTo(new Outcome.Failed(Failure.FAILED, "Refused"));

        assertThat(playback.play("gone", FILM, false))
                .isEqualTo(new Outcome.Failed(Failure.FAILED, "No device with id gone"));
    }

    /** The Mac hears why; the log says so too, for the bug report, as it does for a play from the browser. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aPlayThatFailsBeforeAnyRouteIsTriedIsLogged(CapturedOutput output) {
        assertThat(playback.play("gone", FILM, false)).isInstanceOf(Outcome.Failed.class);

        assertThat(output.getOut().lines().filter(line -> line.contains("PlaybackServiceDevicePlayback")))
                .singleElement().asString()
                .contains(" INFO ")
                .contains("Play of an item from tmdb on gone failed: DeviceNotFoundException: No device with id gone");
    }

    /** Playing can save something, such as this server's YouTube remote id: /data that takes no files is a warning. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aFileThatCannotBeWrittenIsAWarningWithWhatToCheck(CapturedOutput output) {
        willThrow(new StorageException("Cannot write /data/sources.json; check that /data is writable",
                new AccessDeniedException("/data/sources.json"))).given(commands).execute(any(), any());

        assertThat(playback.play("mac", FILM, false)).isInstanceOf(Outcome.Failed.class);

        assertThat(output.getOut().lines().filter(line -> line.contains("PlaybackServiceDevicePlayback")))
                .singleElement().asString()
                .contains(" WARN ")
                .contains("Play of an item from tmdb on mac failed: StorageException (AccessDeniedException):"
                        + " Cannot write /data/sources.json; check that /data is writable");
    }

    /**
     * A fault of this server has a message nobody made clean, such as the JDK's, which quotes a whole URL. Its kind and
     * the place it was thrown are enough to find it.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void anUnexpectedFailureIsAWarningThatNamesItsKindAndPlaceButNotItsMessage(CapturedOutput output) {
        willThrow(new IllegalArgumentException(
                "Illegal character in query: http://nas.local/stream?api_key=CANARY-9c2e |"))
                .given(commands).execute(any(), any());

        assertThat(playback.play("mac", FILM, false)).isInstanceOf(Outcome.Failed.class);

        assertThat(output.getOut().lines().filter(line -> line.contains("PlaybackServiceDevicePlayback")))
                .singleElement().asString()
                .contains(" WARN ")
                .containsPattern("Play of an item from tmdb on mac failed: IllegalArgumentException"
                        + " at dev\\.andre\\.homecontrol\\.playback\\.PlaybackService\\.execute:\\d");
        assertThat(output.getAll()).doesNotContain("CANARY");
    }
}
