package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.core.content.Rail;
import dev.andre.homecontrol.core.content.RailDescriptor;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

class JellyfinContentSourceTest {

    private static final Instant NOW = Instant.parse("2026-09-16T09:00:00Z");

    private final JellyfinClient client = new JellyfinClient(new JellyfinProperties(true, Duration.ofSeconds(2),
            Duration.ofSeconds(5), 20, Duration.ofSeconds(30)));
    private final JellyfinSetupService setup = mock(JellyfinSetupService.class);
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final JellyfinContentSource source =
            new JellyfinContentSource(client, setup, new JellyfinProperties(true, Duration.ofSeconds(2),
            Duration.ofSeconds(5), 20, Duration.ofSeconds(30)), clock);
    private FakeJellyfinServer fake;

    @AfterEach
    void closeFake() {
        if (fake != null) {
            fake.close();
        }
    }

    private void connected() throws IOException {
        fake = new FakeJellyfinServer();
        given(setup.connection()).willReturn(Optional.of(
                new JellyfinConnection(fake.url(), "tok", "hc-test-device", FakeJellyfinServer.USER_ID)));
    }

    @Test
    void offersNoRailsUntilConnected() {
        given(setup.connection()).willReturn(Optional.empty());

        assertThat(source.available()).isFalse();
        assertThat(source.rails()).isEmpty();
    }

    @Test
    void offersFiveRailsInOrder() throws IOException {
        connected();

        List<RailDescriptor> rails = source.rails();

        assertThat(rails).extracting(RailDescriptor::id).containsExactly("resume", "next-up", "latest", "music-recent", "music-latest");
        assertThat(rails).extracting(RailDescriptor::title)
                .containsExactly("Continue watching", "Next up", "Latest in library", "Recently played music", "Latest music");
    }

    @Test
    void recentlyPlayedMusicAsksForPlayedTracks() throws IOException {
        connected();
        fake.respond("GET", "/Items", 200, "music-recent.json");

        Rail rail = source.rail("music-recent");

        assertThat(rail.items()).hasSize(2);
        ContentItem first = rail.items().getFirst();
        assertThat(first.kind()).isEqualTo(dev.andre.homecontrol.core.playback.ContentKind.TRACK);
        assertThat(first.title()).isEqualTo("Bunny Song");
        assertThat(first.subtitle()).isEqualTo("The Rabbits");
        assertThat(first.artwork()).hasToString("/sources/jellyfin/images/a1b0c2d3e4f5061728394a5b6c7d8e9f/Primary?tag=d4e5f6a7b8c9");
        assertThat(fake.last("GET", "/Items").query()).isEqualTo(Map.of(
                "userId", FakeJellyfinServer.USER_ID,
                "limit", "20",
                "includeItemTypes", "Audio",
                "recursive", "true",
                "filters", "IsPlayed",
                "sortBy", "DatePlayed",
                "sortOrder", "Descending",
                "enableUserData", "true",
                "enableImageTypes", "Primary,Thumb,Backdrop",
                "imageTypeLimit", "1"));
    }

    @Test
    void latestMusicAsksForUngroupedTracks() throws IOException {
        connected();
        fake.respond("GET", "/Items/Latest", 200, "music-latest.json");

        Rail rail = source.rail("music-latest");

        assertThat(rail.items()).hasSize(2);
        assertThat(rail.items().getFirst().title()).isEqualTo("Carrot Waltz");
        assertThat(fake.last("GET", "/Items/Latest").query()).containsEntry("includeItemTypes", "Audio")
                .containsEntry("groupItems", "false");
    }

    @Test
    void continueWatchingUsesTheResumeQuery() throws IOException {
        connected();
        fake.respond("GET", "/UserItems/Resume", 200, "resume.json");

        Rail rail = source.rail("resume");

        assertThat(rail.items()).hasSize(2);
        assertThat(rail.fetchedAt()).isEqualTo(NOW);
        FakeJellyfinServer.Recorded recorded = fake.last("GET", "/UserItems/Resume");
        assertThat(recorded.query()).isEqualTo(Map.of(
                "userId", FakeJellyfinServer.USER_ID,
                "limit", "20",
                "mediaTypes", "Video",
                "enableUserData", "true",
                "enableImageTypes", "Primary,Thumb,Backdrop",
                "imageTypeLimit", "1"));
        assertThat(recorded.header("authorization")).contains("Token=\"tok\"");
    }

    @Test
    void nextUpLeavesResumableEpisodesToContinueWatching() throws IOException {
        connected();
        fake.respond("GET", "/Shows/NextUp", 200, "next-up.json");

        source.rail("next-up");

        assertThat(fake.last("GET", "/Shows/NextUp").query()).containsEntry("enableResumable", "false");
    }

    @Test
    void latestAsksForDirectlyPlayableItems() throws IOException {
        connected();
        fake.respond("GET", "/Items/Latest", 200, "latest.json");

        Rail rail = source.rail("latest");

        assertThat(rail.items()).hasSize(2);
        FakeJellyfinServer.Recorded recorded = fake.last("GET", "/Items/Latest");
        assertThat(recorded.query()).containsEntry("includeItemTypes", "Movie,Episode")
                .containsEntry("groupItems", "false");
    }

    @Test
    void anUnknownRailIsRejected() throws IOException {
        connected();

        assertThatThrownBy(() -> source.rail("ghost")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void readsOneItem() throws IOException {
        connected();
        fake.respond("GET", "/Items/b1c2d3e4f5061728394a5b6c7d8e9f01", 200, "item-movie.json");
        fake.respondJson("GET", "/Items/e5d4c3b2a1f04938271605b4c3d2e1f0", 404, "{}");

        Optional<ContentItem> present = source.item("b1c2d3e4f5061728394a5b6c7d8e9f01");
        assertThat(present).isPresent();
        assertThat(present.orElseThrow().title()).isEqualTo("Big Buck Bunny");
        assertThat(fake.last("GET", "/Items/b1c2d3e4f5061728394a5b6c7d8e9f01").query())
                .containsEntry("userId", FakeJellyfinServer.USER_ID);

        assertThat(source.item("e5d4c3b2a1f04938271605b4c3d2e1f0")).isEmpty();

        assertThat(source.item("../x")).isEmpty();
        assertThat(fake.requests("GET", "/Items/../x")).isEmpty();
    }

    @Test
    void upstreamFailuresAreContentSourceExceptions() throws IOException {
        connected();
        fake.respondJson("GET", "/UserItems/Resume", 500, "{}");

        assertThatThrownBy(() -> source.rail("resume"))
                .isInstanceOf(ContentSourceException.class)
                .hasMessageContaining("answered HTTP 500");
    }

    @Test
    void isSearchable() {
        assertThat(source.searchable()).isTrue();
    }

    @Test
    void refreshesEveryFiveMinutes() {
        assertThat(source.defaultRefreshInterval()).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void searchesTheWholeLibraryWithTheDocumentedQuery() throws IOException {
        connected();
        fake.respond("GET", "/Items", 200, "search.json");

        List<ContentItem> results = source.search("bunny hop", 10);

        assertThat(results).extracting(ContentItem::title).containsExactly("Big Buck Bunny", "Meadow Tales", "Bunny Song");
        assertThat(results).extracting(item -> item.kind().name()).containsExactly("MOVIE", "EPISODE", "TRACK");
        assertThat(fake.last("GET", "/Items").query()).isEqualTo(Map.of(
                "userId", FakeJellyfinServer.USER_ID,
                "searchTerm", "bunny hop",
                "recursive", "true",
                "includeItemTypes", "Movie,Episode,Video,MusicVideo,Audio",
                "limit", "10",
                "enableUserData", "true",
                "enableImageTypes", "Primary,Thumb,Backdrop",
                "imageTypeLimit", "1"));
    }

    @Test
    void anItemLookupThatFailsForAnotherReasonIsReported() throws IOException {
        connected();
        fake.respondJson("GET", "/Items/b1c2d3e4f5061728394a5b6c7d8e9f01", 500, "{}");

        assertThatThrownBy(() -> source.item("b1c2d3e4f5061728394a5b6c7d8e9f01"))
                .isInstanceOf(ContentSourceException.class)
                .hasMessageContaining("answered HTTP 500");
    }

    @Test
    void withoutAConnectionNothingIsAsked() {
        given(setup.connection()).willReturn(Optional.empty());

        assertThatThrownBy(() -> source.item("b1c2d3e4f5061728394a5b6c7d8e9f01"))
                .isInstanceOf(JellyfinException.class).hasMessage("Jellyfin is not connected");
        assertThatThrownBy(() -> source.search("bunny", 10))
                .isInstanceOf(JellyfinException.class).hasMessage("Jellyfin is not connected");
    }

    private void deviceFacingAt(String deviceServerUrl) {
        given(setup.settings()).willReturn(Optional.of(new JellyfinSettings(URI.create("http://internal:8096"),
                URI.create(deviceServerUrl), "server", "nas", "10.11.2", "user-1", "user",
                JellyfinSettings.AuthMode.API_KEY, "hc", "F007D354", Map.of())));
    }

    private static ContentItem withArtwork(String id, ContentKind kind, String artwork) {
        return new ContentItem(id, "jellyfin", kind, "Title", null, artwork == null ? null : URI.create(artwork),
                List.of());
    }

    private static ContentItem withBackdrop(String id, String backdrop) {
        return new ContentItem(id, "jellyfin", ContentKind.MOVIE, "Title", null, null, List.of(), null, null, null,
                URI.create(backdrop));
    }

    @Test
    void aDeviceFetchesArtworkFromTheDeviceFacingAddressNotThroughThisApplication() {
        deviceFacingAt("https://nas.lan/jellyfin/");
        String id = "a1b2c3d4e5f60718293a4b5c6d7e8f90";

        assertThat(source.deviceArtwork(withArtwork(id, ContentKind.EPISODE,
                JellyfinItemMapper.IMAGE_PATH + id + "/Primary?tag=abc%2B1")))
                .contains(URI.create("https://nas.lan/jellyfin/Items/" + id + "/Images/Primary?tag=abc%2B1"));
        assertThat(source.deviceBackdrop(withBackdrop(id, JellyfinItemMapper.IMAGE_PATH + id + "/Backdrop?tag=d00d")))
                .contains(URI.create("https://nas.lan/jellyfin/Items/" + id + "/Images/Backdrop?tag=d00d"));
    }

    /** A device is named a film's backdrop only when Jellyfin has one: a named one it lacks would answer 404. */
    @Test
    void aFilmsBackdropIsNamedOnlyWhenJellyfinListsOne() throws IOException {
        connected();
        deviceFacingAt("http://nas.lan:8096");
        fake.respond("GET", "/UserItems/Resume", 200, "resume.json");
        fake.respond("GET", "/Items/Latest", 200, "latest.json");

        List<ContentItem> resume = source.rail("resume").items();
        ContentItem sintel = source.rail("latest").items().getFirst();

        assertThat(source.deviceBackdrop(resume.get(1))).as(resume.get(1).title()).contains(URI.create(
                "http://nas.lan:8096/Items/b1c2d3e4f5061728394a5b6c7d8e9f01/Images/Backdrop?tag=d00dd00dd00d"));
        assertThat(source.deviceBackdrop(sintel)).as(sintel.title()).isEmpty();
        assertThat(source.deviceBackdrop(resume.getFirst())).as("an episode").isEmpty();
    }

    @Test
    void onlyTheProxysOwnShapeIsTurnedIntoADeviceAddress() {
        deviceFacingAt("http://nas.lan:8096");
        String id = "a1b2c3d4e5f60718293a4b5c6d7e8f90";

        assertThat(source.deviceArtwork(withArtwork(id, ContentKind.MOVIE, null))).isEmpty();
        assertThat(source.deviceArtwork(withArtwork(id, ContentKind.MOVIE, "/elsewhere/" + id + "/Primary"))).isEmpty();
        assertThat(source.deviceArtwork(withArtwork(id, ContentKind.MOVIE,
                JellyfinItemMapper.IMAGE_PATH + id + "/Thumb"))).isEmpty();
        assertThat(source.deviceArtwork(withArtwork(id, ContentKind.MOVIE, "https://cdn.example.org/1.jpg"))).isEmpty();
        assertThat(source.deviceBackdrop(withArtwork(id, ContentKind.MOVIE, null))).as("none listed").isEmpty();
        assertThat(source.deviceBackdrop(withBackdrop(id, JellyfinItemMapper.IMAGE_PATH + id + "/Primary?tag=1")))
                .isEmpty();
        assertThat(source.deviceArtwork(withBackdrop(id, JellyfinItemMapper.IMAGE_PATH + id + "/Backdrop?tag=1")))
                .isEmpty();
    }

    @Test
    void withoutSettingsThereIsNoDeviceAddress() {
        given(setup.settings()).willReturn(Optional.empty());
        String id = "a1b2c3d4e5f60718293a4b5c6d7e8f90";

        assertThat(source.deviceArtwork(withArtwork(id, ContentKind.MOVIE,
                JellyfinItemMapper.IMAGE_PATH + id + "/Primary"))).isEmpty();
        assertThat(source.deviceBackdrop(withBackdrop(id, JellyfinItemMapper.IMAGE_PATH + id + "/Backdrop?tag=1")))
                .isEmpty();
    }
}
