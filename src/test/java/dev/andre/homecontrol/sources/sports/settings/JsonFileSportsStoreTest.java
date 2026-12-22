package dev.andre.homecontrol.sources.sports.settings;

import dev.andre.homecontrol.storage.StorageException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(OutputCaptureExtension.class)
class JsonFileSportsStoreTest {

    @TempDir
    Path dir;

    private Path file() {
        return dir.resolve("sports.json");
    }

    @Test
    void aMissingFileIsEmpty() {
        assertThat(new JsonFileSportsStore(file()).load()).isEqualTo(SportsSettings.empty());
    }

    @Test
    void readsTheDocumentedShape() throws IOException {
        try (InputStream in = getClass().getResourceAsStream("/fixtures/sports/sports-v1.json")) {
            Files.write(file(), in.readAllBytes());
        }

        SportsSettings settings = new JsonFileSportsStore(file()).load();

        assertThat(settings.timeZone()).isEqualTo("Europe/Berlin");
        assertThat(settings.calendars()).hasSize(2);
        SportsSettings.CalendarEntry first = settings.calendars().get(0);
        assertThat(first.id()).isEqualTo("c-3f9a1c2b7d4e");
        assertThat(first.label()).isEqualTo("Bundesliga 2026/27");
        assertThat(first.host()).isEqualTo("calendar.example.org");
        assertThat(first.provider()).isEqualTo("dazn");
        assertThat(first.addedAt()).isEqualTo(Instant.parse("2026-09-16T10:00:00Z"));
        SportsSettings.CalendarEntry second = settings.calendars().get(1);
        assertThat(second.id()).isEqualTo("c-00000000000a");
        assertThat(second.provider()).isNull();
        assertThat(second.addedAt()).isEqualTo(Instant.EPOCH);

        assertThat(settings.keyKind()).isEqualTo(SportsSettings.KeyKind.FREE);
        assertThat(settings.competitions()).hasSize(2);
        SportsSettings.CompetitionEntry comp1 = settings.competitions().get(0);
        assertThat(comp1.leagueId()).isEqualTo("4331");
        assertThat(comp1.name()).isEqualTo("German Bundesliga");
        SportsSettings.CompetitionEntry comp2 = settings.competitions().get(1);
        assertThat(comp2.name()).isEqualTo("Competition 4328");
        assertThat(comp2.badge()).isNull();
        assertThat(comp2.provider()).isNull();
    }

    @Test
    void roundTripsAndWritesPrettyJson() throws IOException {
        try (InputStream in = getClass().getResourceAsStream("/fixtures/sports/sports-v1.json")) {
            Files.write(file(), in.readAllBytes());
        }
        JsonFileSportsStore store = new JsonFileSportsStore(file());
        SportsSettings loaded = store.load();

        store.save(loaded);

        assertThat(store.load()).isEqualTo(loaded);
        String text = Files.readString(file(), StandardCharsets.UTF_8);
        assertThat(text).contains("\"version\" : 1").contains("\"theSportsDb\" : {").contains("\"key\" : \"free\"")
                .doesNotContain("http://").doesNotContain("https://calendar");
    }

    @Test
    void writesAtomicallyAndLeavesNoTempFiles() throws IOException {
        JsonFileSportsStore store = new JsonFileSportsStore(file());
        store.save(SportsSettings.empty());

        try (var files = Files.list(dir)) {
            assertThat(files.map(p -> p.getFileName().toString())).containsExactly("sports.json");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "[]", "{\"version\":0}"})
    void malformedFilesAreNamedErrors(String content) throws IOException {
        Files.writeString(file(), content);

        var store = new JsonFileSportsStore(file());
        assertThatThrownBy(store::load)
                .isInstanceOf(StorageException.class)
                .hasMessageContaining(file().toString())
                .hasMessageContaining("fix or delete it");
    }

    @Test
    void theFileIsReadOnceAndThenServedFromMemory() throws IOException {
        JsonFileSportsStore store = new JsonFileSportsStore(file());
        store.save(SportsSettings.empty());
        store.load();

        Files.writeString(file(), "not json any more");

        assertThat(store.load()).isEqualTo(SportsSettings.empty());
    }

    @Test
    void newerVersionNamesTheReason() throws IOException {
        Files.writeString(file(), "{\"version\":2}");
        assertThatThrownBy(() -> new JsonFileSportsStore(file()).load())
                .hasMessageContaining("newer Home Control");
    }

    @Test
    void anOverlongCalendarLabelIsCutNotTheCalendarDropped() throws IOException {
        // Written by a version that took the host as the label without cutting it.
        String label = "a".repeat(70) + ".calendar.example.org";
        Files.writeString(file(), """
                {"version":1,"calendars":[{"id":"c-3f9a1c2b7d4e","label":"%s","host":"%s"}],
                 "theSportsDb":{"key":"free","competitions":[]}}""".formatted(label, label));

        SportsSettings settings = new JsonFileSportsStore(file()).load();

        assertThat(settings.calendars()).singleElement()
                .satisfies(entry -> assertThat(entry.label()).isEqualTo(label.substring(0, 80)));
    }

    @Test
    void invalidTimeZonesAreDropped() throws IOException {
        Files.writeString(file(), "{\"version\":1,\"timeZone\":\"Mars/Base\",\"calendars\":[],\"theSportsDb\":{\"key\":\"free\",\"competitions\":[]}}");

        assertThat(new JsonFileSportsStore(file()).load().timeZone()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"version\":1,\"calendars\":[{\"id\":\"c-3f9a1c2b7d4e\",\"label\":\"No host\"}]}",
            "{\"version\":1,\"calendars\":[{\"id\":\"c-3f9a1c2b7d4e\",\"label\":\"First\",\"host\":\"a.example.org\"},"
                    + "{\"id\":\"c-3f9a1c2b7d4e\",\"label\":\"Copied id\",\"host\":\"b.example.org\"}]}",
            "{\"version\":1,\"theSportsDb\":{\"competitions\":[{\"leagueId\":\"Bundesliga\",\"name\":\"No number\"}]}}",
            "{\"version\":1,\"theSportsDb\":{\"competitions\":[{\"leagueId\":\"4331\",\"name\":\"First\"},"
                    + "{\"leagueId\":\"4331\",\"name\":\"Copied id\"}]}}",
            "{\"version\":1,\"timeZone\":\"Europe/Berln\"}",
            "{\"version\":1,\"calendars\":[{\"id\":\"c-3f9a1c2b7d4e\",\"label\":\"Unknown service\","
                    + "\"host\":\"a.example.org\",\"provider\":\"hulu\"}]}",
            "{\"version\":1,\"theSportsDb\":{\"competitions\":[{\"leagueId\":\"4331\",\"provider\":\"hulu\"}]}}",
            "{\"version\":1,\"calendars\":\"none\"}",
            "{\"version\":1,\"theSportsDb\":{\"competitions\":4331}}"})
    void aFileWithSomethingSkippedIsKeptOnceBeforeTheNextSave(String original) throws IOException {
        Files.writeString(file(), original);
        JsonFileSportsStore store = new JsonFileSportsStore(file());

        store.save(store.load());
        store.save(SportsSettings.empty());

        assertThat(rejectedCopies()).singleElement().satisfies(copy -> assertThat(copy).hasContent(original));
    }

    /** A service that only a newer release knows: the household's choice is gone from the page, so the log says why. */
    @Test
    void anUnknownStreamingServiceIsNamedInTheLogAndLeavesTheCalendar(CapturedOutput output) throws IOException {
        Files.writeString(file(), """
                {"version":1,"calendars":[{"id":"c-3f9a1c2b7d4e","label":"League","host":"a.example.org","provider":"hulu"}]}""");

        SportsSettings settings = new JsonFileSportsStore(file()).load();

        assertThat(settings.calendars()).singleElement().satisfies(calendar -> {
            assertThat(calendar.label()).isEqualTo("League");
            assertThat(calendar.provider()).isNull();
        });
        assertThat(output.getAll()).contains("Dropping the streaming service hulu of the sports calendar at index 0");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"version\":1,\"timeZone\":null,\"calendars\":[{\"id\":\"c-3f9a1c2b7d4e\",\"label\":\"Kept\","
                    + "\"host\":\"a.example.org\",\"provider\":\"dazn\"}],\"theSportsDb\":{\"competitions\":null}}",
            "{\"version\":1,\"calendars\":[{\"id\":\"c-3f9a1c2b7d4e\",\"label\":\"No service\","
                    + "\"host\":\"a.example.org\",\"provider\":\"\"}]}",
            "{\"version\":1,\"timeZone\":\" \"}"})
    void aFileWithNothingSkippedIsNotKept(String original) throws IOException {
        Files.writeString(file(), original);
        JsonFileSportsStore store = new JsonFileSportsStore(file());

        store.save(store.load());

        assertThat(rejectedCopies()).isEmpty();
    }

    private List<Path> rejectedCopies() throws IOException {
        try (var files = Files.list(dir)) {
            return files.filter(file -> file.getFileName().toString().startsWith("sports.rejected-")).toList();
        }
    }
}
