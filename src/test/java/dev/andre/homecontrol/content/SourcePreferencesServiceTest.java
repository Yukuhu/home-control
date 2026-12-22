package dev.andre.homecontrol.content;

import dev.andre.homecontrol.core.content.SourcePreferences;
import dev.andre.homecontrol.storage.JsonFileSourceSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SourcePreferencesServiceTest {

    @TempDir
    Path dir;

    final List<Object> published = new ArrayList<>();
    final ApplicationEventPublisher events = published::add;
    final ContentProperties properties = new ContentProperties(
            new ContentProperties.Rails(false, java.time.Duration.ofSeconds(15), java.time.Duration.ofMinutes(1), 4, Map.of()),
            new ContentProperties.Search(java.time.Duration.ofSeconds(8)), "de-DE", "DE");

    private SourcePreferencesService service(Path file) {
        return new SourcePreferencesService(new JsonFileSourceSettings(file), properties, events);
    }

    @Test
    void currentUsesPropertyDefaultsWhenNothingIsStored() {
        SourcePreferencesService service = service(dir.resolve("sources.json"));

        SourcePreferences current = service.current();

        assertThat(current.locale()).isEqualTo("de-DE");
        assertThat(current.region()).isEqualTo("DE");
        assertThat(current.railOrder()).isEmpty();
    }

    @Test
    void theDefaultsAreTakenInAnyLetterCase() {
        ContentProperties lowerCase = new ContentProperties(properties.rails(), properties.search(), "en-us", "us");
        var service = new SourcePreferencesService(new JsonFileSourceSettings(dir.resolve("sources.json")), lowerCase, events);

        SourcePreferences current = service.current();

        assertThat(current.locale()).isEqualTo("en-US");
        assertThat(current.region()).isEqualTo("US");
    }

    @Test
    void updateWritesAndPublishes() {
        Path file = dir.resolve("sources.json");
        SourcePreferencesService service = service(file);

        SourcePreferences updated = service.update(prefs -> prefs.withSourceEnabled("jellyfin", false));

        assertThat(updated.disabledSources()).containsExactly("jellyfin");
        assertThat(published).hasSize(1).allSatisfy(e -> assertThat(e).isInstanceOf(SourcePreferencesChangedEvent.class));
        assertThat(new JsonFileSourceSettings(file).preferences()).contains(updated);
    }

    /** The rail cache reads the preferences under its own lock, and its listener takes it: no deadlock between them. */
    @Test
    void aChangeIsPublishedOnceTheServiceIsUnlocked() {
        List<Boolean> lockedWhilePublishing = new ArrayList<>();
        AtomicReference<SourcePreferencesService> service = new AtomicReference<>();
        service.set(new SourcePreferencesService(new JsonFileSourceSettings(dir.resolve("sources.json")), properties,
                event -> lockedWhilePublishing.add(Thread.holdsLock(service.get()))));

        service.get().update(prefs -> prefs.withSourceEnabled("jellyfin", false));

        assertThat(lockedWhilePublishing).containsExactly(false);
    }

    @Test
    void anInvalidUpdateWritesNothing() {
        Path file = dir.resolve("sources.json");
        SourcePreferencesService service = service(file);

        assertThatThrownBy(() -> service.update(prefs -> prefs.withRefreshMinutes("jellyfin", 0)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(new JsonFileSourceSettings(file).preferences()).isEmpty();
        assertThat(published).isEmpty();
    }

    @Test
    void aStreamingServiceThisVersionDoesNotOfferStopsNeitherReadsNorSaves() throws IOException {
        Path file = dir.resolve("sources.json");
        Files.writeString(file, """
                {"version":2,"sources":{},"preferences":{"locale":"en-GB","region":"GB",
                "providers":["netflix","hulu"]}}""");
        SourcePreferencesService service = service(file);

        assertThat(service.current().providers()).containsExactly("netflix");

        service.update(prefs -> prefs.withSourceEnabled("tmdb", false));

        assertThat(Files.readString(file)).contains("netflix").doesNotContain("hulu");
        assertThat(service.current().disabledSources()).containsExactly("tmdb");
    }

    @Test
    void preferencesSavedBeforeLocaleAndRegionExistedGetThePropertyDefaults() {
        Path file = dir.resolve("sources.json");
        JsonFileSourceSettings settings = new JsonFileSourceSettings(file);
        settings.putPreferences(new SourcePreferences(List.of(), java.util.Set.of(), java.util.Set.of("jellyfin"),
                Map.of(), null, "AT", List.of()));

        SourcePreferences noLocale = service(file).current();

        assertThat(noLocale.locale()).isEqualTo("de-DE");
        assertThat(noLocale.region()).isEqualTo("AT");
        assertThat(noLocale.disabledSources()).containsExactly("jellyfin");

        settings.putPreferences(new SourcePreferences(List.of(), java.util.Set.of(), java.util.Set.of(),
                Map.of(), "en-GB", null, List.of()));

        SourcePreferences noRegion = service(file).current();

        assertThat(noRegion.locale()).isEqualTo("en-GB");
        assertThat(noRegion.region()).isEqualTo("DE");
    }
}
