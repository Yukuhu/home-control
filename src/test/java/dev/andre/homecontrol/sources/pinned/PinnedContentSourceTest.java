package dev.andre.homecontrol.sources.pinned;

import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.core.content.ContentSources;
import dev.andre.homecontrol.core.playback.CastLoads;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.core.playback.PlayableRef;
import dev.andre.homecontrol.core.playback.PlaybackPlanner;
import dev.andre.homecontrol.core.playback.Route;
import dev.andre.homecontrol.core.playback.RouteStrategies;
import dev.andre.homecontrol.storage.StorageException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class PinnedContentSourceTest {

    @TempDir
    Path dir;

    PinnedShortcuts shortcuts;
    PinnedContentSource source;

    @SuppressWarnings("unchecked")
    private static ObjectProvider<ContentSources> noSources() {
        return mock(ObjectProvider.class);
    }

    @BeforeEach
    void setUp() {
        JsonFilePinStore store = new JsonFilePinStore(dir.resolve("pinned.json"));
        shortcuts = new PinnedShortcuts(store, new PinnedProperties(true, 200), mock(org.springframework.context.ApplicationEventPublisher.class),
                Clock.fixed(Instant.parse("2026-09-16T10:00:00Z"), ZoneOffset.UTC), new SecureRandom(), noSources());
        source = new PinnedContentSource(shortcuts);
    }

    @Test
    void isUnavailableWithoutPins() {
        assertThat(source.available()).isFalse();
        assertThat(source.rails()).isEmpty();
    }

    /**
     * A damaged or newer pinned.json says so on the Pinned rail, where its owner sees it, instead of failing the
     * dashboard, the setup page, search and TMDB; and it is never written over.
     */
    @Test
    void aDamagedPinsFileShowsItsProblemOnThePinnedRailAndIsLeftAlone() throws Exception {
        Path file = dir.resolve("pinned.json");
        Files.writeString(file, "{ not json");

        assertThat(source.available()).isTrue();
        assertThat(source.rails()).containsExactly(
                new dev.andre.homecontrol.core.content.RailDescriptor("pinned", "pinned", "Pinned"));
        assertThatThrownBy(() -> source.rail("pinned")).isInstanceOf(ContentSourceException.class)
                .hasMessageContaining("pinned.json").hasMessageContaining("fix or delete it");
        assertThat(source.search("any", 10)).isEmpty();
        assertThat(shortcuts.all()).isEmpty();
        assertThat(shortcuts.linkFor("tmdb", "movie-1")).isEmpty();
        assertThat(shortcuts.problem()).hasValueSatisfying(problem -> assertThat(problem).contains("fix or delete it"));

        assertThatThrownBy(() -> shortcuts.add("https://www.netflix.com/title/1", "Stranger Things"))
                .isInstanceOf(StorageException.class);
        assertThat(Files.readString(file)).isEqualTo("{ not json");
    }

    @Test
    void offersOnePinnedRailInPinOrder() {
        shortcuts.add("https://www.netflix.com/title/1", "Stranger Things");
        shortcuts.add("https://www.dazn.com/de-DE/home", "DAZN");

        assertThat(source.rails()).containsExactly(
                new dev.andre.homecontrol.core.content.RailDescriptor("pinned", "pinned", "Pinned"));

        var rail = source.rail("pinned");
        assertThat(rail.items()).extracting(ContentItem::title).containsExactly("Stranger Things", "DAZN");
        assertThat(rail.items()).allSatisfy(item -> {
            assertThat(item.sourceId()).isEqualTo("pinned");
            assertThat(item.playables()).singleElement().isInstanceOf(PlayableRef.AppLink.class);
        });

        assertThatThrownBy(() -> source.rail("x")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void readsAnItemById() {
        Pin pin = shortcuts.add("https://www.netflix.com/title/1", "Stranger Things");

        assertThat(source.item(pin.id())).isPresent();
        assertThat(source.item("p-ffffffffffff")).isEmpty();
    }

    @Test
    void searchesTitlesLocally() {
        shortcuts.add("https://www.netflix.com/title/1", "Stranger Things");
        shortcuts.add("https://www.netflix.com/title/2", "The Boys");

        assertThat(source.searchable()).isTrue();
        assertThat(source.search("str", 10)).extracting(ContentItem::title).containsExactly("Stranger Things");
    }

    @Test
    void refreshesDaily() {
        assertThat(source.defaultRefreshInterval()).isEqualTo(Duration.ofHours(24));
    }

    @Test
    void pinsCarryCanonicalLinks() {
        JsonFilePinStore store = new JsonFilePinStore(dir.resolve("pinned.json"));
        store.save(List.of(new Pin("p-aaaaaaaaaaaa",
                URI.create("https://www.netflix.com/de/title/80057281?s=a"), "netflix", "Matrix", null, null,
                ContentKind.VIDEO, null, Instant.parse("2026-09-16T10:00:00Z"))));
        PinnedShortcuts freshShortcuts = new PinnedShortcuts(store, new PinnedProperties(true, 200),
                mock(org.springframework.context.ApplicationEventPublisher.class),
                Clock.fixed(Instant.parse("2026-09-16T10:00:00Z"), ZoneOffset.UTC), new SecureRandom(), noSources());
        PinnedContentSource freshSource = new PinnedContentSource(freshShortcuts);

        ContentItem item = freshSource.item("p-aaaaaaaaaaaa").orElseThrow();

        assertThat(item.playables()).containsExactly(
                new PlayableRef.AppLink(URI.create("https://www.netflix.com/title/80057281"), "netflix"));
    }

    @Test
    void aPinnedAudioLinkIsATrackWithItsStream() {
        URI radio = URI.create("https://radio.example/live.mp3");
        Pin pin = shortcuts.add(radio.toString(), "Radio");

        ContentItem item = source.item(pin.id()).orElseThrow();

        assertThat(item.playables()).containsExactly(
                new PlayableRef.AppLink(radio, "web"), new PlayableRef.StreamUrl(radio, "audio/mpeg"));
        assertThat(item.kind()).isEqualTo(ContentKind.TRACK);
        assertThat(source.rail("pinned").items()).containsExactly(item);
        assertThat(source.search("radio", 10)).containsExactly(item);
    }

    @Test
    void aPinnedAudioLinkPlaysOnSpeakersAndCastReceivers() {
        Pin pin = shortcuts.add("https://radio.example/live.mp3", "Radio");
        ContentItem item = source.item(pin.id()).orElseThrow();
        URI stream = URI.create("https://radio.example/live.mp3");

        assertThat(routes(item, Capability.LOCAL_AUDIO_SINK)).containsExactly(
                new Route.PlayLocally(stream, "audio/mpeg", "Radio", "radio.example"));
        assertThat(routes(item, Capability.MEDIA_RENDERER)).containsExactly(
                new Route.Render(stream, "audio/mpeg", "Radio", "radio.example"));
        assertThat(routes(item, Capability.CAST_RECEIVER)).containsExactly(
                new Route.Cast(CastLoads.DEFAULT_MEDIA_RECEIVER,
                        CastLoads.defaultMediaReceiver(new PlayableRef.StreamUrl(stream, "audio/mpeg"), "Radio")));
        assertThat(routes(item, Capability.APP_LINK)).containsExactly(new Route.OpenAppLink(stream, "web"));
    }

    private static List<Route> routes(ContentItem item, Capability capability) {
        return new PlaybackPlanner(RouteStrategies.core()).plan(item, EnumSet.of(capability)).routes();
    }

    /** Pins saved before the kind followed the link say VIDEO, unless they stand for a title: then they say its kind. */
    @Test
    void aStoredPinKeepsTheKindOfTheTitleItStandsFor() {
        assertThat(itemOf("https://radio.example/match.mp3", ContentKind.VIDEO, null).kind())
                .isEqualTo(ContentKind.TRACK);
        assertThat(itemOf("https://radio.example/match.mp3", ContentKind.LIVE_EVENT, "sports/tsdb:1").kind())
                .isEqualTo(ContentKind.LIVE_EVENT);
        assertThat(itemOf("https://media.example/film.mp4", ContentKind.MOVIE, "tmdb/movie-1").kind())
                .isEqualTo(ContentKind.MOVIE);
        assertThat(itemOf("https://media.example/episode.mp3", ContentKind.VIDEO, "tmdb/tv-66732").kind())
                .as("a TV series is a VIDEO").isEqualTo(ContentKind.VIDEO);
    }

    private static ContentItem itemOf(String url, ContentKind stored, String upgradeOf) {
        return PinnedContentSource.toItem(new Pin("p-aaaaaaaaaaaa", URI.create(url), "web", "Title", null, null,
                stored, upgradeOf, Instant.parse("2026-09-16T10:00:00Z")));
    }
}
