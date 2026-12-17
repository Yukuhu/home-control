package dev.andre.homecontrol.content;

import dev.andre.homecontrol.core.content.ContentSource;
import dev.andre.homecontrol.core.content.ContentSources;
import dev.andre.homecontrol.core.content.FeedRail;
import dev.andre.homecontrol.core.content.FeedTile;
import dev.andre.homecontrol.core.content.HomeFeed;
import dev.andre.homecontrol.core.content.Rail;
import dev.andre.homecontrol.core.content.RailDescriptor;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.core.playback.PlayableRef;
import dev.andre.homecontrol.core.playback.ServiceLinks;
import dev.andre.homecontrol.testsupport.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class RailCacheHomeFeedTest {

    private static final URI FILM_TITLE = URI.create("https://www.netflix.com/title/80100172");

    /** One rail of two films: one opens in Netflix with web artwork, one has only this application's artwork. */
    static final class FilmsSource implements ContentSource {
        volatile RuntimeException failure;

        @Override public String id() { return "films"; }
        @Override public String displayName() { return "Films"; }
        @Override public List<RailDescriptor> rails() { return List.of(new RailDescriptor("films", "popular", "Popular")); }
        @Override public Rail rail(String railId) {
            if (failure != null) {
                throw failure;
            }
            return new Rail(new RailDescriptor("films", railId, "Popular"), List.of(
                    new ContentItem("1", "films", ContentKind.MOVIE, "On Netflix", null,
                            URI.create("https://img.example.org/1.jpg"),
                            List.of(new PlayableRef.AppLink(FILM_TITLE, ServiceLinks.NETFLIX))),
                    new ContentItem("2", "films", ContentKind.MOVIE, "Elsewhere", null,
                            URI.create("/sources/films/images/2"), List.of())), Instant.EPOCH);
        }
        @Override public Optional<ContentItem> item(String itemId) { return Optional.empty(); }
        @Override public Duration defaultRefreshInterval() { return Duration.ofMinutes(10); }
    }

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-10T09:00:00Z"), ZoneOffset.UTC);
    private final FilmsSource source = new FilmsSource();
    private final RailCacheTest.ManualExecutor executor = new RailCacheTest.ManualExecutor();
    private final AtomicReference<RailCacheHomeFeed> listening = new AtomicReference<>();
    /** Delivers the cache's events as Spring would, to the feed under test. */
    private final ApplicationEventPublisher events = event -> {
        switch (event) {
            case RailsChangedEvent changed -> listening.get().onRailsChanged(changed);
            case RailUpdatedEvent updated -> listening.get().onRailUpdated(updated);
            default -> {
                // The feed listens to no other event.
            }
        }
    };
    private final ContentSources sources = new ContentSources(List.of(source));
    private final RailCache cache = new RailCache(sources, new RailCacheTest.StubPreferences(), events, clock,
            new ContentProperties(new ContentProperties.Rails(false, Duration.ofSeconds(15), Duration.ofMinutes(1), 4,
                    Map.of()), new ContentProperties.Search(Duration.ofSeconds(8)), "de-DE", "DE"), executor);
    private final RailCacheHomeFeed feed = new RailCacheHomeFeed(cache, sources);
    private final List<HomeFeed.Change> changes = new CopyOnWriteArrayList<>();

    {
        listening.set(feed);
    }

    @AfterEach
    void stop() {
        cache.stop();
    }

    @Test
    void theRowsAreTheDashboardsLoadingFirstThenReadyWithTheirTiles() {
        FeedRail loading = feed.snapshot().rails().getFirst();
        assertThat(loading.status()).isEqualTo(FeedRail.Status.LOADING);
        assertThat(loading.tiles()).isEmpty();

        executor.runAll();

        FeedRail ready = feed.snapshot().rails().getFirst();
        assertThat(ready.sourceId()).isEqualTo("films");
        assertThat(ready.railId()).isEqualTo("popular");
        assertThat(ready.title()).isEqualTo("Popular");
        assertThat(ready.status()).isEqualTo(FeedRail.Status.READY);
        assertThat(ready.error()).isNull();
        assertThat(ready.tiles()).extracting(FeedTile::service).containsExactly("Netflix", "Films");
        assertThat(ready.tiles()).extracting(FeedTile::artwork)
                .containsExactly(URI.create("https://img.example.org/1.jpg"), null);
        assertThat(ready.tiles()).extracting(FeedTile::backdrop).containsOnlyNulls();
    }

    @Test
    void aFailedRowSaysWhy() {
        source.failure = new IllegalStateException("The films service did not answer");
        feed.snapshot();

        executor.runAll();

        FeedRail failed = feed.snapshot().rails().getFirst();
        assertThat(failed.status()).isEqualTo(FeedRail.Status.FAILED);
        assertThat(failed.error()).isNotBlank();
    }

    @Test
    void findsATileOfTheCurrentRowsByItsIdsWithoutLoadingAnything() {
        assertThat(feed.item("films", "1")).isEmpty();
        assertThat(executor.queued).as("item() never starts a load").isEmpty();

        feed.snapshot();
        executor.runAll();

        assertThat(feed.item("films", "1")).get().extracting(ContentItem::title).isEqualTo("On Netflix");
        assertThat(feed.item("films", "3")).isEmpty();
        assertThat(feed.item("other", "1")).isEmpty();
    }

    @Test
    void refreshLoadsARowAgainOnlyWhenThereIsOne() {
        feed.snapshot();
        executor.runAll();

        assertThat(feed.refresh("films", "popular")).isTrue();
        assertThat(executor.queued).hasSize(1);
        assertThat(feed.refresh("films", "later")).isFalse();
    }

    @Test
    void tellsANewListOfRowsAndEachChangedRowUntilTheSubscriptionCloses() {
        HomeFeed.Subscription subscription = feed.subscribe(changes::add);

        feed.snapshot();
        executor.runAll();

        assertThat(changes.getFirst()).isEqualTo(new HomeFeed.Change.Rails(2));
        assertThat(feed.snapshot().version()).isEqualTo(2);
        HomeFeed.Change last = changes.getLast();
        assertThat(last).isInstanceOf(HomeFeed.Change.Rail.class);
        assertThat(((HomeFeed.Change.Rail) last).version()).isEqualTo(2);
        assertThat(((HomeFeed.Change.Rail) last).rail()).isEqualTo(feed.snapshot().rails().getFirst());

        subscription.close();
        int heard = changes.size();
        cache.invalidateSource("films");

        assertThat(changes).hasSize(heard);
    }

    @Test
    void aListenerThatFailsDoesNotKeepTheOthersFromHearing() {
        feed.subscribe(change -> {
            throw new IllegalStateException("a broken listener");
        });
        feed.subscribe(changes::add);

        feed.snapshot();

        assertThat(changes).isNotEmpty();
    }
}
