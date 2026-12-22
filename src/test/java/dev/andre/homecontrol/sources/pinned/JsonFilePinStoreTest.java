package dev.andre.homecontrol.sources.pinned;

import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.storage.StorageException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JsonFilePinStoreTest {

    @TempDir
    Path dir;

    private JsonFilePinStore store(String fileName) {
        return new JsonFilePinStore(dir.resolve(fileName));
    }

    @Test
    void aMissingFileHasNoPins() {
        assertThat(store("pinned.json").load()).isEmpty();
    }

    @Test
    void readsTheDocumentedShape() throws IOException {
        Path file = dir.resolve("pinned.json");
        try (InputStream in = getClass().getResourceAsStream("/fixtures/pinned/pinned-v1.json")) {
            Files.write(file, in.readAllBytes());
        }

        List<Pin> pins = new JsonFilePinStore(file).load();

        assertThat(pins).hasSize(3);
        Pin netflix = pins.get(0);
        assertThat(netflix.id()).isEqualTo("p-3f9a1c2b7d4e");
        assertThat(netflix.url()).isEqualTo(URI.create("https://www.netflix.com/title/80057281"));
        assertThat(netflix.service()).isEqualTo("netflix");
        assertThat(netflix.title()).isEqualTo("Stranger Things");
        assertThat(netflix.subtitle()).isEqualTo("Netflix");
        assertThat(netflix.artwork()).isEqualTo(URI.create("https://image.tmdb.org/t/p/w342/49WJfeN0moxb9IPfGn8AIqMGskD.jpg"));
        assertThat(netflix.kind()).isEqualTo(ContentKind.VIDEO);
        assertThat(netflix.upgradeOf()).isEqualTo("tmdb/tv-66732");
        assertThat(netflix.createdAt()).isEqualTo(Instant.parse("2026-09-16T10:00:00Z"));

        Pin dazn = pins.get(1);
        assertThat(dazn.id()).isEqualTo("p-00000000000a");
        assertThat(dazn.service()).isEqualTo("dazn");
        assertThat(dazn.subtitle()).isNull();
        assertThat(dazn.artwork()).isNull();
        assertThat(dazn.upgradeOf()).isNull();

        Pin evilArt = pins.get(2);
        assertThat(evilArt.id()).isEqualTo("p-00000000000c");
        assertThat(evilArt.artwork()).isNull();
        assertThat(evilArt.upgradeOf()).isNull();

        assertThat(pins).extracting(Pin::id).doesNotContain("p-00000000000b");
    }

    @Test
    void roundTripsAndWritesPrettyJson() throws IOException {
        Path file = dir.resolve("pinned.json");
        JsonFilePinStore store = new JsonFilePinStore(file);
        List<Pin> pins = List.of(new Pin("p-aaaaaaaaaaaa", URI.create("https://www.netflix.com/title/1"),
                "netflix", "A Title", "Netflix", null, ContentKind.VIDEO, null, Instant.parse("2026-09-16T10:00:00Z")));

        store.save(pins);
        List<Pin> loaded = store.load();
        store.save(loaded);

        assertThat(store.load()).isEqualTo(loaded);
        String text = Files.readString(file, StandardCharsets.UTF_8);
        assertThat(text).contains("\"version\" : 1").contains("\"pins\" : [");
    }

    @Test
    void writesAtomicallyAndLeavesNoTempFiles() throws IOException {
        JsonFilePinStore store = store("pinned.json");
        store.save(List.of());

        try (var files = Files.list(dir)) {
            assertThat(files.map(p -> p.getFileName().toString()).toList()).containsExactly("pinned.json");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "[]", "{\"pins\":[]}", "{\"version\":1,\"pins\":\"none\"}",
            "{\"version\":1,\"Pins\":[{\"id\":\"p-00000000000a\",\"url\":\"https://example.org/1\",\"title\":\"Misnamed\"}]}"})
    void malformedFilesAreNamedErrors(String content) throws IOException {
        Path file = dir.resolve("pinned.json");
        Files.writeString(file, content);

        var store = new JsonFilePinStore(file);
        assertThatThrownBy(store::load)
                .isInstanceOf(StorageException.class)
                .hasMessageContaining(file.toString())
                .hasMessageContaining("fix or delete it");
    }

    @Test
    void aNewerVersionNamesTheReason() throws IOException {
        Path file = dir.resolve("pinned.json");
        Files.writeString(file, "{\"version\":2,\"pins\":[]}");

        assertThatThrownBy(new JsonFilePinStore(file)::load)
                .isInstanceOf(StorageException.class)
                .hasMessageContaining(file.toString())
                .hasMessageContaining("newer Home Control");
    }

    @Test
    void anOlderVersionWithoutAMigrationIsUnreadable() throws IOException {
        Path file = dir.resolve("pinned.json");
        Files.writeString(file, "{\"version\":0,\"pins\":[]}");

        assertThatThrownBy(new JsonFilePinStore(file)::load)
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("fix or delete it");
    }

    @Test
    void theFileIsReadOnceAndThenServedFromMemory() throws IOException {
        Path file = dir.resolve("pinned.json");
        JsonFilePinStore store = new JsonFilePinStore(file);
        store.save(List.of());
        store.load();

        Files.writeString(file, "not json any more");

        assertThat(store.load()).isEmpty();
    }

    @Test
    void duplicateIdsKeepTheFirst() {
        Path file = dir.resolve("pinned.json");
        String json = """
                {"version":1,"pins":[
                  {"id":"p-aaaaaaaaaaaa","url":"https://example.org/1","title":"First","kind":"VIDEO"},
                  {"id":"p-aaaaaaaaaaaa","url":"https://example.org/2","title":"Second","kind":"VIDEO"}
                ]}""";
        try {
            Files.writeString(file, json);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }

        List<Pin> pins = new JsonFilePinStore(file).load();

        assertThat(pins).hasSize(1);
        assertThat(pins.get(0).title()).isEqualTo("First");
    }

    @Test
    void entriesWithoutAnIdTitleOrKnownKindAreSkippedAndOddFieldsAreDropped() throws IOException {
        Path file = dir.resolve("pinned.json");
        Files.writeString(file, """
                {"version":1,"pins":[
                  {"id":"not-an-id","url":"https://example.org/1","title":"No id"},
                  {"id":"p-00000000000a","url":"https://example.org/2","title":" "},
                  {"id":"p-00000000000c","url":"https://example.org/4","title":"Odd kind","kind":"PODCAST"},
                  {"id":"p-00000000000d","url":"https://example.org/5","title":"Kept","kind":null,
                   "artwork":"https://bad host/a.png","subtitle":42,"upgradeOf":7,"createdAt":"yesterday"},
                  {"id":"p-00000000000e","url":"https://example.org/6","title":"Local art","artwork":"/sources/x.png"}
                ]}
                """);

        List<Pin> pins = new JsonFilePinStore(file).load();

        assertThat(pins).extracting(Pin::title).containsExactly("Kept", "Local art");
        Pin kept = pins.getFirst();
        assertThat(kept.kind()).isEqualTo(ContentKind.VIDEO);
        assertThat(kept.artwork()).isNull();
        assertThat(kept.subtitle()).isNull();
        assertThat(kept.upgradeOf()).isNull();
        assertThat(kept.createdAt()).isEqualTo(Instant.EPOCH);
        assertThat(pins.getLast().artwork()).isEqualTo(URI.create("/sources/x.png"));
    }

    /**
     * A pin whose link was mistyped by hand, one of a kind only a newer release knows, or one with a copied id is
     * skipped. The next pin saved in the app must not be the end of it.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "{\"id\":\"p-00000000000b\",\"url\":\"htps://example.org/2\",\"title\":\"Mistyped\"}",
            "{\"id\":\"p-00000000000b\",\"url\":\"https://example.org/2\",\"title\":\"New kind\",\"kind\":\"PODCAST\"}",
            "{\"id\":\"p-00000000000a\",\"url\":\"https://example.org/2\",\"title\":\"Copied id\"}"})
    void aFileWithASkippedPinIsKeptOnceBeforeTheNextSave(String skipped) throws IOException {
        String original = """
                {"version":1,"pins":[{"id":"p-00000000000a","url":"https://example.org/1","title":"Kept"},%s]}"""
                .formatted(skipped);
        Files.writeString(dir.resolve("pinned.json"), original);
        JsonFilePinStore store = store("pinned.json");
        List<Pin> pins = store.load();
        assertThat(pins).extracting(Pin::title).containsExactly("Kept");

        store.save(pins);
        store.save(List.of());

        assertThat(rejectedCopies()).singleElement().satisfies(copy -> assertThat(copy).hasContent(original));
    }

    @Test
    void aFileWithoutASkippedPinIsNotKept() throws IOException {
        Files.writeString(dir.resolve("pinned.json"), """
                {"version":1,"pins":[{"id":"p-00000000000a","url":"https://example.org/1","title":"Kept",
                 "artwork":"https://bad host/a.png"}]}""");
        JsonFilePinStore store = store("pinned.json");
        store.load();

        store.save(List.of());

        assertThat(rejectedCopies()).isEmpty();
    }

    /** An older version saved a source's title uncut when a link was pinned for its item. */
    @Test
    void aTitleSavedTooLongIsShortenedInsteadOfLosingThePin() throws IOException {
        Path file = dir.resolve("pinned.json");
        Files.writeString(file, """
                {"version":1,"pins":[
                  {"id":"p-00000000000a","url":"https://example.org/1","title":"%s","upgradeOf":"tmdb/tv-1"},
                  {"id":"p-00000000000b","url":"https://example.org/2","title":"%s"}
                ]}
                """.formatted("t".repeat(121), "t".repeat(120)));

        List<Pin> pins = new JsonFilePinStore(file).load();

        assertThat(pins).extracting(Pin::title).containsExactly("t".repeat(119) + "…", "t".repeat(120));
        assertThat(pins.getFirst().upgradeOf()).isEqualTo("tmdb/tv-1");
    }

    private List<Path> rejectedCopies() throws IOException {
        try (var files = Files.list(dir)) {
            return files.filter(file -> file.getFileName().toString().startsWith("pinned.rejected-")).toList();
        }
    }
}
