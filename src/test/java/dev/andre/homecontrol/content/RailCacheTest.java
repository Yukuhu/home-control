package dev.andre.homecontrol.content;

import dev.andre.homecontrol.core.content.ContentSource;
import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.core.content.ContentSources;
import dev.andre.homecontrol.core.content.Rail;
import dev.andre.homecontrol.core.content.RailDescriptor;
import dev.andre.homecontrol.core.content.ContentChangedEvent;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.testsupport.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

@ExtendWith(OutputCaptureExtension.class)
class RailCacheTest {

    /** Runs tasks only when told to, so "in flight" is observable. */
    static final class ManualExecutor extends AbstractExecutorService {
        final List<Runnable> queued = new ArrayList<>();
        @Override public void execute(Runnable command) { queued.add(command); }
        void runAll() { List<Runnable> now = new ArrayList<>(queued); queued.clear(); now.forEach(Runnable::run); }
        @Override public void shutdown() { /* nothing runs in the background, so there is nothing to stop */ }
        @Override public List<Runnable> shutdownNow() { return List.of(); }
        @Override public boolean isShutdown() { return false; }
        @Override public boolean isTerminated() { return false; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
    }

    static final class StubSource implements ContentSource {
        final AtomicInteger calls = new AtomicInteger();
        volatile RuntimeException failure;
        volatile boolean available = true;
        /** Offers a third rail, c, as a choice the household made would. */
        volatile boolean offersC;
        /** Runs once, while the next load is under way. */
        final AtomicReference<Runnable> duringLoad = new AtomicReference<>();
        /** What every load finds when set; otherwise each load finds a new item. */
        volatile List<ContentItem> items;
        final Clock clock;
        StubSource(Clock clock) { this.clock = clock; }
        @Override public String id() { return "stub"; }
        @Override public String displayName() { return "Stub"; }
        @Override public boolean available() { return available; }
        @Override public List<RailDescriptor> rails() {
            if (!available) {
                return List.of();
            }
            List<RailDescriptor> offered = new ArrayList<>(
                    List.of(new RailDescriptor("stub", "a", "Rail A"), new RailDescriptor("stub", "b", "Rail B")));
            if (offersC) {
                offered.add(new RailDescriptor("stub", "c", "Rail C"));
            }
            return offered;
        }
        @Override public Rail rail(String railId) {
            calls.incrementAndGet();
            Optional.ofNullable(duringLoad.getAndSet(null)).ifPresent(Runnable::run);
            if (failure != null) throw failure;
            List<ContentItem> found = items != null ? items
                    : List.of(new ContentItem("i-" + calls.get(), "stub", ContentKind.MOVIE, "Item", null, null, List.of()));
            return new Rail(new RailDescriptor("stub", railId, "Rail " + railId), found, clock.instant());
        }
        @Override public Optional<ContentItem> item(String itemId) { return Optional.empty(); }
        @Override public Duration defaultRefreshInterval() { return Duration.ofMinutes(10); }
    }

    /** A named stub with one rail, whose availability and id can be flipped by the test. */
    static final class NamedStubSource implements ContentSource {
        final String id;
        final String railId;
        final AtomicInteger calls = new AtomicInteger();
        volatile boolean available;
        final Clock clock;
        NamedStubSource(String id, String railId, boolean available, Clock clock) {
            this.id = id;
            this.railId = railId;
            this.available = available;
            this.clock = clock;
        }
        @Override public String id() { return id; }
        @Override public String displayName() { return id; }
        @Override public boolean available() { return available; }
        @Override public List<RailDescriptor> rails() {
            return available ? List.of(new RailDescriptor(id, railId, railId)) : List.of();
        }
        @Override public Rail rail(String requestedRailId) {
            calls.incrementAndGet();
            return new Rail(new RailDescriptor(id, requestedRailId, requestedRailId),
                    List.of(new ContentItem("i-" + id + "-" + calls.get(), id, ContentKind.MOVIE, "Item", null, null, List.of())),
                    clock.instant());
        }
        @Override public Optional<ContentItem> item(String itemId) { return Optional.empty(); }
        @Override public Duration defaultRefreshInterval() { return Duration.ofMinutes(10); }
    }

    /** Every rail of every available source in bean order, like the real default, but with order/interval knobs. */
    static final class StubPreferences implements RailPreferences {
        List<String> order = List.of();
        final Map<String, Duration> intervals = new HashMap<>();

        @Override
        public List<RailDescriptor> rails(List<ContentSource> sources) {
            List<RailDescriptor> natural = sources.stream().filter(ContentSource::available)
                    .flatMap(s -> s.rails().stream()).toList();
            if (order.isEmpty()) {
                return natural;
            }
            Map<String, RailDescriptor> byKey = new LinkedHashMap<>();
            natural.forEach(d -> byKey.put(RailSnapshot.key(d), d));
            List<RailDescriptor> ordered = new ArrayList<>();
            order.forEach(key -> {
                RailDescriptor d = byKey.remove(key);
                if (d != null) {
                    ordered.add(d);
                }
            });
            ordered.addAll(byKey.values());
            return ordered;
        }

        @Override
        public Duration refreshInterval(ContentSource source) {
            return intervals.getOrDefault(source.id(), source.defaultRefreshInterval());
        }
    }

    final MutableClock clock = new MutableClock(Instant.parse("2026-09-16T09:00:00Z"), ZoneOffset.UTC);
    final StubSource source = new StubSource(clock);
    final ManualExecutor executor = new ManualExecutor();
    final List<Object> events = new CopyOnWriteArrayList<>();
    final ContentProperties properties = new ContentProperties(
            new ContentProperties.Rails(false, Duration.ofSeconds(15), Duration.ofMinutes(1), 4, Map.of()),
            new ContentProperties.Search(Duration.ofSeconds(8)), "de-DE", "DE");
    final StubPreferences preferences = new StubPreferences();
    final RailCache cache = new RailCache(new ContentSources(List.of(source)), preferences,
            events::add, clock, properties, executor);

    @AfterEach
    void stop() {
        cache.stop();
    }

    private RailSnapshot a() {
        return cache.snapshot("stub", "a").orElseThrow();
    }

    @Test
    void forgettingAnAccountDropsSnapshotsAndRejectsOldInflightResults() {
        cache.snapshots();
        executor.runAll();
        assertThat(a().items()).isNotEmpty();
        cache.refresh("stub", "a");
        cache.invalidateSource("stub");
        assertThat(cache.peek()).isEmpty();
        executor.runAll();
        assertThat(cache.peek()).isEmpty();
        assertThat(a().status()).isEqualTo(RailStatus.LOADING);
        assertThat(a().items()).isEmpty();
        executor.runAll();
        assertThat(a().status()).isEqualTo(RailStatus.READY);
    }

    @Test
    void aPageReadNeverWaitsAndStartsLoadingNeverLoadedRails() {
        List<RailSnapshot> first = cache.snapshots();

        assertThat(first).extracting(RailSnapshot::key).containsExactly("stub/a", "stub/b");
        assertThat(first).allSatisfy(s -> assertThat(s.status()).isEqualTo(RailStatus.LOADING));
        assertThat(source.calls).hasValue(0);
        assertThat(executor.queued).hasSize(2);

        executor.runAll();

        assertThat(a().status()).isEqualTo(RailStatus.READY);
        assertThat(a().items()).hasSize(1);
        assertThat(a().fetchedAt()).isEqualTo(clock.instant());
        assertThat(events).filteredOn(RailsChangedEvent.class::isInstance).hasSize(1);
        assertThat(events).filteredOn(RailUpdatedEvent.class::isInstance)
                .extracting(e -> ((RailUpdatedEvent) e).snapshot().status())
                .contains(RailStatus.READY);
    }

    @Test
    void onlyOneFetchPerRailIsInFlight() {
        cache.snapshots();
        cache.snapshots();
        cache.refresh("stub", "a");
        cache.tick();

        assertThat(executor.queued).hasSize(2);
        assertThat(a().refreshing()).isTrue();
    }

    @Test
    void aRefreshDuringALoadLoadsAgainOnceTheLoadEnds() {
        cache.snapshot("stub", "a");
        cache.refresh("stub", "a");

        executor.runAll();
        assertThat(executor.queued).as("the follow-up load").hasSize(1);
        assertThat(a().refreshing()).isTrue();

        executor.runAll();
        assertThat(source.calls).hasValue(2);
        assertThat(a().items()).extracting(ContentItem::id).containsExactly("i-2");
        assertThat(a().refreshing()).isFalse();
        assertThat(executor.queued).isEmpty();
    }

    @Test
    void refreshesDuringOneLoadAddUpToOneMoreLoad() {
        cache.snapshot("stub", "a");
        cache.refresh("stub", "a");
        cache.refresh("stub", "a");
        cache.refresh("stub", "a");

        executor.runAll();
        executor.runAll();

        assertThat(source.calls).hasValue(2);
        assertThat(executor.queued).isEmpty();
    }

    @Test
    void aRefreshDuringAFailingLoadStillLoadsAgain() {
        source.failure = new ContentSourceException(ContentSourceException.Kind.UNREACHABLE, "Stub is down");
        cache.snapshot("stub", "a");
        cache.refresh("stub", "a");

        executor.runAll();
        source.failure = null;
        executor.runAll();

        assertThat(a().status()).isEqualTo(RailStatus.READY);
        assertThat(a().error()).isNull();
    }

    @Test
    void pageReadsAndTicksDuringALoadAskForNoFollowUp() {
        cache.snapshots();
        cache.snapshots();
        cache.snapshot("stub", "a");
        cache.tick();

        executor.runAll();

        assertThat(executor.queued).isEmpty();
        assertThat(source.calls).hasValue(2);
    }

    @Test
    void anInterruptedLoadStartsNoFollowUp() {
        cache.snapshot("stub", "a");
        cache.refresh("stub", "a");
        Thread.currentThread().interrupt();
        try {
            executor.runAll();
        } finally {
            Thread.interrupted();
        }

        assertThat(executor.queued).isEmpty();
        assertThat(source.calls).hasValue(0);
    }

    @Test
    void refreshesWhenTheSourceIntervalHasPassed() {
        cache.snapshots();
        executor.runAll();

        clock.advance(Duration.ofMinutes(9));
        cache.tick();
        assertThat(executor.queued).isEmpty();

        clock.advance(Duration.ofMinutes(1));
        cache.tick();
        assertThat(executor.queued).hasSize(2);
    }

    /** The 2026-10-03 review's DC5: the interval read when the load began was applied when it ended. */
    @Test
    void anIntervalChangedWhileARailLoadsCountsFromTheEndOfThatLoad() {
        cache.snapshots();
        executor.runAll();
        clock.advance(Duration.ofMinutes(5));
        source.duringLoad.set(() -> {
            clock.advance(Duration.ofSeconds(30));
            preferences.intervals.put("stub", Duration.ofMinutes(2));
            cache.onPreferencesChanged(new SourcePreferencesChangedEvent());
        });
        cache.refresh("stub", "a");
        executor.runAll();

        clock.advance(Duration.ofMinutes(2).minusSeconds(1));
        cache.tick();
        assertThat(a().refreshing()).isFalse();
        clock.advance(Duration.ofSeconds(1));
        cache.tick();
        assertThat(a().refreshing()).as("due two minutes after the load ended, not ten").isTrue();
    }

    @Test
    void anIntervalChangedWhileARailFailsToLoadBoundsItsNextTry() {
        source.failure = new ContentSourceException(ContentSourceException.Kind.UNREACHABLE, "Stub is down");
        cache.snapshot("stub", "a");
        executor.runAll();
        source.duringLoad.set(() -> {
            preferences.intervals.put("stub", Duration.ofMinutes(1));
            cache.onPreferencesChanged(new SourcePreferencesChangedEvent());
        });
        cache.refresh("stub", "a");
        executor.runAll();

        clock.advance(Duration.ofMinutes(1));
        cache.tick();
        assertThat(a().refreshing()).as("a second failure waits two minutes, at most the new interval").isTrue();
    }

    @Test
    void aFailureKeepsTheLastItemsAndIsRetriedWithBackoff() {
        cache.snapshots();
        executor.runAll();
        source.failure = new ContentSourceException(ContentSourceException.Kind.UNREACHABLE, "Could not reach Stub (connection refused)");
        clock.advance(Duration.ofMinutes(10));
        cache.tick();
        executor.runAll();

        assertThat(a().status()).isEqualTo(RailStatus.FAILED);
        assertThat(a().error()).isEqualTo("Could not reach Stub (connection refused)");
        assertThat(a().items()).hasSize(1);
        assertThat(a().refreshing()).isFalse();

        clock.advance(Duration.ofSeconds(59));
        cache.tick();
        assertThat(executor.queued).isEmpty();
        clock.advance(Duration.ofSeconds(1));
        cache.tick();
        assertThat(executor.queued).hasSize(2);
        executor.runAll();

        clock.advance(Duration.ofMinutes(1));
        cache.tick();
        assertThat(executor.queued).as("second failure waits two minutes").isEmpty();
        clock.advance(Duration.ofMinutes(1));
        cache.tick();
        assertThat(executor.queued).hasSize(2);
    }

    @Test
    void aManualRetryIgnoresBackoffAndRecovers() {
        source.failure = new ContentSourceException(ContentSourceException.Kind.UNREACHABLE, "Stub is down");
        cache.snapshots();
        executor.runAll();
        assertThat(a().status()).isEqualTo(RailStatus.FAILED);
        assertThat(a().hasItems()).isFalse();

        source.failure = null;
        cache.refresh("stub", "a");
        executor.runAll();

        assertThat(a().status()).isEqualTo(RailStatus.READY);
        assertThat(a().error()).isNull();
    }

    @Test
    void unexpectedExceptionsBecomeAGenericMessage() {
        source.failure = new IllegalStateException("secret-token-123 leaked in a stack");
        cache.snapshots();
        executor.runAll();

        assertThat(a().error()).isEqualTo("Stub could not load Rail A").doesNotContain("secret");
    }

    @Test
    void aRailRemovedDuringFetchingKeepsItsLastItemsWithAnActionableError() {
        cache.snapshots();
        executor.runAll();
        List<ContentItem> lastItems = a().items();
        source.failure = new IllegalArgumentException("unknown rail");

        cache.refresh("stub", "a");
        executor.runAll();

        assertThat(a().status()).isEqualTo(RailStatus.FAILED);
        assertThat(a().error()).isEqualTo("Stub no longer offers Rail A");
        assertThat(a().items()).isEqualTo(lastItems);
        assertThat(a().refreshing()).isFalse();
    }

    @Test
    void anInterruptedFetchCanBeStartedAgain() {
        cache.snapshot("stub", "a");
        events.clear();
        Thread.currentThread().interrupt();
        try {
            executor.runAll();

            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(events).isEmpty();
            assertThat(cache.peek()).filteredOn(snapshot -> snapshot.railId().equals("a"))
                    .singleElement().satisfies(snapshot -> assertThat(snapshot.status()).isEqualTo(RailStatus.LOADING));
        } finally {
            Thread.interrupted();
        }

        cache.refresh("stub", "a");
        executor.runAll();

        assertThat(a().status()).isEqualTo(RailStatus.READY);
        assertThat(a().items()).extracting(ContentItem::id).containsExactly("i-1");
        assertThat(a().refreshing()).isFalse();
    }

    @Test
    void railsThatDisappearAreDroppedAndLateResultsDiscarded() {
        cache.snapshots();
        source.available = false;
        cache.reconcile();
        executor.runAll();

        assertThat(cache.snapshots()).isEmpty();
        assertThat(events).filteredOn(RailsChangedEvent.class::isInstance)
                .extracting(e -> ((RailsChangedEvent) e).keys())
                .containsExactly(List.of("stub/a", "stub/b"), List.of());
    }

    @Test
    void versionsIncreaseWithEveryChange() {
        cache.snapshots();
        long loading = a().version();
        executor.runAll();
        assertThat(a().version()).isGreaterThan(loading);
    }

    /**
     * A scheduled refresh that finds what the rail shows already changes nothing a dashboard shows but the refreshing
     * mark: its marker and its result both carry the content version the rail had, so no open page fetches the rail.
     */
    @Test
    void aRefreshThatFindsTheSameItemsKeepsTheContentVersionThroughItsMarkerAndItsResult() {
        source.items = List.of(new ContentItem("same", "stub", ContentKind.MOVIE, "Same", null, null, List.of()));
        cache.snapshot("stub", "a");
        executor.runAll();
        long content = a().contentVersion();
        events.clear();

        clock.advance(Duration.ofMinutes(10));
        cache.tick();
        executor.runAll();

        assertThat(events).filteredOn(RailUpdatedEvent.class::isInstance)
                .extracting(event -> ((RailUpdatedEvent) event).snapshot())
                .filteredOn(snapshot -> snapshot.railId().equals("a"))
                .extracting(RailSnapshot::refreshing, RailSnapshot::contentVersion)
                .containsExactly(tuple(true, content), tuple(false, content));
        assertThat(a().version()).isGreaterThan(content);
        assertThat(a().fetchedAt()).isEqualTo(clock.instant());
    }

    /**
     * An open dashboard keeps the versions it saw before the server restarted, and takes only newer ones: a restarted
     * cache must count on from above anything the one before it could have reached.
     */
    @Test
    void aRestartedCacheCountsOnFromAboveTheVersionsBeforeIt() {
        cache.snapshots();
        for (int refresh = 0; refresh < 500; refresh++) {
            cache.refresh("stub", "a");
            executor.runAll();
        }
        long beforeTheRestart = a().version();
        clock.advance(Duration.ofSeconds(1));
        RailCache restarted = new RailCache(new ContentSources(List.of(source)), preferences, events::add, clock,
                properties, executor);
        try {
            restarted.snapshots();

            assertThat(restarted.snapshot("stub", "a").orElseThrow().version()).isGreaterThan(beforeTheRestart);
        } finally {
            restarted.stop();
        }
    }

    @Test
    void peekNeitherReconcilesNorLoads() {
        assertThat(cache.peek()).isEmpty();
        assertThat(executor.queued).isEmpty();
    }

    @Test
    void preferenceChangesReorderAndReschedule() {
        cache.snapshots();
        executor.runAll();
        events.clear();

        preferences.intervals.put("stub", Duration.ofMinutes(2));
        preferences.order = List.of("stub/b", "stub/a");
        cache.onPreferencesChanged(new SourcePreferencesChangedEvent());

        assertThat(events).filteredOn(RailsChangedEvent.class::isInstance)
                .extracting(e -> ((RailsChangedEvent) e).keys())
                .contains(List.of("stub/b", "stub/a"));

        clock.advance(Duration.ofMinutes(2));
        cache.tick();
        assertThat(executor.queued).hasSize(2);
    }

    @Test
    void aContentChangeReconcilesAndRefreshesOnlyThatSource() {
        NamedStubSource sourceA = new NamedStubSource("a", "r1", true, clock);
        NamedStubSource sourceB = new NamedStubSource("b", "r2", true, clock);
        RailCache twoSourceCache = new RailCache(new ContentSources(List.of(sourceA, sourceB)), preferences,
                events::add, clock, properties, executor);
        try {
            twoSourceCache.snapshots();
            executor.runAll();
            assertThat(sourceA.calls).hasValue(1);
            assertThat(sourceB.calls).hasValue(1);

            twoSourceCache.onContentChanged(new ContentChangedEvent("a"));
            executor.runAll();

            assertThat(sourceA.calls).hasValue(2);
            assertThat(sourceB.calls).hasValue(1);
        } finally {
            twoSourceCache.stop();
        }
    }

    @Test
    void aSourceThatBecameAvailableGetsItsRail() {
        NamedStubSource sourceC = new NamedStubSource("c", "pinned", false, clock);
        RailCache oneSourceCache = new RailCache(new ContentSources(List.of(sourceC)), preferences,
                events::add, clock, properties, executor);
        try {
            assertThat(oneSourceCache.snapshots()).noneMatch(s -> s.key().equals("c/pinned"));

            sourceC.available = true;
            events.clear();
            oneSourceCache.onContentChanged(new ContentChangedEvent("c"));
            executor.runAll();

            assertThat(events).filteredOn(RailsChangedEvent.class::isInstance)
                    .extracting(e -> ((RailsChangedEvent) e).keys())
                    .anyMatch(keys -> keys.contains("c/pinned"));
            assertThat(sourceC.calls).hasValue(1);
        } finally {
            oneSourceCache.stop();
        }
    }

    /**
     * A cache whose readers, like the Mac's feed and the dashboard, read every rail when they hear that the rails
     * changed; here they read at once, so a reader starts a newly listed rail before anything else can.
     */
    private RailCache cacheWithAReader() {
        AtomicReference<RailCache> read = new AtomicReference<>();
        RailCache reading = new RailCache(new ContentSources(List.of(source)), preferences, event -> {
            events.add(event);
            if (event instanceof RailsChangedEvent) {
                read.get().snapshots();
            }
        }, clock, properties, executor);
        read.set(reading);
        return reading;
    }

    @Test
    void anAccountChangeListsAndLoadsTheRailsOfferedNowWithoutAReader() {
        source.available = false;
        assertThat(cache.snapshots()).isEmpty();
        source.available = true;

        cache.accountChanged("stub");

        assertThat(executor.queued).as("a load for each of the two rails, started by the change itself").hasSize(2);
        executor.runAll();
        assertThat(source.calls).hasValue(2);
        assertThat(cache.peek()).extracting(RailSnapshot::key).containsExactly("stub/a", "stub/b");
        assertThat(cache.peek()).allSatisfy(s -> assertThat(s.status()).isEqualTo(RailStatus.READY));
    }

    @Test
    void aRailAReaderStartsOnHearingOfAnAccountChangeIsLoadedOnce() {
        RailCache reading = cacheWithAReader();
        try {
            source.available = false;
            assertThat(reading.snapshots()).isEmpty();
            source.available = true;

            reading.accountChanged("stub");
            executor.runAll();
            executor.runAll();

            assertThat(source.calls).as("one load for each of the two rails").hasValue(2);
            assertThat(reading.peek()).allSatisfy(s -> assertThat(s.status()).isEqualTo(RailStatus.READY));
        } finally {
            reading.stop();
        }
    }

    @Test
    void anAccountChangeDiscardsALoadFromBeforeItAndLoadsEachRailOnce() {
        RailCache reading = cacheWithAReader();
        try {
            reading.snapshots();
            executor.runAll();
            source.duringLoad.set(() -> reading.accountChanged("stub"));
            reading.refresh("stub", "a");
            assertThat(executor.queued).as("a load of the old account's rail").hasSize(1);

            // The account changes while that load is under way.
            executor.runAll();
            executor.runAll();

            // Loads 1 and 2 were the old account's rails, 3 the old account's refresh; 4 and 5 are the new rails.
            assertThat(source.calls).hasValue(5);
            assertThat(reading.snapshot("stub", "a").orElseThrow().items()).extracting(ContentItem::id)
                    .containsExactly("i-4");
            assertThat(events).filteredOn(RailUpdatedEvent.class::isInstance)
                    .flatExtracting(e -> ((RailUpdatedEvent) e).snapshot().items())
                    .extracting(ContentItem::id).doesNotContain("i-3");
        } finally {
            reading.stop();
        }
    }

    @Test
    void aRailAReaderStartsOnHearingOfARailChangeIsLoadedOnceAndTheOthersKeepTheirs() {
        RailCache reading = cacheWithAReader();
        try {
            reading.snapshots();
            executor.runAll();
            long unchanged = reading.snapshot("stub", "b").orElseThrow().version();

            reading.railChanged("stub", "a");
            executor.runAll();
            executor.runAll();

            // Loads 1 and 2 were the rails before the change; 3 is the changed rail's, the only one after it.
            assertThat(source.calls).hasValue(3);
            assertThat(reading.snapshot("stub", "a").orElseThrow().items()).extracting(ContentItem::id)
                    .containsExactly("i-3");
            assertThat(reading.snapshot("stub", "b").orElseThrow().version()).isEqualTo(unchanged);
        } finally {
            reading.stop();
        }
    }

    /**
     * A load from before the change that still waits for a permit or a thread ends without asking the source, so the
     * change's own load is the only one. Had it asked after that load began, it would have taken a generated
     * workflow's catalog over from it.
     */
    @Test
    void aLoadQueuedBeforeARailChangeLeavesTheSourceToTheChangesOwnLoad() {
        cache.snapshots();
        executor.runAll();
        cache.refresh("stub", "a");
        assertThat(executor.queued).as("a load from before the change").hasSize(1);

        cache.railChanged("stub", "a");

        assertThat(executor.queued).as("the load from before, and the change's own").hasSize(2);
        executor.runAll();
        // Loads 1 and 2 were the rails before the change; 3 is the changed rail's, the only one after it.
        assertThat(source.calls).hasValue(3);
        assertThat(cache.snapshot("stub", "a").orElseThrow().items()).extracting(ContentItem::id)
                .containsExactly("i-3");
        assertThat(executor.queued).isEmpty();
    }

    @Test
    void aChangedOfferingListsAndLoadsTheNewRailAtOnceAndLeavesTheOthers() {
        cache.snapshots();
        executor.runAll();
        List<RailSnapshot> before = cache.peek();
        source.offersC = true;

        cache.offeringChanged("stub");

        assertThat(executor.queued).as("a load of the new rail alone").hasSize(1);
        executor.runAll();
        assertThat(source.calls).hasValue(3);
        assertThat(cache.peek()).as("a and b as they were").startsWith(before.toArray(RailSnapshot[]::new))
                .extracting(RailSnapshot::key).containsExactly("stub/a", "stub/b", "stub/c");
        assertThat(cache.snapshot("stub", "c").orElseThrow().status()).isEqualTo(RailStatus.READY);
    }

    /** A source with as many rails as it is given, which come from one server: all of them wait at its gate. */
    private static final class GatedSource implements ContentSource {
        final String id;
        final int rails;
        final CountDownLatch gate;
        final AtomicInteger loading = new AtomicInteger();
        final AtomicInteger mostAtOnce = new AtomicInteger();

        GatedSource(String id, int rails, CountDownLatch gate) {
            this.id = id;
            this.rails = rails;
            this.gate = gate;
        }

        @Override public String id() { return id; }
        @Override public String displayName() { return id; }
        @Override public boolean available() { return true; }
        @Override public List<RailDescriptor> rails() {
            return IntStream.rangeClosed(1, rails).mapToObj(i -> new RailDescriptor(id, "r" + i, "Rail " + i)).toList();
        }
        @Override public Rail rail(String railId) {
            mostAtOnce.accumulateAndGet(loading.incrementAndGet(), Math::max);
            try {
                gate.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            } finally {
                loading.decrementAndGet();
            }
            return new Rail(new RailDescriptor(id, railId, railId), List.of(), Instant.EPOCH);
        }
        @Override public Optional<ContentItem> item(String itemId) { return Optional.empty(); }
        @Override public Duration defaultRefreshInterval() { return Duration.ofMinutes(10); }
    }

    private static List<RailStatus> statuses(RailCache cache, String sourceId) {
        return cache.peek().stream().filter(snapshot -> snapshot.sourceId().equals(sourceId))
                .map(RailSnapshot::status).distinct().toList();
    }

    @Test
    void aSlowSourceLeavesHalfTheLoadsToTheOthers() {
        GatedSource slow = new GatedSource("workflows", 5, new CountDownLatch(1));
        GatedSource quick = new GatedSource("jellyfin", 3, new CountDownLatch(0));
        ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
        RailCache shared = new RailCache(new ContentSources(List.of(slow, quick)), preferences, events::add, clock,
                properties, threads);
        try {
            shared.tick();

            await().until(() -> statuses(shared, "jellyfin").equals(List.of(RailStatus.READY)));
            await().until(() -> slow.loading.get() == 2);
            assertThat(statuses(shared, "workflows")).containsExactly(RailStatus.LOADING);

            slow.gate.countDown();
            await().until(() -> statuses(shared, "workflows").equals(List.of(RailStatus.READY)));
            assertThat(slow.mostAtOnce).as("of the four loads at once").hasValue(2);
        } finally {
            shared.close();
            threads.close();
        }
    }

    @Test
    void theOnlyLoadAtOnceIsOpenToEverySource() {
        ContentProperties oneAtOnce = new ContentProperties(
                new ContentProperties.Rails(false, Duration.ofSeconds(15), Duration.ofMinutes(1), 1, Map.of()),
                new ContentProperties.Search(Duration.ofSeconds(8)), "de-DE", "DE");
        RailCache narrow = new RailCache(new ContentSources(List.of(source)), preferences, events::add, clock,
                oneAtOnce, executor);

        narrow.tick();
        executor.runAll();

        assertThat(statuses(narrow, "stub")).containsExactly(RailStatus.READY);
    }

    @Test
    void theRailsThatAreDueTakeTurnsAcrossTheirSources() {
        List<String> loaded = new ArrayList<>();
        CountDownLatch open = new CountDownLatch(0);
        RailCache shared = new RailCache(new ContentSources(List.of(new GatedSource("workflows", 3, open),
                new GatedSource("jellyfin", 2, open), new GatedSource("sports", 1, open))), preferences, event -> {
                    if (event instanceof RailUpdatedEvent(RailSnapshot snapshot)
                            && snapshot.status() == RailStatus.READY && !snapshot.refreshing()) {
                        loaded.add(snapshot.key());
                    }
                }, clock, properties, executor);
        List<String> inTurn = List.of("workflows/r1", "jellyfin/r1", "sports/r1", "workflows/r2", "jellyfin/r2",
                "workflows/r3");

        shared.snapshots();
        executor.runAll();
        assertThat(loaded).as("the first page read").isEqualTo(inTurn);

        loaded.clear();
        clock.advance(Duration.ofMinutes(11));
        shared.tick();
        executor.runAll();
        assertThat(loaded).as("a tick").isEqualTo(inTurn);
    }

    @Test
    void aSlowLoadIsLoggedOnceWithItsRailAndNothingItSaid(CapturedOutput output) {
        preferences.order = List.of("stub/a", "stub/b");
        source.duringLoad.set(() -> clock.advance(Duration.ofSeconds(47)));
        cache.refresh("stub", "a");
        executor.runAll();

        source.failure = new ContentSourceException(ContentSourceException.Kind.UNREACHABLE,
                "http://nas.lan/feed?token=hush did not answer");
        source.duringLoad.set(() -> clock.advance(Duration.ofSeconds(60)));
        cache.refresh("stub", "b");
        executor.runAll();

        source.failure = null;
        source.duringLoad.set(() -> clock.advance(Duration.ofSeconds(30)));
        cache.refresh("stub", "a");
        executor.runAll();

        assertThat(output.getOut().lines().filter(line -> line.contains("RailCache")))
                .hasSize(2)
                .allMatch(line -> line.contains(" INFO "))
                .noneMatch(line -> line.contains("nas.lan") || line.contains("hush"))
                .satisfiesExactly(line -> assertThat(line).endsWith("Rail stub/a took 47 s to load"),
                        line -> assertThat(line).endsWith("Rail stub/b took 60 s to fail"));
    }
}
