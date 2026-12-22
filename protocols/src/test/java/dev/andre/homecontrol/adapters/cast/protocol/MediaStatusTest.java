package dev.andre.homecontrol.adapters.cast.protocol;

import dev.andre.homecontrol.testsupport.Fixtures;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MediaStatusTest {

    private static List<MediaStatus> fixture(String name) throws Exception {
        return MediaStatus.parse(CastPayloads.parse(
                Fixtures.read("cast/" + name)).path("status"));
    }

    @Test
    void readsAPlayingStatusWithItsMedia() throws Exception {
        MediaStatus status = fixture("media-status-playing.json").getFirst();

        assertThat(status.mediaSessionId()).isEqualTo(1);
        assertThat(status.state()).isEqualTo(MediaStatus.PlayerState.PLAYING);
        assertThat(status.currentTime()).isEqualTo(12.5);
        assertThat(status.title()).isEqualTo("Big Buck Bunny");
        assertThat(status.duration()).isEqualTo(596.474195);
        assertThat(status.contentId()).isEqualTo("http://nas.local/films/bunny.mp4");
        assertThat(status.displayTitle()).isEqualTo("Big Buck Bunny");
    }

    @Test
    void aPartialStatusKeepsWhatThePreviousOneKnewForTheSameSession() throws Exception {
        MediaStatus playing = fixture("media-status-playing.json").getFirst();
        MediaStatus partial = fixture("media-status-partial.json").getFirst();

        assertThat(partial.title()).isNull();
        assertThat(partial.displayTitle()).isEqualTo("Unknown media");

        MediaStatus filled = partial.fillFrom(playing);

        assertThat(filled.title()).isEqualTo("Big Buck Bunny");
        assertThat(filled.duration()).isEqualTo(596.474195);
        assertThat(filled.state()).isEqualTo(MediaStatus.PlayerState.PAUSED);
        assertThat(filled.currentTime()).isEqualTo(30.2);
    }

    @Test
    void doesNotFillFromADifferentMediaSession() throws Exception {
        MediaStatus other = new MediaStatus(2, "PLAYING", 1.0, "http://x/other.mp4", "Other", 10.0, null, null);

        assertThat(fixture("media-status-partial.json").getFirst().fillFrom(other).title()).isNull();
        assertThat(fixture("media-status-partial.json").getFirst().fillFrom(null).title()).isNull();
    }

    @Test
    void readsIdleAndEmptyStatuses() throws Exception {
        MediaStatus idle = fixture("media-status-idle.json").getFirst();

        assertThat(idle.state()).isEqualTo(MediaStatus.PlayerState.IDLE);
        assertThat(idle.idleReason()).isEqualTo("FINISHED");
        assertThat(MediaStatus.parse(CastPayloads.parse("[]"))).isEmpty();
    }

    @Test
    void anUnknownPlayerStateCountsAsBufferingAndTheFileNameIsAFallbackTitle() {
        MediaStatus loading = new MediaStatus(1, "LOADING", 0, "http://nas.local/films/big%20buck.mp4?token=1", null, null, null, null);

        assertThat(loading.state()).isEqualTo(MediaStatus.PlayerState.BUFFERING);
        assertThat(loading.displayTitle()).isEqualTo("big buck.mp4");
        assertThat(new MediaStatus(1, "PLAYING", 0, "http://nas.local/c++.mp4", null, null, null, null).displayTitle())
                .isEqualTo("c++.mp4");
    }

    /** A phone may cast a file whose name has a bare % in it; every later status of that cast must still read. */
    @Test
    void aFileNameThatIsNotValidlyEscapedIsShownAsItIs() {
        assertThat(new MediaStatus(1, "PLAYING", 0, "http://nas/films/100%.mp4", null, null, null, null).displayTitle())
                .isEqualTo("100%.mp4");
        assertThat(new MediaStatus(1, "PLAYING", 0, "http://nas/films/a%zz.mkv", null, null, null, null).displayTitle())
                .isEqualTo("a%zz.mkv");
    }

    @Test
    void withoutATitleOrAFileNameTheMediaIsUnknown() {
        assertThat(new MediaStatus(1, "PLAYING", 0, null, " ", null, null, null).displayTitle()).isEqualTo("Unknown media");
        assertThat(new MediaStatus(1, "PLAYING", 0, " ", null, null, null, null).displayTitle()).isEqualTo("Unknown media");
        assertThat(new MediaStatus(1, "PLAYING", 0, "http://nas/films/", null, null, null, null).displayTitle())
                .isEqualTo("Unknown media");
        assertThat(new MediaStatus(1, "PLAYING", 0, "http://nas/a.mp4", "Big Buck Bunny", null, null, null).displayTitle())
                .isEqualTo("Big Buck Bunny");
    }

    @Test
    void loadingAndUnknownStatesAreBuffering() {
        assertThat(status("LOADING").state()).isEqualTo(MediaStatus.PlayerState.BUFFERING);
        assertThat(status("SOMETHING_NEWER").state()).isEqualTo(MediaStatus.PlayerState.BUFFERING);
    }

    @Test
    void whetherItCanBePausedIsTheFirstBitOfTheSupportedCommands() throws Exception {
        assertThat(fixture("media-status-playing.json").getFirst().canPause()).isTrue();
        assertThat(supporting("14").canPause()).as("seek and stream volume only, as a live stream says").isFalse();
        assertThat(supporting("1").canPause()).isTrue();
    }

    /** Only a receiver that says so rules pausing out; one that lists nothing is asked. */
    @Test
    void aStatusWithoutSupportedCommandsKeepsThePreviousOnesAndCanOtherwiseBePaused() {
        MediaStatus silent = parsed("{\"mediaSessionId\":1,\"playerState\":\"PLAYING\"}");

        assertThat(silent.canPause()).isTrue();
        assertThat(silent.fillFrom(supporting("2")).canPause()).isFalse();
        assertThat(supporting("3").fillFrom(supporting("2")).canPause()).isTrue();
        assertThat(supporting("\"unreadable\"").canPause()).isTrue();
    }

    private static MediaStatus supporting(String commands) {
        return parsed("{\"mediaSessionId\":1,\"playerState\":\"PLAYING\",\"supportedMediaCommands\":" + commands + "}");
    }

    private static MediaStatus parsed(String entry) {
        return MediaStatus.parse(CastPayloads.parse("{\"status\":[" + entry + "]}").path("status")).getFirst();
    }

    private static MediaStatus status(String playerState) {
        return new MediaStatus(1, playerState, 0.0, null, null, null, null, null);
    }
}
