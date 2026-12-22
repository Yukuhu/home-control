package dev.andre.homecontrol.themes;

import dev.andre.homecontrol.storage.DataDirectory;
import dev.andre.homecontrol.testsupport.RefusedWrites;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;
import static dev.andre.homecontrol.themes.ThemeTestPackages.*;

@ExtendWith(OutputCaptureExtension.class)
class ThemeCatalogTest {
    /** A well-formed revision that no stored package has. */
    private static final String REVISION = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String FONT = "assets/font.woff2";
    @TempDir Path data;
    private ThemeCatalog catalog() { return new ThemeCatalog(new DataDirectory(data)); }
    /** Where a revision of these files keeps its source. */
    private Path source(String id, Map<String, byte[]> files) {
        return data.resolve("themes/packages/" + id + "/" + ThemeArchive.sourceRevision(files) + "/source");
    }
    private static String fontPath(ThemeDescriptor theme) { return theme.stylesheet().replace("theme.css", FONT); }

    @Test void installsRestartsUpdatesWithCompareAndSwapAndRetainsOneRevision() {
        ThemeCatalog catalog = catalog();
        byte[] original = zip(files("custom", ":root { color: #123; }"));
        var first = catalog.install(original, null);
        String firstRevision = first.revision();
        assertThat(catalog().require("custom").revision()).isEqualTo(first.revision());
        assertThatThrownBy(() -> catalog.install(original, firstRevision)).hasMessageContaining("already installed");
        byte[] update = zip(files("custom", ":root { color: #234; }"));
        assertThatThrownBy(() -> catalog.install(update, null)).isInstanceOf(ThemeException.class);
        var second = catalog.install(update, first.revision());
        assertThat(catalog.asset(first.stylesheet())).isPresent();
        assertThatThrownBy(() -> catalog.install(original, firstRevision)).isInstanceOf(ThemeException.class);
        var third = catalog.install(zip(files("custom", ":root { color: #345; }")), second.revision());
        assertThat(catalog.asset(first.stylesheet())).isEmpty();
        assertThat(catalog().asset(second.stylesheet())).isPresent();
        catalog.remove("custom");
        assertThat(catalog.asset(third.stylesheet())).isEmpty();
        assertThat(catalog().themes()).extracting(ThemeDescriptor::id).containsExactly("default", "cyberpunk");
    }

    @Test void readsNeverWaitForAnInstallOrRemovalInProgress() throws Exception {
        ThemeCatalog catalog = catalog();
        var installed = catalog.install(zip(files("custom", null)), null);
        try (var reader = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            // What install and remove hold for their whole run, unpacking and fsyncs included.
            synchronized (catalog) {
                var read = reader.submit(() -> {
                    assertThat(catalog.themes()).extracting(ThemeDescriptor::id).containsExactly("default", "cyberpunk", "custom");
                    assertThat(catalog.require("default").id()).isEqualTo("default");
                    assertThat(catalog.asset(installed.stylesheet())).isPresent();
                    assertThat(catalog.export("custom")).isNotEmpty();
                    return catalog.problems();
                });
                assertThat(read.get(5, java.util.concurrent.TimeUnit.SECONDS)).isEmpty();
            }
        }
    }

    @Test void aFailedChangeLeavesWhatReadersSeeUnchanged() {
        ThemeCatalog catalog = catalog();
        var installed = catalog.install(zip(files("custom", null)), null);
        byte[] update = zip(files("custom", ":root { color: #234; }"));
        assertThatThrownBy(() -> catalog.install(update, null)).isInstanceOf(ThemeException.class);
        assertThatThrownBy(() -> catalog.remove("default")).isInstanceOf(ThemeException.class);
        assertThat(catalog.require("custom")).isEqualTo(installed);
        assertThat(catalog.asset(installed.stylesheet())).isPresent();
    }

    @Test void exposesOnlyExactCommittedPresentationPaths() {
        ThemeCatalog catalog = catalog();
        var inspected = catalog.inspect(zip(files("custom", null)));
        assertThat(catalog.asset(inspected.descriptor(false).stylesheet())).isEmpty();
        var installed = catalog.install(zip(files("custom", null)), null);
        String path = installed.stylesheet();
        assertThat(catalog.asset(path)).isPresent();
        for (String attack : new String[] {path + "?x", path + "/", path.replace("theme.css", "theme.json"),
                path.replace("/custom/", "/%63ustom/"), path.replace("/custom/", "/custom//"),
                path.replace("theme.css", "../theme.css"), path.replace("theme.css", "LICENSE")}) {
            assertThat(catalog.asset(attack)).as(attack).isEmpty();
        }
    }

    @Test void removalNeverFollowsAReplacedPackageDirectoryOutsideThemeStorage() throws Exception {
        ThemeCatalog catalog = catalog();
        byte[] archive = zip(files("custom", null));
        catalog.install(archive, null);
        Path packageDirectory = data.resolve("themes/packages/custom");
        Path outside = data.resolve("unrelated");
        Files.move(packageDirectory, outside);
        Files.createSymbolicLink(packageDirectory, outside);

        catalog.remove("custom");

        try (var paths = Files.walk(outside)) {
            assertThat(paths.filter(path -> path.getFileName().toString().equals("theme.json"))).hasSize(1);
        }
        assertThat(catalog.problems()).anyMatch(problem -> problem.contains("could not be reclaimed"));
    }

    @Test void damagedCatalogKeepsBuiltinsAndRefusesMutationWithoutOverwriting() throws Exception {
        Files.createDirectories(data.resolve("themes"));
        Path registry = data.resolve("themes/catalog.json");
        Files.writeString(registry, "broken original");
        ThemeCatalog catalog = catalog();
        assertThat(catalog.themes()).hasSize(2);
        assertThat(catalog.problems()).isNotEmpty();
        byte[] candidate = zip(files("custom", null));
        assertThatThrownBy(() -> catalog.install(candidate, null)).isInstanceOf(ThemeException.class);
        assertThat(Files.readString(registry)).isEqualTo("broken original");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
        "{\"version\":1,\"themes\":[]}",
        "{\"version\":1,\"themes\":{\"Bad Id\":{\"current\":\"" + REVISION + "\"}}}",
        "{\"version\":1,\"themes\":{\"default\":{\"current\":\"" + REVISION + "\"}}}",
        "{\"version\":1,\"themes\":{\"custom\":{\"current\":\"not-a-revision\"}}}",
        "{\"version\":1,\"themes\":{\"custom\":{\"current\":\"" + REVISION + "\",\"previous\":\"old\"}}}"
    })
    void catalogEntriesThatNameNoImportedThemeKeepTheBuiltinsAndTheFile(String document) throws Exception {
        Files.createDirectories(data.resolve("themes"));
        Path registry = data.resolve("themes/catalog.json");
        Files.writeString(registry, document);

        ThemeCatalog catalog = catalog();

        assertThat(catalog.themes()).hasSize(2);
        assertThat(catalog.problems()).isNotEmpty();
        assertThat(Files.readString(registry)).isEqualTo(document);
    }

    @Test void failedCatalogWriteKeepsOldRevisionAndDoesNotExposeCandidate() throws Exception {
        ThemeCatalog catalog = catalog();
        var original = catalog.install(zip(files("custom", ":root { color: #123; }")), null);
        Path registry = data.resolve("themes/catalog.json");
        Files.delete(registry);
        Files.createDirectory(registry);
        byte[] candidate = zip(files("custom", ":root { color: #234; }"));
        var reviewed = catalog.inspect(candidate);
        String originalRevision = original.revision();
        assertThatThrownBy(() -> catalog.install(candidate, originalRevision)).isInstanceOf(ThemeException.class);
        assertThat(catalog.require("custom").revision()).isEqualTo(original.revision());
        assertThat(catalog.asset(reviewed.descriptor(false).stylesheet())).isEmpty();
        assertThat(catalog.asset(original.stylesheet())).isPresent();
    }

    @Test void capsImportedThemeCount() {
        ThemeCatalog catalog = catalog();
        for (int i = 0; i < 32; i++) catalog.install(zip(files("custom-" + i, null)), null);
        byte[] extra = zip(files("custom-extra", null));
        assertThatThrownBy(() -> catalog.install(extra, null)).isInstanceOf(ThemeException.class)
                .satisfies(e -> assertThat(((ThemeException) e).status()).isEqualTo(507));
        assertThat(catalog.themes()).hasSize(34);
    }
    @Test void storageQuotaCountsRetainedAndUncommittedFiles() throws Exception {
        ThemeCatalog catalog = catalog();
        Path orphan = data.resolve("themes/uncommitted.bin");
        Files.createDirectories(orphan.getParent());
        try (var file = new java.io.RandomAccessFile(orphan.toFile(), "rw")) { file.setLength(256L * 1024 * 1024); }
        byte[] candidate = zip(files("custom", null));
        assertThatThrownBy(() -> catalog.install(candidate, null)).isInstanceOf(ThemeException.class)
                .satisfies(e -> assertThat(((ThemeException) e).status()).isEqualTo(507));
        assertThat(catalog.themes()).hasSize(2);
    }

    @Test void damagedPackageIsExcludedWithoutLosingBuiltinsOrOtherImports() throws Exception {
        ThemeCatalog catalog = catalog();
        var theme = catalog.install(zip(files("custom", null)), null);
        catalog.install(zip(files("another", null)), null);
        try (var paths = Files.walk(data.resolve("themes/packages/custom"))) {
            Files.writeString(paths.filter(path -> path.getFileName().toString().equals("theme.json")).findFirst().orElseThrow(), "bad");
        }
        ThemeCatalog restarted = catalog();
        assertThat(restarted.themes()).extracting(ThemeDescriptor::id).containsExactly("default", "cyberpunk", "another");
        assertThat(restarted.problems()).isNotEmpty();
        assertThat(restarted.asset(theme.stylesheet())).isEmpty();
    }

    @Test void assetAndPackageByteArraysCannotMutateInstalledState() {
        ThemeCatalog catalog = catalog();
        var descriptor = catalog.require("cyberpunk");
        var original = read(catalog.asset(descriptor.stylesheet()).orElseThrow());
        var leaked = read(catalog.asset(descriptor.stylesheet()).orElseThrow());
        leaked[0] = 0;
        assertThat(read(catalog.asset(descriptor.stylesheet()).orElseThrow())).isEqualTo(original);
        var reviewed = catalog.inspect(zip(files("custom", null)));
        var manifest = reviewed.files().get("theme.json");
        manifest[0] = 0;
        assertThat(reviewed.files().get("theme.json")[0]).isEqualTo((byte) '{');
    }

    @Test void reloadRecompilesSourceStoredByAnEarlierCompilerWithoutTrustingItsCss() throws Exception {
        var source = files("custom", ":root { color: #123456; }");
        String sourceRevision = ThemeArchive.sourceRevision(source);
        Path revision = data.resolve("themes/packages/custom/" + sourceRevision);
        for (var file : source.entrySet()) {
            Path path = revision.resolve("source").resolve(file.getKey());
            Files.createDirectories(path.getParent());
            Files.write(path, file.getValue());
        }
        Files.writeString(revision.resolve("theme.css"), "legacy compiler output must never be served");
        Files.writeString(data.resolve("themes/catalog.json"), "{\"version\":1,\"themes\":{\"custom\":{\"current\":\"" + sourceRevision + "\"}}}");
        ThemeCatalog catalog = catalog();
        var current = catalog.require("custom");
        assertThat(catalog.problems()).isEmpty();
        String compiled = new String(read(catalog.asset(current.stylesheet()).orElseThrow()), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(compiled).contains("#123456").doesNotContain("legacy compiler");
        assertThat(catalog.install(zip(files("custom", ":root { color: #abcdef; }")), current.revision()).revision())
                .isNotEqualTo(current.revision());
    }

    @Test void anImportedAssetIsReadFromItsStoredFile() throws Exception {
        ThemeCatalog catalog = catalog();
        var files = withFont(files("custom", ""));
        var installed = catalog.install(zip(files), null);
        ThemeAsset font = catalog.asset(fontPath(installed)).orElseThrow();
        Path stored = source("custom", files).resolve(FONT);
        assertThat(read(font)).isEqualTo(font());
        assertThat(font.length()).isEqualTo(Files.size(stored));
        Files.delete(stored);
        assertThatThrownBy(font::open).isInstanceOf(ThemeAsset.Unreadable.class)
                .cause().isInstanceOf(NoSuchFileException.class);
        assertThat(read(catalog.asset(installed.stylesheet()).orElseThrow())).isNotEmpty();
    }

    @Test void aRestartServesEachRevisionFromItsOwnFiles() throws Exception {
        ThemeCatalog catalog = catalog();
        var original = withFont(files("custom", ":root { color: #123; }"));
        var first = catalog.install(zip(original), null);
        var second = catalog.install(zip(withFont(files("custom", ":root { color: #234; }"))), first.revision());
        ThemeCatalog restarted = catalog();
        assertThat(read(restarted.asset(fontPath(first)).orElseThrow())).isEqualTo(font());
        assertThat(read(restarted.asset(fontPath(second)).orElseThrow())).isEqualTo(font());
        Files.delete(source("custom", original).resolve(FONT));
        ThemeAsset older = restarted.asset(fontPath(first)).orElseThrow();
        assertThatThrownBy(older::open).isInstanceOf(ThemeAsset.Unreadable.class)
                .cause().isInstanceOf(NoSuchFileException.class);
        assertThat(read(restarted.asset(fontPath(second)).orElseThrow())).isEqualTo(font());
    }

    @Test void aStoredAssetThatBecameASymbolicLinkIsNotFollowed() throws Exception {
        ThemeCatalog catalog = catalog();
        var files = withFont(files("custom", ""));
        var installed = catalog.install(zip(files), null);
        Path stored = source("custom", files).resolve(FONT);
        Path outside = Files.write(data.resolve("outside.woff2"), font());
        Files.delete(stored);
        Files.createSymbolicLink(stored, outside);
        ThemeAsset font = catalog.asset(fontPath(installed)).orElseThrow();
        assertThatThrownBy(font::open).isInstanceOf(ThemeAsset.Unreadable.class)
                .cause().hasMessageContaining("symbolic link");
    }

    @Test void exportReadsTheStoredSource() {
        ThemeCatalog catalog = catalog();
        var files = withFont(files("custom", ""));
        catalog.install(zip(files), null);
        Map<String, byte[]> exported = unzip(catalog().export("custom"));
        assertThat(exported).containsOnlyKeys(files.keySet())
                .containsEntry(FONT, font())
                .containsEntry("theme.css", files.get("theme.css"));
        assertThat(new String(exported.get("tokens.json"), StandardCharsets.UTF_8)).contains("\"theme-color\"");
    }

    @Test void anExportOfAStoredSourceThatChangedIsRefused() throws Exception {
        ThemeCatalog catalog = catalog();
        var files = files("custom", null);
        catalog.install(zip(files), null);
        Files.writeString(source("custom", files).resolve("LICENSE"), "Another licence");
        assertThatThrownBy(() -> catalog.export("custom")).isInstanceOf(ThemeException.class)
                .hasMessageContaining("changed").satisfies(e -> assertThat(((ThemeException) e).status()).isEqualTo(409));
    }

    @Test void anExportOfASourceThatGoesWhileItIsWalkedIsNotFound() {
        ThemeCatalog catalog = catalogWhoseWalkFailsAtAssets(new NoSuchFileException("assets"));
        catalog.install(zip(withFont(files("custom", ""))), null);
        assertThatThrownBy(() -> catalog.export("custom")).isInstanceOf(ThemeException.class)
                .satisfies(e -> assertThat(((ThemeException) e).status()).isEqualTo(404));
    }

    @Test void anExportOfASourceThatCannotBeWalkedIsRefused() {
        ThemeCatalog catalog = catalogWhoseWalkFailsAtAssets(new AccessDeniedException("assets"));
        catalog.install(zip(withFont(files("custom", ""))), null);
        assertThatThrownBy(() -> catalog.export("custom")).isInstanceOf(ThemeException.class)
                .hasMessageContaining("changed").satisfies(e -> assertThat(((ThemeException) e).status()).isEqualTo(409));
    }

    @Test void anExportOfASourceWhoseFileGoesAfterItWasListedIsNotFound() {
        // As when a removal deletes the font after the export's walk has listed it but before the export reads it.
        ThemeCatalog catalog = new ThemeCatalog(new DataDirectory(data), source -> {
            List<Path> listed;
            try (var paths = Files.walk(source)) {
                listed = paths.toList();
            }
            Files.delete(source.resolve(FONT));
            return listed.stream();
        });
        catalog.install(zip(withFont(files("custom", ""))), null);
        assertThatThrownBy(() -> catalog.export("custom")).isInstanceOf(ThemeException.class)
                .hasMessage("Theme was not found.").satisfies(e -> assertThat(((ThemeException) e).status()).isEqualTo(404));
    }

    /**
     * Its walks of a stored source fail as Files.walk does when assets/ goes, or cannot be read, after its parent was
     * listed: as when a removal deletes the source an export is reading, or assets/ belongs to another user.
     */
    private ThemeCatalog catalogWhoseWalkFailsAtAssets(java.io.IOException failure) {
        return new ThemeCatalog(new DataDirectory(data), source -> Files.walk(source).map(path -> {
            if (path.endsWith("assets")) throw new java.io.UncheckedIOException(failure);
            return path;
        }));
    }

    @Test void anExportOfASourceThatIsGoneIsNotFound() throws Exception {
        ThemeCatalog catalog = catalog();
        var files = files("custom", null);
        catalog.install(zip(files), null);
        try (var paths = Files.walk(source("custom", files))) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
        }
        assertThatThrownBy(() -> catalog.export("custom")).isInstanceOf(ThemeException.class)
                .satisfies(e -> assertThat(((ThemeException) e).status()).isEqualTo(404));
    }

    @Test void aRestartRemovesStagingLeftByACrashedInstall() throws Exception {
        var installed = catalog().install(zip(files("custom", null)), null);
        Path staging = Files.createDirectories(data.resolve("themes/packages/custom/.staging-123/source"));
        Files.writeString(staging.resolve("LICENSE"), "MIT license");
        Path other = Files.createDirectories(data.resolve("themes/packages/other/.staging-9"));
        ThemeCatalog restarted = catalog();
        assertThat(staging.getParent()).doesNotExist();
        assertThat(other).doesNotExist();
        assertThat(restarted.asset(installed.stylesheet())).isPresent();
    }

    @Test void aRestartRemovesRevisionsTheCatalogNoLongerNames() throws Exception {
        ThemeCatalog catalog = catalog();
        var original = files("custom", ":root { color: #123; }");
        var first = catalog.install(zip(original), null);
        catalog.install(zip(files("custom", ":root { color: #234; }")), first.revision());
        Path copy = data.resolve("themes/packages/custom/" + "b".repeat(64));
        copyTree(source("custom", original).getParent(), copy);
        Path ghost = Files.createDirectories(data.resolve("themes/packages/ghost/" + REVISION + "/source"));
        ThemeCatalog restarted = catalog();
        assertThat(copy).doesNotExist();
        assertThat(ghost.getParent().getParent()).doesNotExist();
        assertThat(source("custom", original)).isDirectory();
        assertThat(restarted.problems()).isEmpty();
    }

    @Test void aRestartKeepsBothRevisionsTheCatalogNames() {
        ThemeCatalog catalog = catalog();
        var original = files("custom", ":root { color: #123; }");
        var update = files("custom", ":root { color: #234; }");
        var first = catalog.install(zip(original), null);
        var second = catalog.install(zip(update), first.revision());
        ThemeCatalog restarted = catalog();
        assertThat(source("custom", original)).isDirectory();
        assertThat(source("custom", update)).isDirectory();
        assertThat(restarted.asset(first.stylesheet())).isPresent();
        assertThat(restarted.asset(second.stylesheet())).isPresent();
    }

    @Test void aRestartRemovesATemporaryCatalogLeftByACrashedWrite() throws Exception {
        catalog().install(zip(files("custom", null)), null);
        Path temporary = Files.writeString(data.resolve("themes/.catalog.json-42.tmp"), "{\"version\":1,\"themes\":{}}");
        ThemeCatalog restarted = catalog();
        assertThat(temporary).doesNotExist();
        assertThat(data.resolve("themes/catalog.json")).isRegularFile();
        assertThat(restarted.themes()).extracting(ThemeDescriptor::id).contains("custom");
    }

    @Test void aRestartWithoutACatalogKeepsEveryRevision() throws Exception {
        var files = files("custom", null);
        catalog().install(zip(files), null);
        Files.delete(data.resolve("themes/catalog.json"));
        Path staging = Files.createDirectories(data.resolve("themes/packages/custom/.staging-5"));
        catalog();
        assertThat(source("custom", files)).isDirectory();
        assertThat(staging).doesNotExist();
    }

    @Test void aRestartWithADamagedCatalogRemovesOnlyStaging() throws Exception {
        var files = files("custom", null);
        catalog().install(zip(files), null);
        Path registry = data.resolve("themes/catalog.json");
        Files.writeString(registry, "broken original");
        Path staging = Files.createDirectories(data.resolve("themes/packages/custom/.staging-5"));
        Path unnamed = Files.createDirectories(data.resolve("themes/packages/custom/" + REVISION));
        catalog();
        assertThat(staging).doesNotExist();
        assertThat(unnamed).isDirectory();
        assertThat(source("custom", files)).isDirectory();
        assertThat(registry).hasContent("broken original");
    }

    @Test void aRestartLeavesNamesItDoesNotKnow() throws Exception {
        catalog().install(zip(files("custom", null)), null);
        Path notes = Files.writeString(data.resolve("themes/packages/custom/notes.txt"), "mine");
        Path badId = Files.createDirectories(data.resolve("themes/packages/Bad Id/" + REVISION));
        Path reserved = Files.createDirectories(data.resolve("themes/packages/default/" + REVISION));
        Path uncommitted = Files.writeString(data.resolve("themes/uncommitted.bin"), "mine");
        Path stagingFile = Files.writeString(data.resolve("themes/packages/custom/.staging-file"), "mine");
        catalog();
        assertThat(notes).exists();
        assertThat(badId).isDirectory();
        assertThat(reserved).isDirectory();
        assertThat(uncommitted).exists();
        assertThat(stagingFile).exists();
    }

    @Test void aRestartDoesNotFollowALinkLeftInThemeStorage() throws Exception {
        catalog().install(zip(files("custom", null)), null);
        Path outside = Files.createDirectories(data.resolve("outside"));
        Path kept = Files.writeString(outside.resolve("kept.txt"), "mine");
        Path staging = Files.createSymbolicLink(data.resolve("themes/packages/custom/.staging-7"), outside);
        Path theme = Files.createSymbolicLink(data.resolve("themes/packages/linked"), outside);
        catalog();
        assertThat(kept).hasContent("mine");
        assertThat(staging).isSymbolicLink();
        assertThat(theme).isSymbolicLink();
    }

    @Test void anUpdateAtTheQuotaCountsTheRevisionItReplaces() throws Exception {
        ThemeCatalog catalog = catalog();
        var original = files("custom", ":root { color: #123; }");
        var first = catalog.install(zip(original), null);
        var second = catalog.install(zip(files("custom", ":root { color: #234; }")), first.revision());
        byte[] third = zip(files("custom", ":root { color: #345; }"));
        long replaced = bytesUnder(source("custom", original).getParent());
        Path filler = data.resolve("themes/filler.bin");
        try (var file = new java.io.RandomAccessFile(filler.toFile(), "rw")) {
            file.setLength(256L * 1024 * 1024 - catalog.inspect(third).storedSize() + replaced - bytesUnder(data.resolve("themes")));
        }
        catalog.install(third, second.revision());
        assertThat(source("custom", original).getParent()).doesNotExist();
    }

    private static long bytesUnder(Path root) throws java.io.IOException {
        try (var paths = Files.walk(root)) {
            long total = 0;
            for (Path path : paths.filter(Files::isRegularFile).toList()) total += Files.size(path);
            return total;
        }
    }

    private static void copyTree(Path from, Path to) throws java.io.IOException {
        try (var paths = Files.walk(from)) {
            for (Path path : paths.toList()) {
                Path target = to.resolve(from.relativize(path).toString());
                if (Files.isDirectory(path)) Files.createDirectories(target);
                else Files.copy(path, target);
            }
        }
    }

    @Test void aDamagedThemeIsLoggedWithItsCause(CapturedOutput output) throws Exception {
        catalog().install(zip(files("custom", null)), null);
        try (var paths = Files.walk(data.resolve("themes/packages/custom"))) {
            Files.writeString(paths.filter(path -> path.getFileName().toString().equals("theme.json")).findFirst().orElseThrow(), "bad");
        }
        catalog();
        assertThat(warnings(output)).singleElement().asString()
                .contains("Imported theme custom is excluded", "Theme JSON is malformed.");
    }

    @Test void aRetainedRevisionThatCannotBeReadIsLoggedWithItsCause(CapturedOutput output) throws Exception {
        ThemeCatalog catalog = catalog();
        var original = files("custom", ":root { color: #123; }");
        var first = catalog.install(zip(original), null);
        catalog.install(zip(files("custom", ":root { color: #234; }")), first.revision());
        Files.delete(source("custom", original).resolve("LICENSE"));
        catalog();
        assertThat(warnings(output)).singleElement().asString()
                .contains("Revision " + ThemeArchive.sourceRevision(original) + " of theme custom is unavailable",
                        "Incomplete stored theme.");
    }

    @Test void anUnreadableCatalogIsLoggedWithItsCause(CapturedOutput output) throws Exception {
        Files.createDirectories(data.resolve("themes"));
        Files.writeString(data.resolve("themes/catalog.json"), "broken original");
        catalog();
        assertThat(warnings(output)).singleElement().asString()
                .contains("Could not read the theme catalog " + data.resolve("themes/catalog.json"), "StorageException");
    }

    @Test void aRevisionThatCannotBeReclaimedIsLoggedWithItsCause(CapturedOutput output) throws Exception {
        ThemeCatalog catalog = catalog();
        catalog.install(zip(files("custom", null)), null);
        Path packageDirectory = data.resolve("themes/packages/custom");
        Path outside = data.resolve("unrelated");
        Files.move(packageDirectory, outside);
        Files.createSymbolicLink(packageDirectory, outside);
        catalog.remove("custom");
        assertThat(warnings(output)).singleElement().asString()
                .contains("Could not remove unused revision", "of theme custom", "symbolic link");
    }

    @Test void aCatalogThatCannotBeWrittenIsLoggedWithItsCause(CapturedOutput output) throws Exception {
        ThemeCatalog catalog = catalog();
        var original = catalog.install(zip(files("custom", ":root { color: #123; }")), null);
        Path registry = data.resolve("themes/catalog.json");
        Files.delete(registry);
        Files.createDirectory(registry);
        byte[] candidate = zip(files("custom", ":root { color: #234; }"));
        String revision = original.revision();
        assertThatThrownBy(() -> catalog.install(candidate, revision)).isInstanceOf(ThemeException.class)
                .hasMessage("Could not save the theme. The previous catalog is unchanged; check available storage and permissions.");
        assertThatThrownBy(() -> catalog.remove("custom")).isInstanceOf(ThemeException.class)
                .hasMessage("Could not remove the theme. The catalog is unchanged; check available storage and permissions.");
        assertThat(warnings(output)).hasSize(2)
                .anySatisfy(line -> assertThat(line).contains("Could not save theme custom", "catalog.json"))
                .anySatisfy(line -> assertThat(line).contains("Could not remove theme custom from the catalog"));
    }

    @Test void aThemeThatMayNotBeSavedSaysWhy() {
        ThemeCatalog refused = new ThemeCatalog(new DataDirectory(RefusedWrites.directory()));
        byte[] candidate = zip(files("custom", null));
        assertThatThrownBy(() -> refused.install(candidate, null)).isInstanceOf(ThemeException.class)
                .satisfies(RefusedWrites.saysWhy("Could not save the theme. The previous catalog is unchanged"));
    }

    @Test void aRejectedUploadIsNotLogged(CapturedOutput output) {
        ThemeCatalog catalog = catalog();
        byte[] broken = zip(files("custom", ":root { color: red !important; }"));
        assertThatThrownBy(() -> catalog.install(broken, null)).isInstanceOf(ThemeException.class);
        assertThat(warnings(output)).isEmpty();
    }

    @Test void aCauseIsLoggedOnOneLine(CapturedOutput output) throws Exception {
        // A token's name reaches the cause's message as the package spells it, line breaks included.
        var damaged = files("custom", null);
        damaged.put("tokens.json", "{\"bad\\nINJECTED line\": \"red\"}".getBytes(StandardCharsets.UTF_8));
        String sourceRevision = ThemeArchive.sourceRevision(damaged);
        for (var file : damaged.entrySet()) {
            Path path = source("custom", damaged).resolve(file.getKey());
            Files.createDirectories(path.getParent());
            Files.write(path, file.getValue());
        }
        Files.writeString(data.resolve("themes/catalog.json"), "{\"version\":1,\"themes\":{\"custom\":{\"current\":\"" + sourceRevision + "\"}}}");
        catalog();
        assertThat(output.getAll().lines()).noneMatch(line -> line.startsWith("INJECTED"));
        assertThat(warnings(output)).singleElement().asString().contains("Imported theme custom is excluded", "bad INJECTED line");
    }

    @Test void aRestartSaysHowManyLeftoversItRemoved(CapturedOutput output) throws Exception {
        catalog().install(zip(files("custom", null)), null);
        Files.createDirectories(data.resolve("themes/packages/custom/.staging-1"));
        Files.createDirectories(data.resolve("themes/packages/custom/" + REVISION));
        catalog();
        assertThat(output.getAll().lines().filter(line -> line.contains("INFO") && line.contains("ThemeCatalog")).toList())
                .singleElement().asString().contains("Removed unfinished theme installs and unused revisions: 2");
        catalog();
        assertThat(output.getAll()).containsOnlyOnce("unfinished theme installs");
    }

    private static List<String> warnings(CapturedOutput output) {
        return output.getAll().lines().filter(line -> line.contains("WARN") && line.contains("ThemeCatalog")).toList();
    }
}
