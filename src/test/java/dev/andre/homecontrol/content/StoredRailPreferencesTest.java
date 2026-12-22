package dev.andre.homecontrol.content;

import dev.andre.homecontrol.core.content.ContentSource;
import dev.andre.homecontrol.core.content.Rail;
import dev.andre.homecontrol.core.content.RailDescriptor;
import dev.andre.homecontrol.core.content.SourcePreferences;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.storage.JsonFileSourceSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StoredRailPreferencesTest {

    static final class StubSource implements ContentSource {
        final String id;
        final List<RailDescriptor> allRails;
        final Duration defaultInterval;
        boolean available = true;
        /** A source with a bug, or whose store cannot be read, whatever it is asked. */
        boolean broken;

        StubSource(String id, List<RailDescriptor> allRails, Duration defaultInterval) {
            this.id = id;
            this.allRails = allRails;
            this.defaultInterval = defaultInterval;
        }

        @Override public String id() { return id; }
        @Override public String displayName() { return id; }
        @Override public boolean available() { return breakIfBroken() && available; }
        @Override public List<RailDescriptor> rails() { return breakIfBroken() && available ? allRails : List.of(); }

        private boolean breakIfBroken() {
            if (broken) {
                throw new IllegalStateException(id + " has a bug");
            }
            return true;
        }
        @Override public Rail rail(String railId) { throw new UnsupportedOperationException(); }
        @Override public Optional<ContentItem> item(String itemId) { return Optional.empty(); }
        @Override public Duration defaultRefreshInterval() { return defaultInterval; }
    }

    @TempDir
    Path dir;

    static final RailDescriptor RESUME = new RailDescriptor("jellyfin", "resume", "Continue watching");
    static final RailDescriptor NEXT_UP = new RailDescriptor("jellyfin", "next-up", "Next up");
    static final RailDescriptor LATEST = new RailDescriptor("jellyfin", "latest", "Latest in library");
    static final RailDescriptor SUBS = new RailDescriptor("tube", "subs", "Subscriptions");

    final StubSource jellyfin = new StubSource("jellyfin", List.of(RESUME, NEXT_UP, LATEST), Duration.ofMinutes(15));
    final StubSource tube = new StubSource("tube", List.of(SUBS), Duration.ofMinutes(60));
    final List<ContentSource> sources = List.of(jellyfin, tube);

    final ContentProperties properties = new ContentProperties(
            new ContentProperties.Rails(false, Duration.ofSeconds(15), Duration.ofMinutes(1), 4, Map.of()),
            new ContentProperties.Search(Duration.ofSeconds(8)), "de-DE", "DE");

    private SourcePreferencesService service(Path file, ContentProperties props) {
        return new SourcePreferencesService(new JsonFileSourceSettings(file), props, event -> { });
    }

    private StoredRailPreferences preferences() {
        return new StoredRailPreferences(service(dir.resolve("sources.json"), properties), properties);
    }

    /** One source failing must not take the dashboard and the setup page down with it. */
    @Test
    void aSourceThatFailsLeavesTheOtherSourcesRails() {
        jellyfin.broken = true;

        assertThat(preferences().rails(sources)).containsExactly(SUBS);
        assertThat(preferences().allRailsInOrder(sources)).containsExactly(SUBS);
    }

    @Test
    void withoutPreferencesRailsFollowSourceOrder() {
        StoredRailPreferences prefs = preferences();

        assertThat(prefs.allRailsInOrder(sources)).containsExactly(RESUME, NEXT_UP, LATEST, SUBS);
        assertThat(prefs.rails(sources)).containsExactly(RESUME, NEXT_UP, LATEST, SUBS);
    }

    @Test
    void storedOrderWinsAndNewRailsAppend() {
        SourcePreferencesService service = service(dir.resolve("sources.json"), properties);
        service.update(p -> p.withRailOrder(List.of("tube/subs", "jellyfin/latest")));
        StoredRailPreferences prefs = new StoredRailPreferences(service, properties);

        assertThat(prefs.allRailsInOrder(sources)).containsExactly(SUBS, LATEST, RESUME, NEXT_UP);
    }

    @Test
    void hiddenRailsAreNotShownButStayInTheSetupList() {
        SourcePreferencesService service = service(dir.resolve("sources.json"), properties);
        service.update(p -> p.withRailVisible("jellyfin/latest", false));
        StoredRailPreferences prefs = new StoredRailPreferences(service, properties);

        assertThat(prefs.rails(sources)).doesNotContain(LATEST);
        assertThat(prefs.allRailsInOrder(sources)).contains(LATEST);
    }

    @Test
    void disabledSourcesDisappearAndAreNotSearchable() {
        SourcePreferencesService service = service(dir.resolve("sources.json"), properties);
        service.update(p -> p.withSourceEnabled("tube", false));
        StoredRailPreferences prefs = new StoredRailPreferences(service, properties);

        assertThat(prefs.rails(sources)).doesNotContain(SUBS);
        assertThat(prefs.allRailsInOrder(sources)).doesNotContain(SUBS);
        assertThat(prefs.sourceEnabled("tube")).isFalse();
        assertThat(prefs.sourceEnabled("jellyfin")).isTrue();
    }

    @Test
    void unavailableSourcesKeepTheirStoredPlace() {
        SourcePreferencesService service = service(dir.resolve("sources.json"), properties);
        service.update(p -> p.withRailOrder(List.of("tube/subs", "jellyfin/latest")));
        StoredRailPreferences prefs = new StoredRailPreferences(service, properties);
        assertThat(prefs.allRailsInOrder(sources)).containsExactly(SUBS, LATEST, RESUME, NEXT_UP);

        tube.available = false;
        assertThat(prefs.allRailsInOrder(sources)).containsExactly(LATEST, RESUME, NEXT_UP);

        tube.available = true;
        assertThat(prefs.allRailsInOrder(sources)).containsExactly(SUBS, LATEST, RESUME, NEXT_UP);
    }

    @Test
    void aRailMovesOnePlaceUpOrDownAndTheWholeOrderIsSaved() {
        SourcePreferencesService service = service(dir.resolve("sources.json"), properties);
        StoredRailPreferences prefs = new StoredRailPreferences(service, properties);

        prefs.moveRail(sources, "jellyfin/latest", true);
        assertThat(prefs.allRailsInOrder(sources)).containsExactly(RESUME, LATEST, NEXT_UP, SUBS);
        assertThat(service.current().railOrder())
                .containsExactly("jellyfin/resume", "jellyfin/latest", "jellyfin/next-up", "tube/subs");

        prefs.moveRail(sources, "jellyfin/resume", false);
        assertThat(prefs.allRailsInOrder(sources)).containsExactly(LATEST, RESUME, NEXT_UP, SUBS);

        prefs.moveRail(sources, "jellyfin/latest", true);
        prefs.moveRail(sources, "tube/subs", false);
        assertThat(prefs.allRailsInOrder(sources)).as("the ends stay put")
                .containsExactly(LATEST, RESUME, NEXT_UP, SUBS);
    }

    /** Its rails come back where the household had put them, once the source is back or switched on again. */
    @Test
    void aMoveKeepsThePlacesOfASourceThatIsUnavailableFailingOrSwitchedOff() {
        SourcePreferencesService service = service(dir.resolve("sources.json"), properties);
        StoredRailPreferences prefs = new StoredRailPreferences(service, properties);
        List<String> before = List.of("tube/subs", "jellyfin/latest", "jellyfin/next-up", "jellyfin/resume");
        List<Consumer<Boolean>> absences = List.of(
                gone -> tube.available = !gone,
                gone -> tube.broken = gone,
                gone -> service.update(p -> p.withSourceEnabled("tube", !gone)));

        for (Consumer<Boolean> absence : absences) {
            service.update(p -> p.withRailOrder(before));
            absence.accept(true);
            prefs.moveRail(sources, "jellyfin/next-up", true);
            absence.accept(false);
            assertThat(prefs.allRailsInOrder(sources)).containsExactly(SUBS, NEXT_UP, LATEST, RESUME);
        }

        // The module is off: the source is not even known.
        service.update(p -> p.withRailOrder(before));
        prefs.moveRail(List.of(jellyfin), "jellyfin/next-up", true);
        assertThat(prefs.allRailsInOrder(sources)).containsExactly(SUBS, NEXT_UP, LATEST, RESUME);
    }

    @Test
    void aRailNoSourceOffersCannotBeMovedAndNothingIsSaved() {
        Path file = dir.resolve("sources.json");
        SourcePreferencesService service = service(file, properties);
        service.update(p -> p.withSourceEnabled("tube", false));
        StoredRailPreferences prefs = new StoredRailPreferences(service, properties);

        assertThatThrownBy(() -> prefs.moveRail(sources, "unknown/rail", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No rail unknown/rail");
        assertThatThrownBy(() -> prefs.moveRail(sources, "tube/subs", true))
                .as("a switched-off source's rail")
                .hasMessage("No rail tube/subs");
        assertThat(service.current().railOrder()).isEmpty();
    }

    /**
     * Two tabs move a rail at once: the other tab's move is saved after this one looked at the order the setup page
     * shows, and before this one is saved. Both moves stay.
     */
    @Test
    void aMoveSavedMeanwhileFromAnotherTabIsKept() {
        AtomicReference<Runnable> otherTab = new AtomicReference<>();
        SourcePreferencesService service = new SourcePreferencesService(
                new JsonFileSourceSettings(dir.resolve("sources.json")), properties, event -> { }) {
            @Override
            public synchronized SourcePreferences update(UnaryOperator<SourcePreferences> change) {
                Runnable move = otherTab.getAndSet(null);
                if (move != null) {
                    move.run();
                }
                return super.update(change);
            }
        };
        StoredRailPreferences prefs = new StoredRailPreferences(service, properties);
        otherTab.set(() -> prefs.moveRail(sources, "tube/subs", true));

        prefs.moveRail(sources, "jellyfin/next-up", true);

        assertThat(prefs.allRailsInOrder(sources)).containsExactly(NEXT_UP, RESUME, SUBS, LATEST);
    }

    @Test
    void intervalPrecedence() {
        SourcePreferencesService service = service(dir.resolve("sources.json"), properties);
        service.update(p -> p.withRefreshMinutes("tube", 10));
        StoredRailPreferences prefs = new StoredRailPreferences(service, properties);
        assertThat(prefs.refreshInterval(tube)).isEqualTo(Duration.ofMinutes(10));

        ContentProperties withPropertyOverride = new ContentProperties(
                new ContentProperties.Rails(false, Duration.ofSeconds(15), Duration.ofMinutes(1), 4,
                        Map.of("tube", Duration.ofMinutes(2))),
                new ContentProperties.Search(Duration.ofSeconds(8)), "de-DE", "DE");
        StoredRailPreferences withoutStored = new StoredRailPreferences(
                service(dir.resolve("other.json"), withPropertyOverride), withPropertyOverride);
        assertThat(withoutStored.refreshInterval(tube)).isEqualTo(Duration.ofMinutes(2));

        StoredRailPreferences plainDefault = new StoredRailPreferences(
                service(dir.resolve("plain.json"), properties), properties);
        assertThat(plainDefault.refreshInterval(tube)).isEqualTo(Duration.ofMinutes(60));
    }
}
