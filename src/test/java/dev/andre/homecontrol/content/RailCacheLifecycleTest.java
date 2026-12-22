package dev.andre.homecontrol.content;

import dev.andre.homecontrol.core.content.ContentSource;
import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.core.content.ContentSources;
import dev.andre.homecontrol.core.content.Rail;
import dev.andre.homecontrol.core.content.RailDescriptor;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.storage.StorageException;
import dev.andre.homecontrol.testsupport.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.EOFException;
import java.nio.file.AccessDeniedException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@ExtendWith(OutputCaptureExtension.class)
class RailCacheLifecycleTest {

    private static final Duration TICK = Duration.ofMillis(50);
    private static final Duration NO_TICKS = Duration.ofMillis(300);
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final MutableClock clock = MutableClock.at(Instant.parse("2026-09-16T09:00:00Z"));
    private final LifecycleSource source = new LifecycleSource();
    private final List<Object> events = new CopyOnWriteArrayList<>();
    private final ExecutorService fetches = Executors.newVirtualThreadPerTaskExecutor();
    private RailCache cache;

    @AfterEach
    void close() {
        if (cache != null) {
            cache.close();
        } else {
            fetches.shutdownNow();
        }
        if (source.fetchGate != null) {
            source.fetchGate.countDown();
        }
    }

    @Test
    void startingTheSchedulerLoadsRailsAndRefreshesThemWhenDue() {
        createCache(true);
        assertThat(cache.isRunning()).isFalse();

        cache.start();

        assertThat(cache.isRunning()).isTrue();
        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(cache.peek()).singleElement().satisfies(snapshot -> {
                assertThat(snapshot.status()).isEqualTo(RailStatus.READY);
                assertThat(snapshot.items()).extracting(ContentItem::id).containsExactly("item-1");
            });
        });

        clock.advance(Duration.ofMinutes(10));

        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(cache.peek()).singleElement().satisfies(snapshot -> {
                assertThat(snapshot.items()).extracting(ContentItem::id).containsExactly("item-2");
                assertThat(snapshot.fetchedAt()).isEqualTo(clock.instant());
            });
            assertThat(events).filteredOn(RailUpdatedEvent.class::isInstance)
                    .extracting(event -> ((RailUpdatedEvent) event).snapshot().status())
                    .containsExactly(RailStatus.LOADING, RailStatus.READY, RailStatus.READY, RailStatus.READY);
        });
    }

    @Test
    void aDisabledSchedulerStillAllowsPageReadsToLoadRails() {
        createCache(false);

        cache.start();

        assertThat(cache.isRunning()).isTrue();
        await().during(NO_TICKS).atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(cache.peek()).isEmpty();
            assertThat(events).isEmpty();
        });

        cache.snapshots();

        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(cache.peek()).singleElement()
                        .satisfies(snapshot -> assertThat(snapshot.status()).isEqualTo(RailStatus.READY)));
    }

    @Test
    void aFailedTickDoesNotPreventTheNextTickFromLoadingRails() {
        source.failNextDiscovery.set(true);
        createCache(true);

        cache.start();

        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(cache.peek()).singleElement().satisfies(snapshot -> {
                assertThat(snapshot.status()).isEqualTo(RailStatus.READY);
                assertThat(snapshot.items()).extracting(ContentItem::id).containsExactly("item-1");
            });
            assertThat(events).filteredOn(RailUpdatedEvent.class::isInstance)
                    .extracting(event -> ((RailUpdatedEvent) event).snapshot().status())
                    .containsExactly(RailStatus.LOADING, RailStatus.READY);
        });
    }

    /** Preferences whose store fails while {@code failure} is set; every tick reads them. */
    private static final class FailingPreferences implements RailPreferences {
        private final RailPreferences working = new RailCacheTest.StubPreferences();
        private final AtomicInteger reads = new AtomicInteger();
        private volatile RuntimeException failure;

        @Override
        public List<RailDescriptor> rails(List<ContentSource> sources) {
            reads.incrementAndGet();
            RuntimeException now = failure;
            if (now != null) {
                throw now;
            }
            return working.rails(sources);
        }

        @Override
        public Duration refreshInterval(ContentSource source) {
            return working.refreshInterval(source);
        }

        /** Until two more ticks have begun, so that the one between them has ended with this failure. */
        void failTwiceWith(RuntimeException next) {
            failure = next;
            int before = reads.get();
            await().atMost(TIMEOUT).until(() -> reads.get() >= before + 3);
        }
    }

    @Test
    void aStoreThatKeepsFailingIsLoggedOncePerFailureAndAgainWhenItComesBack(CapturedOutput output) {
        String unreadable = "Could not read source settings in sources.json; fix or delete it";
        FailingPreferences preferences = new FailingPreferences();
        preferences.failure = new StorageException(unreadable, new AccessDeniedException("sources.json"));
        createCache(true, preferences);
        cache.start();

        preferences.failTwiceWith(preferences.failure);
        preferences.failTwiceWith(new StorageException("source settings was written by a newer Home Control"));
        preferences.failTwiceWith(null);
        preferences.failTwiceWith(new StorageException(unreadable, new AccessDeniedException("sources.json")));
        // The store words both alike; only the cause tells a file that may not be read from one that is damaged.
        preferences.failTwiceWith(new StorageException(unreadable, new EOFException()));
        cache.stop();

        assertThat(output.getOut().lines().filter(line -> line.contains(" WARN "))).satisfiesExactly(
                first -> assertThat(first).endsWith("StorageException (AccessDeniedException): " + unreadable),
                other -> assertThat(other).endsWith(
                        "StorageException: source settings was written by a newer Home Control"),
                again -> assertThat(again).endsWith("StorageException (AccessDeniedException): " + unreadable),
                damaged -> assertThat(damaged).endsWith("StorageException (EOFException): " + unreadable));
        assertThat(output).as("the reason is enough for a file").doesNotContain("\tat ");
    }

    @Test
    void aTickThatFailsForAReasonNobodyForesawIsLoggedOnceWithItsStack(CapturedOutput output) {
        FailingPreferences preferences = new FailingPreferences();
        preferences.failure = new IllegalStateException("A bug");
        createCache(true, preferences);
        cache.start();

        preferences.failTwiceWith(preferences.failure);
        cache.stop();

        assertThat(output.getOut().lines().filter(line -> line.contains(" WARN "))).hasSize(1);
        assertThat(output.getOut().lines().filter(line -> line.equals("java.lang.IllegalStateException: A bug")))
                .hasSize(1);
        assertThat(output).contains("\tat ");
    }

    @Test
    void stoppingTheSchedulerPreventsLaterReconciliation() {
        createCache(true);
        cache.start();
        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(cache.peek()).singleElement()
                    .satisfies(snapshot -> assertThat(snapshot.status()).isEqualTo(RailStatus.READY));
            assertThat(events).filteredOn(RailUpdatedEvent.class::isInstance)
                    .extracting(event -> ((RailUpdatedEvent) event).snapshot().status())
                    .containsExactly(RailStatus.LOADING, RailStatus.READY);
        });

        cache.stop();
        // Let a tick already running when stop was called finish before changing the source.
        await().during(NO_TICKS).atMost(TIMEOUT).untilAsserted(() ->
                assertThat(cache.peek()).singleElement()
                        .satisfies(snapshot -> assertThat(snapshot.status()).isEqualTo(RailStatus.READY)));
        source.available = false;
        events.clear();

        assertThat(cache.isRunning()).isFalse();
        await().during(NO_TICKS).atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(cache.peek()).singleElement()
                    .satisfies(snapshot -> assertThat(snapshot.status()).isEqualTo(RailStatus.READY));
            assertThat(events).isEmpty();
        });
    }

    @Test
    void aStoppedCacheStartsAgainAndRefreshesRails() {
        createCache(true);
        cache.start();
        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(cache.peek()).singleElement()
                        .satisfies(snapshot -> assertThat(snapshot.status()).isEqualTo(RailStatus.READY)));

        cache.stop();
        cache.start();
        clock.advance(Duration.ofMinutes(10));

        assertThat(cache.isRunning()).isTrue();
        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(cache.peek()).singleElement().satisfies(snapshot ->
                        assertThat(snapshot.items()).extracting(ContentItem::id).containsExactly("item-2")));
    }

    @Test
    void stoppingLetsARunningLoadFinish() {
        source.fetchGate = new CountDownLatch(1);
        createCache(true);
        cache.start();
        await().atMost(TIMEOUT).until(() -> source.fetchStarted.getCount() == 0);

        cache.stop();
        source.fetchGate.countDown();

        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(cache.peek()).singleElement().satisfies(snapshot -> {
                    assertThat(snapshot.status()).isEqualTo(RailStatus.READY);
                    assertThat(snapshot.items()).extracting(ContentItem::id).containsExactly("item-1");
                }));
    }

    @Test
    void closingInterruptsAnActiveFetch() {
        source.fetchGate = new CountDownLatch(1);
        createCache(true);
        cache.start();
        await().atMost(TIMEOUT).until(() -> source.fetchStarted.getCount() == 0);

        cache.close();

        assertThat(cache.isRunning()).isFalse();
        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(cache.peek()).singleElement().satisfies(snapshot -> {
                assertThat(snapshot.status()).isEqualTo(RailStatus.FAILED);
                assertThat(snapshot.refreshing()).isFalse();
                assertThat(snapshot.error()).isEqualTo("Fetch interrupted");
            });
            assertThat(events).filteredOn(RailUpdatedEvent.class::isInstance)
                    .extracting(event -> ((RailUpdatedEvent) event).snapshot().status())
                    .containsExactly(RailStatus.LOADING, RailStatus.FAILED);
        });
    }

    private void createCache(boolean schedulerEnabled) {
        createCache(schedulerEnabled, new RailCacheTest.StubPreferences());
    }

    private void createCache(boolean schedulerEnabled, RailPreferences preferences) {
        ContentProperties properties = new ContentProperties(
                new ContentProperties.Rails(schedulerEnabled, TICK, Duration.ofMinutes(1), 1, Map.of()),
                new ContentProperties.Search(Duration.ofSeconds(8)), "de-DE", "DE");
        cache = new RailCache(new ContentSources(List.of(source)), preferences, events::add, clock, properties, fetches);
    }

    private final class LifecycleSource implements ContentSource {
        private final AtomicInteger fetchCount = new AtomicInteger();
        private final AtomicBoolean failNextDiscovery = new AtomicBoolean();
        private final CountDownLatch fetchStarted = new CountDownLatch(1);
        private volatile CountDownLatch fetchGate;
        private volatile boolean available = true;

        @Override public String id() { return "lifecycle"; }
        @Override public String displayName() { return "Lifecycle"; }
        @Override public boolean available() { return available; }
        @Override public List<RailDescriptor> rails() {
            if (failNextDiscovery.getAndSet(false)) {
                throw new IllegalStateException("Discovery failed once");
            }
            return List.of(new RailDescriptor(id(), "a", "Rail A"));
        }
        @Override public Rail rail(String railId) {
            fetchStarted.countDown();
            if (fetchGate != null) {
                try {
                    fetchGate.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    throw new ContentSourceException(ContentSourceException.Kind.UNREACHABLE, "Fetch interrupted");
                }
            }
            return new Rail(new RailDescriptor(id(), railId, "Rail A"),
                    List.of(new ContentItem("item-" + fetchCount.incrementAndGet(), id(), ContentKind.MOVIE,
                            "Item", null, null, List.of())), clock.instant());
        }
        @Override public Optional<ContentItem> item(String itemId) { return Optional.empty(); }
        @Override public Duration defaultRefreshInterval() { return Duration.ofMinutes(10); }
    }
}
