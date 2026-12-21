package dev.andre.homecontrol.content;

import dev.andre.homecontrol.core.content.ContentSource;
import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.core.content.ContentSources;
import dev.andre.homecontrol.core.content.Rail;
import dev.andre.homecontrol.core.content.RailDescriptor;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SearchServiceTest {

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void shutdown() {
        executor.close();
    }

    private static final class StubSource implements ContentSource {
        private final String id;
        private final String name;
        private final BiFunction<String, Integer, List<ContentItem>> behavior;
        private boolean onDemand;
        private Duration deadline;
        private boolean available = true;
        private boolean searchable = true;
        final AtomicInteger calls = new AtomicInteger();
        volatile String lastQuery;
        volatile Integer lastLimit;

        StubSource(String id, String name, BiFunction<String, Integer, List<ContentItem>> behavior) {
            this.id = id;
            this.name = name;
            this.behavior = behavior;
        }

        StubSource onDemand() {
            onDemand = true;
            return this;
        }

        StubSource deadline(Duration ownDeadline) {
            deadline = ownDeadline;
            return this;
        }

        StubSource unavailable() {
            available = false;
            return this;
        }

        StubSource notSearchable() {
            searchable = false;
            return this;
        }

        @Override public String id() { return id; }
        @Override public String displayName() { return name; }
        @Override public boolean available() { return available; }
        @Override public List<RailDescriptor> rails() { return List.of(); }
        @Override public Rail rail(String railId) { throw new UnsupportedOperationException(); }
        @Override public Optional<ContentItem> item(String itemId) { return Optional.empty(); }
        @Override public boolean searchable() { return searchable; }
        @Override public boolean searchOnDemand() { return onDemand; }
        @Override public Optional<Duration> searchDeadline() { return Optional.ofNullable(deadline); }

        @Override
        public List<ContentItem> search(String query, int limit) {
            calls.incrementAndGet();
            lastQuery = query;
            lastLimit = limit;
            return behavior.apply(query, limit);
        }
    }

    private static final class TestPreferences implements RailPreferences {
        private final Set<String> disabled;
        TestPreferences(String... disabledIds) { disabled = Set.of(disabledIds); }
        @Override public List<RailDescriptor> rails(List<ContentSource> sources) { throw new UnsupportedOperationException(); }
        @Override public Duration refreshInterval(ContentSource source) { throw new UnsupportedOperationException(); }
        @Override public boolean sourceEnabled(String sourceId) { return !disabled.contains(sourceId); }
    }

    private static BiFunction<String, Integer, List<ContentItem>> sleepThenReturn(long millis, List<ContentItem> items) {
        return (query, limit) -> {
            sleep(millis);
            return items;
        };
    }

    // Simulated source latency is the behaviour under test: each search's own deadline.
    @SuppressWarnings("java:S2925")
    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }

    private static ContentItem item(String id, String sourceId, String title) {
        return new ContentItem(id, sourceId, ContentKind.MOVIE, title, null, null, List.of());
    }

    private static ContentProperties properties(Duration timeout) {
        return new ContentProperties(
                new ContentProperties.Rails(false, Duration.ofSeconds(15), Duration.ofMinutes(1), 4, Map.of()),
                new ContentProperties.Search(timeout), "de-DE", "DE");
    }

    /** Answers only once the test opens the gate, as a sleeping NAS answers only once it wakes. */
    private static BiFunction<String, Integer, List<ContentItem>> waitFor(CountDownLatch gate, List<ContentItem> items) {
        return (query, limit) -> {
            try {
                if (!gate.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("the gate was never opened");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return items;
        };
    }

    @Test
    void theSearchBoxAsksTheEnabledSearchableSourcesInSourceOrder() {
        StubSource first = new StubSource("first", "First", sleepThenReturn(0, List.of()));
        StubSource disabled = new StubSource("disabled", "Disabled", sleepThenReturn(0, List.of()));
        StubSource youtube = new StubSource("youtube", "YouTube", sleepThenReturn(0, List.of())).onDemand();
        StubSource unavailable = new StubSource("unavailable", "Unavailable", sleepThenReturn(0, List.of())).unavailable();
        StubSource plain = new StubSource("plain", "Plain", sleepThenReturn(0, List.of())).notSearchable();
        StubSource second = new StubSource("second", "Second", sleepThenReturn(0, List.of()));
        ContentSources sources = new ContentSources(List.of(first, disabled, youtube, unavailable, plain, second));
        SearchService service = new SearchService(sources, new TestPreferences("disabled"), properties(Duration.ofMillis(300)), executor);

        assertThat(service.asYouTypeSources()).containsExactly(first, second);
        assertThat(first.calls.get() + second.calls.get() + youtube.calls.get()).isZero();
    }

    @Test
    void searchingOneSourceWaitsForNoOther() {
        CountDownLatch nasWakes = new CountDownLatch(1);
        StubSource jellyfin = new StubSource("jellyfin", "Jellyfin", waitFor(nasWakes, List.of(item("j1", "jellyfin", "Dune"))));
        StubSource tmdb = new StubSource("tmdb", "TMDB", sleepThenReturn(0, List.of(item("t1", "tmdb", "Dune"))));
        ContentSources sources = new ContentSources(List.of(jellyfin, tmdb));
        SearchService service = new SearchService(sources, new TestPreferences(), properties(Duration.ofSeconds(5)), executor);
        try {
            var asleep = executor.submit(() -> service.searchAsYouType("jellyfin", "dune", 20));

            SearchOutcome outcome = service.searchAsYouType("tmdb", "dune", 20);

            assertThat(outcome.hits()).singleElement().extracting(SearchOutcome.Hits::source).isEqualTo(tmdb);
            assertThat(outcome.failures()).isEmpty();
            assertThat(asleep).isNotDone();
        } finally {
            nasWakes.countDown();
        }
    }

    @Test
    void aSlowSourceBecomesAFailureOfItsOwn() {
        StubSource slow = new StubSource("slow", "Slow", sleepThenReturn(2000, List.of()));
        ContentSources sources = new ContentSources(List.of(slow));
        SearchService service = new SearchService(sources, new TestPreferences(), properties(Duration.ofMillis(300)), executor);

        SearchOutcome outcome = service.searchAsYouType("slow", "q", 10);

        assertThat(outcome.hits()).isEmpty();
        assertThat(outcome.failures()).singleElement()
                .extracting(SearchOutcome.Failure::message).isEqualTo("Slow did not answer in time");
    }

    @Test
    void aContentSourceExceptionKeepsItsMessage() {
        StubSource broken = new StubSource("broken", "Broken", (q, l) -> {
            throw new ContentSourceException(ContentSourceException.Kind.UNREACHABLE, "Broken is unreachable");
        });
        ContentSources sources = new ContentSources(List.of(broken));
        SearchService service = new SearchService(sources, new TestPreferences(), properties(Duration.ofMillis(300)), executor);

        SearchOutcome outcome = service.searchAsYouType("broken", "q", 10);

        assertThat(outcome.failures()).hasSize(1);
        assertThat(outcome.failures().get(0).message()).isEqualTo("Broken is unreachable");
    }

    @Test
    void anUnexpectedExceptionIsGeneric() {
        StubSource broken = new StubSource("broken", "Broken", (q, l) -> {
            throw new IllegalStateException("kaboom");
        });
        ContentSources sources = new ContentSources(List.of(broken));
        SearchService service = new SearchService(sources, new TestPreferences(), properties(Duration.ofMillis(300)), executor);

        SearchOutcome outcome = service.searchAsYouType("broken", "q", 10);

        assertThat(outcome.failures()).hasSize(1);
        assertThat(outcome.failures().get(0).message()).isEqualTo("Broken could not search").doesNotContain("kaboom");
    }

    @Test
    void passesQueryAndLimitThrough() {
        StubSource source = new StubSource("jellyfin", "Jellyfin", sleepThenReturn(0, List.of()));
        ContentSources sources = new ContentSources(List.of(source));
        SearchService service = new SearchService(sources, new TestPreferences(), properties(Duration.ofMillis(300)), executor);

        SearchOutcome outcome = service.searchAsYouType("jellyfin", "bunny", 42);

        assertThat(source.lastQuery).isEqualTo("bunny");
        assertThat(source.lastLimit).isEqualTo(42);
        assertThat(outcome.hits()).singleElement().satisfies(hits -> assertThat(hits.items()).isEmpty());
    }

    @Test
    void theSearchBoxNeverAsksAnOnDemandDisabledOrUnknownSource() {
        StubSource youtube = new StubSource("youtube", "YouTube", sleepThenReturn(0, List.of())).onDemand();
        StubSource tube = new StubSource("tube", "Tube", sleepThenReturn(0, List.of()));
        StubSource unavailable = new StubSource("unavailable", "Unavailable", sleepThenReturn(0, List.of())).unavailable();
        ContentSources sources = new ContentSources(List.of(youtube, tube, unavailable));
        SearchService service = new SearchService(sources, new TestPreferences("tube"), properties(Duration.ofMillis(300)), executor);

        for (String id : List.of("youtube", "tube", "unavailable", "nope")) {
            assertThatThrownBy(() -> service.searchAsYouType(id, "star", 20))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("No searchable source " + id);
        }
        assertThat(youtube.calls.get() + tube.calls.get() + unavailable.calls.get()).isZero();
    }

    @Test
    void searchOnDemandRunsOneOnDemandSource() {
        StubSource youtube = new StubSource("youtube", "YouTube",
                sleepThenReturn(0, List.of(item("i1", "youtube", "One")))).onDemand();
        ContentSources sources = new ContentSources(List.of(youtube));
        SearchService service = new SearchService(sources, new TestPreferences(), properties(Duration.ofMillis(300)), executor);

        SearchOutcome outcome = service.searchOnDemand("youtube", "star", 20);

        assertThat(outcome.hits()).hasSize(1);
        assertThat(outcome.hits().getFirst().source()).isEqualTo(youtube);
        assertThat(outcome.failures()).isEmpty();

        StubSource broken = new StubSource("youtube2", "YouTube", (q, l) -> {
            throw new ContentSourceException(ContentSourceException.Kind.QUOTA_EXHAUSTED, "You have used today's 20 YouTube searches. …");
        }).onDemand();
        ContentSources brokenSources = new ContentSources(List.of(broken));
        SearchService brokenService = new SearchService(brokenSources, new TestPreferences(), properties(Duration.ofMillis(300)), executor);

        SearchOutcome failedOutcome = brokenService.searchOnDemand("youtube2", "star", 20);

        assertThat(failedOutcome.hits()).isEmpty();
        assertThat(failedOutcome.failures()).hasSize(1);
        assertThat(failedOutcome.failures().getFirst().message()).isEqualTo("You have used today's 20 YouTube searches. …");
    }

    @Test
    void anOnDemandSearchWaitsForTheSourcesOwnDeadline() {
        AtomicBoolean interrupted = new AtomicBoolean();
        StubSource youtube = new StubSource("youtube", "YouTube", (q, l) -> {
            try {
                sleep(400);
            } catch (RuntimeException e) {
                interrupted.set(true);
                throw e;
            }
            return List.of(item("i1", "youtube", "One"));
        }).onDemand().deadline(Duration.ofSeconds(5));
        ContentSources sources = new ContentSources(List.of(youtube));
        SearchService service = new SearchService(sources, new TestPreferences(), properties(Duration.ofMillis(50)), executor);

        SearchOutcome outcome = service.searchOnDemand("youtube", "star", 20);

        assertThat(outcome.failures()).isEmpty();
        assertThat(outcome.hits()).singleElement().satisfies(hits -> assertThat(hits.items()).hasSize(1));
        assertThat(interrupted).isFalse();
    }

    @Test
    void anOnDemandSearchNeverGetsLessThanTheSearchBoxDeadline() {
        StubSource youtube = new StubSource("youtube", "YouTube", sleepThenReturn(100, List.of(item("i1", "youtube", "One"))))
                .onDemand().deadline(Duration.ofMillis(1));
        ContentSources sources = new ContentSources(List.of(youtube));
        SearchService service = new SearchService(sources, new TestPreferences(), properties(Duration.ofSeconds(5)), executor);

        SearchOutcome outcome = service.searchOnDemand("youtube", "star", 20);

        assertThat(outcome.failures()).isEmpty();
        assertThat(outcome.hits()).hasSize(1);
    }

    @Test
    void withoutADeadlineOfItsOwnASearchKeepsTheSearchBoxDeadline() {
        StubSource jellyfin = new StubSource("jellyfin", "Jellyfin", sleepThenReturn(400, List.of()))
                .deadline(Duration.ofSeconds(5));
        StubSource youtube = new StubSource("youtube", "YouTube", sleepThenReturn(400, List.of())).onDemand();
        ContentSources sources = new ContentSources(List.of(jellyfin, youtube));
        SearchService service = new SearchService(sources, new TestPreferences(), properties(Duration.ofMillis(50)), executor);

        // As the user types, a source's own deadline never applies: the search box waits only so long for anyone.
        assertThat(service.searchAsYouType("jellyfin", "star", 20).failures()).singleElement()
                .extracting(SearchOutcome.Failure::message).isEqualTo("Jellyfin did not answer in time");
        assertThat(service.searchOnDemand("youtube", "star", 20).failures()).singleElement()
                .extracting(SearchOutcome.Failure::message).isEqualTo("YouTube did not answer in time");
    }

    @Test
    void searchOnDemandRefusesUnknownDisabledOrUnavailable() {
        StubSource disabled = new StubSource("disabled", "Disabled", sleepThenReturn(0, List.of())).onDemand();
        StubSource unavailable = new StubSource("unavailable", "Unavailable", sleepThenReturn(0, List.of())).unavailable();
        StubSource notSearchable = new StubSource("plain", "Plain", sleepThenReturn(0, List.of())).notSearchable();
        ContentSources sources = new ContentSources(List.of(disabled, unavailable, notSearchable));
        SearchService service = new SearchService(sources, new TestPreferences("disabled"), properties(Duration.ofMillis(300)), executor);

        assertThatThrownBy(() -> service.searchOnDemand("nope", "q", 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No searchable source nope");
        assertThatThrownBy(() -> service.searchOnDemand("disabled", "q", 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No searchable source disabled");
        assertThatThrownBy(() -> service.searchOnDemand("unavailable", "q", 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No searchable source unavailable");
        assertThatThrownBy(() -> service.searchOnDemand("plain", "q", 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No searchable source plain");
    }

    @Test
    void onDemandSourcesListsEligibleOnes() {
        StubSource jellyfin = new StubSource("jellyfin", "Jellyfin", sleepThenReturn(0, List.of()));
        StubSource youtube = new StubSource("youtube", "YouTube", sleepThenReturn(0, List.of())).onDemand();
        StubSource disabledYoutube = new StubSource("youtube2", "YouTube2", sleepThenReturn(0, List.of())).onDemand();
        ContentSources sources = new ContentSources(List.of(jellyfin, youtube, disabledYoutube));
        SearchService service = new SearchService(sources, new TestPreferences("youtube2"), properties(Duration.ofMillis(300)), executor);

        assertThat(service.onDemandSources()).containsExactly(youtube);
    }
}
