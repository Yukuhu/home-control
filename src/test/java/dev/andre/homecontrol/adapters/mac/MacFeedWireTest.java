package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.adapters.mac.protocol.MacFeedRail;
import dev.andre.homecontrol.adapters.mac.protocol.MacFeedTile;
import dev.andre.homecontrol.core.content.FeedRail;
import dev.andre.homecontrol.core.content.FeedTile;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.core.playback.DevicePlayback.Playable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class MacFeedWireTest {

    private static ContentItem item(String sourceId, String id, String title) {
        return new ContentItem(id, sourceId, ContentKind.MOVIE, title, null, null, List.of());
    }

    private static FeedTile tile(ContentItem item) {
        return new FeedTile(item, "Jellyfin", null, null);
    }

    private static FeedRail rail(String sourceId, String railId, List<FeedTile> tiles) {
        return new FeedRail(sourceId, railId, "Continue watching", FeedRail.Status.READY, null, tiles);
    }

    @Test
    void aRowsKeyIsItsSourceAndRailMadeSafe() {
        assertThat(MacFeedWire.key("jellyfin", "resume")).isEqualTo("jellyfin.resume");
        assertThat(MacFeedWire.key("sports", "league/4328 ü")).isEqualTo("sports.league-4328--");
        assertThat(MacFeedWire.key("tmdb", "x".repeat(100))).hasSize(64);
    }

    @Test
    void aTileKeepsItsIdsTextTimesAndArtwork() {
        ContentItem live = new ContentItem("match-1", "sport", ContentKind.LIVE_EVENT, "Home – Away", "League",
                URI.create("/sources/sport/images/1"), List.of(), 0.25, Instant.parse("2026-12-10T19:30:00Z"),
                Instant.parse("2026-12-10T21:30:00Z"));

        MacFeedTile wire = MacFeedWire.tile(new FeedTile(live, "Sport", URI.create("https://img.example.org/1.jpg"),
                URI.create("http://img.example.org/1-wide.jpg")), Playable.YES);

        assertThat(wire).isEqualTo(new MacFeedTile("sport", "match-1", "live", "Home – Away", "League",
                "https://img.example.org/1.jpg", "http://img.example.org/1-wide.jpg", 0.25,
                Instant.parse("2026-12-10T19:30:00Z"), Instant.parse("2026-12-10T21:30:00Z"), "Sport", "yes", null));
    }

    @ParameterizedTest
    @CsvSource({"MOVIE, movie", "EPISODE, episode", "VIDEO, video", "LIVE_EVENT, live", "APP, app", "TRACK, other"})
    void everyKindHasItsWireName(ContentKind kind, String wire) {
        ContentItem item = new ContentItem("1", "tmdb", kind, "Title", null, null, List.of());

        assertThat(MacFeedWire.tile(tile(item), Playable.YES).kind()).isEqualTo(wire);
    }

    @ParameterizedTest
    @CsvSource(value = {"YES, yes, ", "START_PAGE, yes, startPage", "MAYBE, maybe, ", "NO, no, "}, nullValues = "")
    void aStartPageIsPlayableWithAHint(Playable playable, String wire, String hintKey) {
        MacFeedTile tile = MacFeedWire.tile(tile(item("tmdb", "1", "Title")), playable);

        assertThat(tile.playableHere()).isEqualTo(wire);
        assertThat(tile.hintKey()).isEqualTo(hintKey);
    }

    @Test
    void aTileTheMacCouldNeverNameOrShowIsLeftOut() {
        assertThat(MacFeedWire.tile(tile(item("Jellyfin", "1", "Title")), Playable.YES)).isNull();
        assertThat(MacFeedWire.tile(tile(item("source-with-a-name-longer-than-32", "1", "Title")), Playable.YES))
                .isNull();
        assertThat(MacFeedWire.tile(tile(item("tmdb", "", "Title")), Playable.YES)).isNull();
        assertThat(MacFeedWire.tile(tile(item("tmdb", "1".repeat(257), "Title")), Playable.YES)).isNull();
        assertThat(MacFeedWire.tile(tile(item("tmdb", "1", " ")), Playable.YES)).isNull();
        // 256 characters that each take two UTF-16 units are still 256.
        assertThat(MacFeedWire.tile(tile(item("tmdb", "😀".repeat(256), "Title")), Playable.YES)).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/sources/jellyfin/images/1/Primary", "https://user:secret@jf.local/1.jpg",
            "ftp://jf.local/1.jpg", "file:///tmp/1.jpg"})
    void onlyAnAbsoluteWebAddressWithoutUserInfoIsSentAsArtwork(String artwork) {
        FeedTile tile = new FeedTile(item("tmdb", "1", "Title"), null, URI.create(artwork), URI.create(artwork));

        MacFeedTile wire = MacFeedWire.tile(tile, Playable.YES);

        assertThat(wire.artwork()).isNull();
        assertThat(wire.backdrop()).isNull();
    }

    @Test
    void anAddressLongerThanTheProtocolAllowsIsLeftOut() {
        URI tooLong = URI.create("https://img.example.org/" + "a".repeat(2_048));

        assertThat(MacFeedWire.tile(new FeedTile(item("tmdb", "1", "Title"), null, tooLong, null), Playable.YES)
                .artwork()).isNull();
    }

    @Test
    void longTextIsCutByCharactersNeverInsideOne() {
        String emoji = "😀".repeat(150);
        ContentItem item = new ContentItem("1", "tmdb", ContentKind.MOVIE, emoji + emoji, emoji + emoji, null,
                List.of());

        MacFeedTile tile = MacFeedWire.tile(new FeedTile(item, "😀".repeat(70), null, null), Playable.YES);
        MacFeedRail row = MacFeedWire.rail(new FeedRail("tmdb", "popular", emoji, FeedRail.Status.FAILED, emoji + emoji,
                List.of()), any -> Playable.YES);

        assertThat(tile.title()).isEqualTo("😀".repeat(200));
        assertThat(tile.subtitle()).isEqualTo("😀".repeat(200));
        assertThat(tile.service()).isEqualTo("😀".repeat(64));
        assertThat(row.title()).isEqualTo("😀".repeat(100));
        assertThat(row.error()).isEqualTo("😀".repeat(200));
    }

    @Test
    void aRowNamesItsSourceItsStatusAndAnErrorOnlyWhenItHasOne() {
        MacFeedRail failed = MacFeedWire.rail(new FeedRail("youtube", "new", "New on YouTube", FeedRail.Status.FAILED,
                "YouTube did not answer.", List.of()), any -> Playable.YES);
        MacFeedRail untitled = MacFeedWire.rail(new FeedRail("Odd Source", "later", null, FeedRail.Status.LOADING,
                null, List.of()), any -> Playable.YES);

        assertThat(failed).isEqualTo(new MacFeedRail("youtube.new", "New on YouTube", "failed",
                "YouTube did not answer.", "youtube", List.of()));
        assertThat(untitled).isEqualTo(new MacFeedRail("Odd-Source.later", "later", "loading", null, null, List.of()));
    }

    @Test
    void atMostTwentyRowsOfFiftyTilesAndEachKeyOnce() {
        List<FeedTile> sixty = IntStream.range(0, 60).mapToObj(i -> tile(item("tmdb", "t" + i, "Title"))).toList();
        List<FeedRail> rails = new ArrayList<>();
        rails.add(rail("tmdb", "a/b", sixty));
        rails.add(rail("tmdb", "a-b", List.of())); // the same key as the first: left out
        IntStream.range(0, 30).forEach(i -> rails.add(rail("tmdb", "rail" + i, List.of())));

        List<MacFeedRail> wire = MacFeedWire.rails(rails, any -> Playable.YES);

        assertThat(wire).hasSize(MacFeedWire.MAX_RAILS);
        assertThat(wire.getFirst().items()).hasSize(MacFeedWire.MAX_TILES);
        assertThat(wire.get(0).key()).isEqualTo("tmdb.a-b");
        assertThat(wire.get(1).key()).isEqualTo("tmdb.rail0");
        assertThat(wire).extracting(MacFeedRail::key).doesNotHaveDuplicates();
    }

    @Test
    void aTileLeftOutDoesNotCountTowardsTheFifty() {
        List<FeedTile> tiles = new ArrayList<>();
        tiles.add(tile(item("tmdb", "", "No id")));
        IntStream.range(0, 50).forEach(i -> tiles.add(tile(item("tmdb", "t" + i, "Title"))));

        MacFeedRail wire = MacFeedWire.rail(rail("tmdb", "popular", tiles), any -> Playable.YES);

        assertThat(wire.items()).hasSize(50);
        assertThat(wire.items().getFirst().item()).isEqualTo("t0");
    }
}
