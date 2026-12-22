package dev.andre.homecontrol.storage;

import dev.andre.homecontrol.testsupport.RefusedWrites;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

class VersionedJsonFileTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    record Note(String text) {
    }

    @FunctionalInterface
    interface ThrowingRunnable {
        void run() throws IOException;
    }

    @TempDir
    Path dir;

    private Path path() {
        return dir.resolve("notes.json");
    }

    private VersionedJsonFile<Note> notes() {
        return new VersionedJsonFile<>(path(), "the notes", 3, () -> new Note(""),
                root -> new Note(root.path("text").asString()),
                note -> MAPPER.createObjectNode().put("text", note.text()))
                .migrate(1, v1 -> MAPPER.createObjectNode().put("version", 2).put("body", v1.path("note").asString()))
                .migrate(2, v2 -> MAPPER.createObjectNode().put("version", 3).put("text", v2.path("body").asString()));
    }

    @Test
    void aMissingFileIsEmptyAndNotCreated() {
        assertThat(notes().read()).isEqualTo(new Note(""));
        assertThat(path()).doesNotExist();
    }

    @Test
    void anUpdateWritesTheVersionFirstAndIsReadBack() throws Exception {
        VersionedJsonFile<Note> notes = notes();

        notes.update(note -> new Note("milk"));

        JsonNode root = MAPPER.readTree(Files.readAllBytes(path()));
        List<String> names = new ArrayList<>(root.propertyNames());
        assertThat(names).containsExactly("version", "text");
        assertThat(root.path("version").asInt()).isEqualTo(3);
        assertThat(notes().read()).isEqualTo(new Note("milk"));
    }

    @Test
    void theSnapshotIsTheValueLastWritten() throws Exception {
        VersionedJsonFile<Note> notes = notes();
        notes.write(new Note("milk"));

        Files.writeString(path(), "{\"version\":3,\"text\":\"changed behind its back\"}");

        assertThat(notes.read()).isEqualTo(new Note("milk"));
    }

    @Test
    void anOlderVersionMigratesStepByStepAndKeepsItsOriginalOnce() throws Exception {
        Files.writeString(path(), "{\"version\":1,\"note\":\"bread\"}");

        assertThat(notes().read()).isEqualTo(new Note("bread"));

        assertThat(dir.resolve("notes.v1.json")).hasContent("{\"version\":1,\"note\":\"bread\"}");
        assertThat(MAPPER.readTree(Files.readAllBytes(path())).path("version").asInt()).isEqualTo(3);

        Files.writeString(path(), "{\"version\":1,\"note\":\"later\"}");
        assertThat(notes().read()).isEqualTo(new Note("later"));
        assertThat(dir.resolve("notes.v1.json")).hasContent("{\"version\":1,\"note\":\"bread\"}");
    }

    private VersionedJsonFile<List<String>> words() {
        return words(() -> { });
    }

    /**
     * A list of words whose reader takes only those in lower case, and says so when it skipped one.
     * {@code beforeSaving} runs once the document to save is known, and so after the copy.
     */
    private VersionedJsonFile<List<String>> words(ThrowingRunnable beforeSaving) {
        AtomicReference<VersionedJsonFile<List<String>>> file = new AtomicReference<>();
        file.set(new VersionedJsonFile<List<String>>(dir.resolve("words.json"), "the words", 2, List::of,
                root -> {
                    List<String> read = root.path("words").valueStream().map(JsonNode::asString)
                            .filter(word -> word.equals(word.toLowerCase(Locale.ROOT))).toList();
                    if (read.size() < root.path("words").size()) {
                        file.get().keepBeforeNextWrite();
                    }
                    return read;
                },
                words -> {
                    try {
                        beforeSaving.run();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                    ObjectNode root = MAPPER.createObjectNode();
                    words.forEach(root.putArray("words")::add);
                    return root;
                })
                .migrate(1, v1 -> ((ObjectNode) v1.deepCopy()).put("version", 2))
                .redactBackup(root -> {
                    ((ObjectNode) root).remove("secret");
                    return root;
                }));
        return file.get();
    }

    private List<Path> rejected() throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(file -> file.getFileName().toString().matches("words\\.rejected-\\d+\\.json")).toList();
        }
    }

    @Test
    void aFileWhoseReaderSkippedSomethingIsKeptOnceBeforeTheNextWrite() throws Exception {
        String original = "{\"version\":2,\"words\":[\"milk\",\"BREAD\"]}";
        Files.writeString(dir.resolve("words.json"), original);
        VersionedJsonFile<List<String>> words = words();

        assertThat(words.read()).containsExactly("milk");
        assertThat(rejected()).as("reading alone changes nothing").isEmpty();
        assertThat(dir.resolve("words.json")).hasContent(original);

        words.write(List.of("milk", "eggs"));
        words.write(List.of("milk"));

        assertThat(rejected()).singleElement().satisfies(copy -> {
            assertThat(copy).hasContent(original);
            if (Files.getFileStore(copy).supportsFileAttributeView("posix")) {
                assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(copy))).isEqualTo("rw-------");
            }
        });
        assertThat(words().read()).containsExactly("milk");
    }

    @Test
    void aFileReadWholeIsNotKept() throws Exception {
        Files.writeString(dir.resolve("words.json"), "{\"version\":2,\"words\":[\"milk\"]}");

        words().update(words -> List.of("eggs"));

        assertThat(rejected()).isEmpty();
    }

    @Test
    void aSecondDamagedFileGetsACopyOfItsOwn() throws Exception {
        for (String word : List.of("BREAD", "EGGS")) {
            Files.writeString(dir.resolve("words.json"), "{\"version\":2,\"words\":[\"" + word + "\"]}");
            words().update(words -> List.of());
        }

        assertThat(rejected()).extracting(Files::readString)
                .containsExactlyInAnyOrder("{\"version\":2,\"words\":[\"BREAD\"]}", "{\"version\":2,\"words\":[\"EGGS\"]}");
    }

    @Test
    void anOlderFileWhoseReaderSkippedSomethingIsKeptWithoutWhatItsBackupLeavesOut() throws Exception {
        Files.writeString(dir.resolve("words.json"), "{\"version\":1,\"secret\":\"s3cret\",\"words\":[\"BREAD\"]}");

        assertThat(words().read()).isEmpty();

        assertThat(rejected()).singleElement()
                .satisfies(copy -> assertThat(Files.readString(copy)).contains("BREAD").doesNotContain("s3cret"));
    }

    @Test
    void aFileThatIsGoneBeforeTheNextWriteLeavesNothingToKeep() throws Exception {
        Files.writeString(dir.resolve("words.json"), "{\"version\":2,\"words\":[\"BREAD\"]}");
        VersionedJsonFile<List<String>> words = words();
        words.read();
        Files.delete(dir.resolve("words.json"));

        words.write(List.of("milk"));

        assertThat(rejected()).isEmpty();
        assertThat(words().read()).containsExactly("milk");
    }

    @Test
    void aFileThatCannotBeKeptIsNotWrittenOver() throws Exception {
        Path file = dir.resolve("words.json");
        Files.writeString(file, "{\"version\":2,\"words\":[\"milk\",\"BREAD\"]}");
        VersionedJsonFile<List<String>> words = words();
        words.read();
        // A directory in its place cannot be read, whoever runs the test.
        Files.delete(file);
        Files.createDirectory(file);

        List<String> next = List.of("eggs");
        assertThatThrownBy(() -> words.write(next))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("Could not keep " + file + " as " + dir.resolve("words.rejected-"));

        assertThat(words.read()).containsExactly("milk");
        assertThat(file).isDirectory();
    }

    /**
     * The disk fills up between the copy and the save. The store asks for the copy again before each attempt, as the
     * source settings do, and each attempt would then fill the disk with one more copy of the same file.
     */
    @Test
    void aSaveTriedAgainAfterItFailedMakesNoFurtherCopy() throws Exception {
        Path file = dir.resolve("words.json");
        Path aside = dir.resolve("aside.json");
        String original = "{\"version\":2,\"words\":[\"milk\",\"BREAD\"]}";
        Files.writeString(file, original);
        AtomicBoolean refuse = new AtomicBoolean(true);
        VersionedJsonFile<List<String>> words = words(() -> {
            if (refuse.get()) {
                // A directory in its place cannot be replaced by a file, whoever runs the test.
                Files.move(file, aside);
                Files.createDirectories(file.resolve("not-empty"));
            }
        });
        words.read();
        List<String> next = List.of("eggs");
        for (int attempt = 0; attempt < 2; attempt++) {
            words.keepBeforeNextWrite();
            assertThatThrownBy(() -> words.write(next)).isInstanceOf(StorageException.class)
                    .hasMessageStartingWith("Could not write the words to " + file);
            Files.delete(file.resolve("not-empty"));
            Files.delete(file);
            Files.move(aside, file);
        }

        refuse.set(false);
        words.keepBeforeNextWrite();
        words.write(next);

        assertThat(rejected()).singleElement().satisfies(copy -> assertThat(copy).hasContent(original));
        assertThat(words().read()).containsExactly("eggs");
    }

    /** Edited by hand while the app runs, against the advice. A save must not replace it, nor blame the mount. */
    @Test
    void aFileBrokenSinceItWasReadIsNamedUnreadableAndNotWrittenOver() throws Exception {
        Path file = dir.resolve("words.json");
        Files.writeString(file, "{\"version\":2,\"words\":[\"milk\",\"BREAD\"]}");
        VersionedJsonFile<List<String>> words = words();
        words.read();
        String broken = "{\"version\":2,\"words\":[\"milk\",\"bread\",]}";
        Files.writeString(file, broken);

        List<String> next = List.of("eggs");
        assertThatThrownBy(() -> words.write(next)).isInstanceOf(StorageException.class)
                .hasMessage("Could not read the words in " + file + "; fix or delete it");

        assertThat(file).hasContent(broken);
        assertThat(rejected()).isEmpty();
    }

    @Test
    void aFileThatMayNotBeWrittenSaysWhy() {
        Path file = RefusedWrites.directory().resolve("notes.json");
        VersionedJsonFile<Note> notes = new VersionedJsonFile<>(file, "the notes", 1, () -> new Note(""),
                root -> new Note(""), note -> MAPPER.createObjectNode());
        Note milk = new Note("milk");

        assertThatThrownBy(() -> notes.write(milk)).isInstanceOf(StorageException.class)
                .satisfies(RefusedWrites.saysWhy("Could not write the notes to " + file));
    }

    @Test
    void aCopyThatMayNotBeWrittenSaysWhy() throws Exception {
        Files.writeString(path(), "{\"version\":1,\"note\":\"bread\"}");
        Files.writeString(dir.resolve("words.json"), "{\"version\":2,\"words\":[\"BREAD\"]}");
        VersionedJsonFile<List<String>> words = words();
        words.read();

        assertThat(RefusedWrites.whileReadOnly(dir, notes()::read)).isInstanceOf(StorageException.class)
                .satisfies(RefusedWrites.saysWhy("Could not keep " + path() + " as " + dir.resolve("notes.v1.json")
                        + " before migrating it"));
        assertThat(RefusedWrites.whileReadOnly(dir, () -> words.write(List.of())))
                .isInstanceOf(StorageException.class)
                .hasMessageStartingWith("Could not keep " + dir.resolve("words.json") + " as ")
                .hasMessageContaining(" before the first change to it: ")
                .hasMessageContaining("chown -R ");
    }

    @Test
    void aNewerVersionIsRefusedByName() throws Exception {
        Files.writeString(path(), "{\"version\":4}");

        assertThatThrownBy(notes()::read)
                .isInstanceOf(StorageException.class)
                .hasMessage("the notes in " + path() + " was written by a newer Home Control (version 4);"
                        + " upgrade Home Control or restore a backup");
    }

    @Test
    void unreadableJsonNamesTheFile() throws Exception {
        Files.writeString(path(), "not json");

        assertThatThrownBy(notes()::read)
                .isInstanceOf(StorageException.class)
                .hasMessage("Could not read the notes in " + path() + "; fix or delete it");
    }

    @Test
    void aVersionWithoutAStepIsUnreadable() throws Exception {
        Files.writeString(path(), "{\"version\":0}");

        assertThatThrownBy(notes()::read)
                .isInstanceOf(StorageException.class)
                .hasMessage("Could not read the notes in " + path() + "; fix or delete it");
    }

    @Test
    void aDocumentWithoutAVersionIsUnreadable() throws Exception {
        Files.writeString(path(), "{\"text\":\"milk\"}");

        assertThatThrownBy(notes()::read)
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("fix or delete it");
    }

    @Test
    void aReaderThatRejectsTheDocumentIsUnreadable() throws Exception {
        Files.writeString(path(), "{\"version\":3}");
        VersionedJsonFile<Note> strict = new VersionedJsonFile<>(path(), "the notes", 3, () -> new Note(""),
                root -> {
                    throw new IllegalArgumentException("text is required");
                }, note -> MAPPER.createObjectNode());

        assertThatThrownBy(strict::read).isInstanceOf(StorageException.class).hasMessageContaining("fix or delete it");
    }

    @Test
    void aCustomVersionLookupReadsFilesThatPredateTheField() throws Exception {
        Files.writeString(path(), "[\"eggs\"]");
        VersionedJsonFile<Note> notes = new VersionedJsonFile<>(path(), "the notes", 2, () -> new Note(""),
                root -> new Note(root.path("text").asString()),
                note -> MAPPER.createObjectNode().put("text", note.text()))
                .versionOf(root -> root.isArray() ? 1 : VersionedJsonFile.versionField(root))
                .migrate(1, array -> MAPPER.createObjectNode().put("text", array.path(0).asString()));

        assertThat(notes.read()).isEqualTo(new Note("eggs"));
        assertThat(dir.resolve("notes.v1.json")).hasContent("[\"eggs\"]");
    }

    @Test
    void deleteRemovesTheFileAndForgetsTheSnapshot() {
        VersionedJsonFile<Note> notes = notes();
        notes.write(new Note("milk"));

        notes.delete();

        assertThat(path()).doesNotExist();
        assertThat(notes.read()).isEqualTo(new Note(""));
    }

    @Test
    void writesAreOwnerOnly() throws Exception {
        assumeThat(dir.getFileSystem().supportedFileAttributeViews()).contains("posix");

        notes().write(new Note("milk"));

        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(path()))).isEqualTo("rw-------");
    }
}
