package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class JellyfinItemMapperTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static JsonNode fixture(String name) {
        return MAPPER.readTree(FakeJellyfinServer.fixture(name));
    }

    @Test
    void mapsAResumableEpisode() {
        ContentItem item = JellyfinItemMapper.toItems(fixture("resume.json").path("Items")).getFirst();

        assertThat(item.id()).isEqualTo("3f2a9c1e7b6d4e5f8a9b0c1d2e3f4a5b");
        assertThat(item.sourceId()).isEqualTo("jellyfin");
        assertThat(item.kind()).isEqualTo(ContentKind.EPISODE);
        assertThat(item.title()).isEqualTo("Northern Lights");
        assertThat(item.subtitle()).isEqualTo("S2:E5 · The Long Night");
        assertThat(item.artwork()).isEqualTo(URI.create("/sources/jellyfin/images/3f2a9c1e7b6d4e5f8a9b0c1d2e3f4a5b/Primary?tag=1a2b3c4d5e6f"));
        assertThat(item.progress()).isEqualTo(0.425);
        assertThat(item.playables()).containsExactly(new JellyfinPlayable.Item(
                "4e1a2b3c4d5e4f60718293a4b5c6d7e8", "3f2a9c1e7b6d4e5f8a9b0c1d2e3f4a5b", 6_120_000_000L));
    }

    @Test
    void mapsAMovieWithItsYearAndComputesProgressFromTicks() {
        ContentItem item = JellyfinItemMapper.toItems(fixture("resume.json").path("Items")).get(1);

        assertThat(item.kind()).isEqualTo(ContentKind.MOVIE);
        assertThat(item.title()).isEqualTo("Big Buck Bunny");
        assertThat(item.subtitle()).isEqualTo("2008");
        assertThat(item.progress()).isEqualTo(0.25);
    }

    @Test
    void aFilmHasABackdropOnlyWhenJellyfinListsOneAndAnEpisodeNeverHasItsSeriesOne() {
        List<ContentItem> resume = JellyfinItemMapper.toItems(fixture("resume.json").path("Items"));
        ContentItem sintel = JellyfinItemMapper.toItems(fixture("latest.json")).getFirst();

        assertThat(resume.get(1).backdrop()).isEqualTo(URI.create(
                "/sources/jellyfin/images/b1c2d3e4f5061728394a5b6c7d8e9f01/Backdrop?tag=d00dd00dd00d"));
        assertThat(sintel.kind()).isEqualTo(ContentKind.MOVIE);
        assertThat(sintel.backdrop()).as("a film without a backdrop").isNull();
        assertThat(resume.getFirst().backdrop()).as("an episode, whose series has one").isNull();
        assertThat(item("{\"Id\":\"../x\",\"Type\":\"Movie\",\"BackdropImageTags\":[\"d00d\"]}").backdrop())
                .as("no Jellyfin id").isNull();
        assertThat(item("{\"Id\":\"b1c2d3e4f5061728394a5b6c7d8e9f01\",\"Type\":\"Movie\","
                + "\"BackdropImageTags\":\"d00d\"}").backdrop()).as("tags that are no list").isNull();
    }

    @Test
    void fallsBackToTheSeriesPosterAndHasNoProgressWhenUnstarted() {
        ContentItem item = JellyfinItemMapper.toItems(fixture("next-up.json").path("Items")).getFirst();

        assertThat(item.artwork()).isEqualTo(URI.create("/sources/jellyfin/images/7c6b5a4f3e2d1c0b9a8f7e6d5c4b3a29/Primary?tag=b8a7c6d5e4f3"));
        assertThat(item.progress()).isNull();
        assertThat(item.playables()).singleElement().extracting(ref -> ((JellyfinPlayable.Item) ref).resumeTicks()).isEqualTo(0L);
    }

    @Test
    void skipsFoldersAndPlayedItemsHaveNoProgress() {
        List<ContentItem> latest = JellyfinItemMapper.toItems(fixture("latest.json"));

        assertThat(latest).extracting(ContentItem::title).containsExactly("Sintel", "Harbour Town");
        assertThat(latest.get(1).subtitle()).isEqualTo("S1:E1 · Pilot");
        assertThat(latest.get(1).progress()).isNull();
    }

    /** A rail asks for playable items only; what a search finds may be a series, which plays an episode of its own. */
    @Test
    void aSeriesIsMappedOnlyWhereItIsAskedFor() {
        JsonNode found = fixture("search-series.json").path("Items");

        assertThat(JellyfinItemMapper.toItems(found)).isEmpty();
        assertThat(JellyfinItemMapper.toSeriesItems(found)).singleElement().satisfies(series -> {
            assertThat(series.title()).isEqualTo("Northern Lights");
            assertThat(series.playables()).containsExactly(new JellyfinPlayable.Series(
                    FakeJellyfinServer.SERVER_ID, "7c6b5a4f3e2d1c0b9a8f7e6d5c4b3a29"));
        });
        assertThat(JellyfinItemMapper.toSeriesItems(fixture("latest.json"))).extracting(ContentItem::subtitle)
                .containsExactly("TV series");
    }

    @Test
    void otherFoldersAndASeriesWithoutAnIdAreLeftOut() {
        for (String type : new String[] {"Season", "MusicAlbum", "MusicArtist", "BoxSet"}) {
            assertThat(JellyfinItemMapper.toItemOrSeries(MAPPER.readTree(
                    "{\"Id\":\"f1\",\"Name\":\"Folder\",\"IsFolder\":true,\"Type\":\"" + type + "\"}"))).as(type).isEmpty();
        }
        assertThat(JellyfinItemMapper.toItemOrSeries(MAPPER.readTree(
                "{\"Name\":\"No id\",\"IsFolder\":true,\"Type\":\"Series\"}"))).isEmpty();
    }

    @Test
    void aTrackShowsItsArtistsAndAlbumArt() {
        JsonNode track = MAPPER.readTree("""
                {"Id":"c0ffee00c0ffee00c0ffee00c0ffee01","ServerId":"s","Name":"Bunny Song","Type":"Audio",
                 "MediaType":"Audio","Artists":["The Rabbits","Hare"],
                 "AlbumId":"a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1","AlbumPrimaryImageTag":"77aa","ImageTags":{}}
                """);

        ContentItem item = JellyfinItemMapper.toItem(track).orElseThrow();

        assertThat(item.kind()).isEqualTo(ContentKind.TRACK);
        assertThat(item.title()).isEqualTo("Bunny Song");
        assertThat(item.subtitle()).isEqualTo("The Rabbits, Hare");
        assertThat(item.artwork()).isEqualTo(URI.create("/sources/jellyfin/images/a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1/Primary?tag=77aa"));
    }

    @Test
    void whatPlaysIsNamedWithTheSeriesOfAnEpisodeAndTheArtistsOfATrack() {
        JsonNode episode = MAPPER.readTree("""
                {"Type":"Episode","Name":"Pilot","SeriesName":"Severance","ParentIndexNumber":1,"IndexNumber":1}
                """);
        JsonNode track = MAPPER.readTree("""
                {"Type":"Audio","Name":"Bunny Song","Artists":["The Rabbits","Hare"]}
                """);
        JsonNode movie = MAPPER.readTree("""
                {"Type":"Movie","Name":"Big Buck Bunny","ProductionYear":2008}
                """);

        assertThat(JellyfinItemMapper.playingTitle(episode)).isEqualTo("Severance · S1:E1 · Pilot");
        assertThat(JellyfinItemMapper.playingTitle(track)).isEqualTo("The Rabbits, Hare · Bunny Song");
        assertThat(JellyfinItemMapper.playingTitle(movie)).isEqualTo("Big Buck Bunny");
    }

    @Test
    void anItemWithoutIdIsSkipped() {
        JsonNode noId = MAPPER.readTree("{\"Name\":\"Ghost\",\"Type\":\"Movie\"}");

        Optional<ContentItem> item = JellyfinItemMapper.toItem(noId);

        assertThat(item).isEmpty();
    }

    private static ContentItem item(String json) {
        return JellyfinItemMapper.toItem(MAPPER.readTree(json)).orElseThrow();
    }

    @Test
    void anIdThatIsNoJellyfinIdGetsNoArtworkAndSparesTheItem() {
        for (String id : new String[] {"../../setup", "has space", "a\"quote", "x?y"}) {
            String json = "{\"Id\":\"ok1\",\"Type\":\"Episode\",\"Name\":\"Pilot\",\"ImageTags\":{},"
                    + "\"SeriesId\":" + MAPPER.writeValueAsString(id) + ",\"SeriesPrimaryImageTag\":\"t1\"}";

            assertThat(item(json).artwork()).as(id).isNull();
        }
    }

    @Test
    void aVideoWithoutAYearOrPictureHasNoSubtitleOrArtwork() {
        ContentItem video = item("{\"Id\":\"v1\",\"Type\":\"Video\",\"Name\":\"Clip\",\"SeriesId\":\"s1\"}");

        assertThat(video.kind()).isEqualTo(ContentKind.VIDEO);
        assertThat(video.title()).isEqualTo("Clip");
        assertThat(video.subtitle()).isNull();
        assertThat(video.artwork()).as("a series id without its tag is no picture").isNull();
        assertThat(video.progress()).isNull();
    }

    @Test
    void aTrackWithoutArtistsFallsBackToItsAlbumArtist() {
        String json = "{\"Id\":\"t1\",\"Type\":\"Audio\",\"Name\":\"Song\",\"Artists\":[\" \",\"\"],\"AlbumArtist\":\"Band\"}";

        assertThat(item(json).subtitle()).isEqualTo("Band");
        assertThat(JellyfinItemMapper.playingTitle(MAPPER.readTree(json))).isEqualTo("Band · Song");
    }

    @Test
    void aTrackWithNoArtistAtAllIsNamedByItsTitleAlone() {
        String json = "{\"Id\":\"t1\",\"Type\":\"Audio\",\"Name\":\"Song\"}";

        assertThat(item(json).subtitle()).isNull();
        assertThat(JellyfinItemMapper.playingTitle(MAPPER.readTree(json))).isEqualTo("Song");
    }

    @Test
    void anEpisodeIsNamedByWhatItHas() {
        assertThat(JellyfinItemMapper.playingTitle(MAPPER.readTree("{\"Type\":\"Episode\",\"SeriesName\":\"Show\"}")))
                .isEqualTo("Show");
        assertThat(JellyfinItemMapper.playingTitle(MAPPER.readTree(
                "{\"Type\":\"Episode\",\"IndexNumber\":2,\"ParentIndexNumber\":1}"))).isEqualTo("S1:E2");
        assertThat(JellyfinItemMapper.playingTitle(MAPPER.readTree("{\"Type\":\"Episode\",\"IndexNumber\":7}")))
                .isEqualTo("E7");
        assertThat(JellyfinItemMapper.playingTitle(MAPPER.readTree("{\"Type\":\"Episode\"}"))).isEmpty();
    }

    @Test
    void progressIsCappedAtTheEndAndNeedsARuntimeToComputeFromTicks() {
        assertThat(item("{\"Id\":\"m1\",\"Type\":\"Movie\",\"UserData\":{\"PlayedPercentage\":120}}").progress())
                .isEqualTo(1.0);
        assertThat(item("{\"Id\":\"m1\",\"Type\":\"Movie\",\"UserData\":{\"PlaybackPositionTicks\":500}}").progress())
                .isNull();
        assertThat(item("{\"Id\":\"m1\",\"Type\":\"Movie\",\"RunTimeTicks\":100,"
                + "\"UserData\":{\"PlaybackPositionTicks\":500}}").progress()).isEqualTo(1.0);
    }
}
