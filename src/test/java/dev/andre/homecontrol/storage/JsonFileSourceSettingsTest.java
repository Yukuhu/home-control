package dev.andre.homecontrol.storage;

import dev.andre.homecontrol.core.content.SourcePreferences;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(OutputCaptureExtension.class)
class JsonFileSourceSettingsTest {

    private static final Path VERSION_ONE = Path.of("src/test/resources/fixtures/sources/sources-v1.json");

    private final JsonMapper mapper = JsonMapper.builder().build();

    @TempDir
    Path dir;

    /** A section as a source would keep it: a record, converted from version 1's flat strings by its own code. */
    record Probe(String serverUrl, Map<String, String> links) {
        static Optional<Probe> fromVersionOne(Map<String, String> flat) {
            if (flat.get("serverUrl") == null) {
                return Optional.empty();
            }
            Map<String, String> links = new TreeMap<>();
            flat.forEach((key, value) -> {
                if (key.startsWith("link.")) {
                    links.put(key.substring("link.".length()), value);
                }
            });
            return Optional.of(new Probe(flat.get("serverUrl"), links));
        }
    }

    private static Optional<Probe> probe(JsonFileSourceSettings settings, String id) {
        return settings.get(id, Probe.class, Probe::fromVersionOne);
    }

    @Test
    void anAbsentFileHasNoSettings() {
        Path file = dir.resolve("sources.json");
        JsonFileSourceSettings settings = new JsonFileSourceSettings(file);

        assertThat(probe(settings, "jellyfin")).isEmpty();
        assertThat(Files.exists(file)).isFalse();
    }

    @Test
    void aSectionIsStoredAsItsOwnJsonAndReadBackTyped() throws IOException {
        Path file = dir.resolve("sources.json");
        JsonFileSourceSettings settings = new JsonFileSourceSettings(file);

        settings.put("jellyfin", new Probe("http://nas:8096", Map.of("shield-1", "jf-9")));

        assertThat(probe(new JsonFileSourceSettings(file), "jellyfin"))
                .contains(new Probe("http://nas:8096", Map.of("shield-1", "jf-9")));
        JsonNode root = mapper.readTree(Files.readAllBytes(file));
        assertThat(root.path("version").asInt()).isEqualTo(2);
        assertThat(root.path("sources").path("jellyfin").path("links").path("shield-1").asString()).isEqualTo("jf-9");
    }

    @Test
    void removeDropsOnlyThatSource() {
        JsonFileSourceSettings settings = new JsonFileSourceSettings(dir.resolve("sources.json"));
        settings.put("jellyfin", new Probe("a", Map.of()));
        settings.put("other", new Probe("b", Map.of()));

        assertThat(settings.remove("jellyfin")).isTrue();
        assertThat(settings.remove("jellyfin")).as("nothing is left to remove").isFalse();

        assertThat(probe(settings, "jellyfin")).isEmpty();
        assertThat(probe(settings, "other")).contains(new Probe("b", Map.of()));
    }

    @Test
    void aMalformedFileIsANamedStorageException() throws IOException {
        Path file = dir.resolve("sources.json");
        Files.writeString(file, "not json");
        JsonFileSourceSettings settings = new JsonFileSourceSettings(file);

        assertThatThrownBy(() -> probe(settings, "jellyfin"))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining(file.toString());
    }

    @Test
    void aVersionOneSectionIsConvertedByItsSourceOnFirstReadAndStoredTyped() throws IOException {
        Path file = dir.resolve("sources.json");
        Files.copy(VERSION_ONE, file);

        JsonFileSourceSettings settings = new JsonFileSourceSettings(file);
        assertThat(probe(settings, "jellyfin")).contains(new Probe("http://nas:8096", Map.of("shield-1", "jf-dev-9")));

        JsonNode root = mapper.readTree(Files.readAllBytes(file));
        assertThat(root.path("sources").path("jellyfin").path("serverUrl").asString()).isEqualTo("http://nas:8096");
        assertThat(root.path("unmigrated").has("jellyfin")).isFalse();
        assertThat(root.path("unmigrated").path("future-source").path("a").asString()).isEqualTo("1");
        assertThat(file.resolveSibling("sources.v1.json")).hasSameBinaryContentAs(VERSION_ONE);
        assertThat(settings.preferences()).get().extracting(SourcePreferences::locale).isEqualTo("de-DE");
    }

    @Test
    void anUnconvertedSectionSurvivesUntilItsSourceReadsIt() throws IOException {
        Path file = dir.resolve("sources.json");
        Files.copy(VERSION_ONE, file);
        JsonFileSourceSettings settings = new JsonFileSourceSettings(file);

        settings.put("jellyfin", new Probe("http://other:8096", Map.of()));
        settings.putPreferences(SourcePreferences.defaults("en-GB", "GB"));

        JsonNode root = mapper.readTree(Files.readAllBytes(file));
        assertThat(root.path("unmigrated").path("future-source").path("a").asString()).isEqualTo("1");
        assertThat(root.path("unmigrated").has("jellyfin")).isFalse();
        assertThat(probe(new JsonFileSourceSettings(file), "jellyfin")).contains(new Probe("http://other:8096", Map.of()));
    }

    @Test
    void anIncompleteVersionOneSectionReadsAsNotConnected() throws IOException {
        Path file = dir.resolve("sources.json");
        Files.writeString(file, "{\"version\":1,\"sources\":{\"jellyfin\":{\"userId\":\"u1\"}}}");

        assertThat(probe(new JsonFileSourceSettings(file), "jellyfin")).isEmpty();
        assertThat(probe(new JsonFileSourceSettings(file), "jellyfin")).isEmpty();
    }

    @Test
    void aVersionOneSectionItsSourceCannotConvertReadsAsNotConnectedAndIsDropped() throws IOException {
        Path file = dir.resolve("sources.json");
        Files.writeString(file, "{\"version\":1,\"sources\":{\"jellyfin\":{\"serverUrl\":\"http://bad host/\"}}}");
        JsonFileSourceSettings settings = new JsonFileSourceSettings(file);
        // As a source's own conversion does when a value it parses is damaged: URI.create throws.
        Function<Map<String, String>, Optional<Probe>> parsing =
                flat -> Optional.of(new Probe(URI.create(flat.get("serverUrl")).toString(), Map.of()));

        assertThat(settings.get("jellyfin", Probe.class, parsing)).isEmpty();
        assertThat(Files.readString(file)).doesNotContain("bad host");
    }

    @Test
    void aSectionThatDoesNotBindIsANamedStorageException() throws IOException {
        Path file = dir.resolve("sources.json");
        Files.writeString(file, "{\"version\":2,\"sources\":{\"jellyfin\":{\"links\":\"not an object\"}}}");

        JsonFileSourceSettings settings = new JsonFileSourceSettings(file);

        assertThatThrownBy(() -> probe(settings, "jellyfin"))
                .isInstanceOf(StorageException.class)
                .hasMessage("Could not read the jellyfin settings in " + file + "; fix or delete that section");
    }

    @Test
    void resetDeletesTheFile() {
        Path file = dir.resolve("sources.json");
        JsonFileSourceSettings settings = new JsonFileSourceSettings(file);
        settings.put("jellyfin", new Probe("a", Map.of()));

        settings.reset();

        assertThat(file).doesNotExist();
        assertThat(probe(settings, "jellyfin")).isEmpty();
    }

    @Test
    void preferencesRoundTripBesideSourceSettings() throws IOException {
        Path file = dir.resolve("sources.json");
        JsonFileSourceSettings settings = new JsonFileSourceSettings(file);
        SourcePreferences preferences = new SourcePreferences(
                List.of("jellyfin/next-up", "jellyfin/resume"), Set.of("jellyfin/latest"), Set.of(),
                Map.of("jellyfin", 10), "de-DE", "DE", List.of("netflix"));

        settings.put("jellyfin", new Probe("http://nas:8096", Map.of()));
        settings.putPreferences(preferences);

        JsonFileSourceSettings reopened = new JsonFileSourceSettings(file);
        assertThat(probe(reopened, "jellyfin")).contains(new Probe("http://nas:8096", Map.of()));
        assertThat(reopened.preferences()).contains(preferences);

        JsonNode root = mapper.readTree(Files.readAllBytes(file));
        assertThat(root.path("preferences").path("railOrder").isArray()).isTrue();
        assertThat(root.path("preferences").path("railOrder").path(0).asString()).isEqualTo("jellyfin/next-up");
    }

    @Test
    void puttingSourceSettingsKeepsPreferences() {
        JsonFileSourceSettings settings = new JsonFileSourceSettings(dir.resolve("sources.json"));
        SourcePreferences preferences = SourcePreferences.defaults("de-DE", "DE").withSourceEnabled("jellyfin", false);
        settings.putPreferences(preferences);

        settings.put("jellyfin", new Probe("http://nas:8096", Map.of()));

        assertThat(settings.preferences()).contains(preferences);
    }

    @Test
    void removingASourceKeepsPreferences() {
        JsonFileSourceSettings settings = new JsonFileSourceSettings(dir.resolve("sources.json"));
        settings.put("jellyfin", new Probe("http://nas:8096", Map.of()));
        SourcePreferences preferences = SourcePreferences.defaults("de-DE", "DE").withSourceEnabled("jellyfin", false);
        settings.putPreferences(preferences);

        settings.remove("jellyfin");

        assertThat(settings.preferences()).contains(preferences);
    }

    @Test
    void aFileWithoutPreferencesHasNone() {
        JsonFileSourceSettings settings = new JsonFileSourceSettings(dir.resolve("sources.json"));
        settings.put("jellyfin", new Probe("http://nas:8096", Map.of()));

        assertThat(settings.preferences()).isEmpty();
    }

    /**
     * A slip in a file edited by hand, such as a list without its brackets, costs the choice it is in and no other. The
     * dashboard opens, and Setup can save, which rewrites the object and keeps the file as it was beside it.
     */
    @ParameterizedTest(name = "{1}")
    @CsvSource(delimiter = '|', value = {
            "\"railOrder\":\"jellyfin/resume\" | railOrder (not a list)",
            "\"hiddenRails\":[3, null, [\"tube/subs\"]] | hiddenRails 3, hiddenRails null, hiddenRails [\"tube/subs\"]",
            "\"disabledSources\":{\"tube\":true} | disabledSources (not a list)",
            "\"refreshMinutes\":[10] | refreshMinutes (not an object)",
            "\"refreshMinutes\":{\"tube\":\"often\", \"tmdb\":1.5} | refreshMinutes \"tube\": \"often\", refreshMinutes \"tmdb\": 1.5",
            "\"region\":49 | region 49",
            "\"providers\":\"disney\" | providers (not a list)"})
    void aPreferenceOfTheWrongShapeIsLeftOutAndNamedAndTheNextSaveDropsIt(String wrong, String named,
                                                                          CapturedOutput output) throws IOException {
        Path file = dir.resolve("sources.json");
        Files.writeString(file, "{\"version\":2,\"sources\":{},\"preferences\":{\"locale\":\"en-GB\"," + wrong + "}}");
        JsonFileSourceSettings settings = new JsonFileSourceSettings(file);

        SourcePreferences read = settings.preferences().orElseThrow();
        settings.preferences();

        assertThat(read).isEqualTo(new SourcePreferences(List.of(), Set.of(), Set.of(), Map.of(), "en-GB", null,
                List.of()));
        assertThat(output.getAll().lines().filter(line -> line.contains("WARN")).toList()).singleElement()
                .asString().contains(file + " what this version does not accept: " + named + ". The next change");

        settings.putPreferences(read.withRailOrder(List.of("tube/subs")));

        assertThat(new JsonFileSourceSettings(file).preferences()).contains(read.withRailOrder(List.of("tube/subs")));
        assertThat(rejectedCopies()).singleElement().satisfies(copy -> assertThat(copy).content().contains(wrong));
    }

    @Test
    void whatIsRightInAListOrAnObjectStaysBesideWhatIsNot() throws IOException {
        Path file = dir.resolve("sources.json");
        Files.writeString(file, """
                {"version":2,"sources":{},"preferences":{"hiddenRails":["tube/subs", 3, "tube/likes"],
                "refreshMinutes":{"tube":"often","tmdb":30},"locale":["en-GB"]}}""");

        assertThat(new JsonFileSourceSettings(file).preferences()).contains(new SourcePreferences(List.of(),
                Set.of("tube/subs", "tube/likes"), Set.of(), Map.of("tmdb", 30), null, null, List.of()));
    }

    @Test
    void preferencesThatAreNoObjectAtAllReadAsNoneChosenAndTheNextSaveReplacesThem(CapturedOutput output)
            throws IOException {
        Path file = dir.resolve("sources.json");
        Files.writeString(file, """
                {"version":2,"sources":{},"preferences":["netflix"]}""");
        JsonFileSourceSettings settings = new JsonFileSourceSettings(file);

        SourcePreferences read = settings.preferences().orElseThrow();

        assertThat(read).isEqualTo(SourcePreferences.defaults(null, null));
        assertThat(output).contains("does not accept: all of them (not an object).");
        settings.putPreferences(SourcePreferences.defaults("de-DE", "DE"));
        assertThat(rejectedCopies()).singleElement()
                .satisfies(copy -> assertThat(copy).content().contains("[\"netflix\"]"));
    }

    /**
     * A release that no longer offers a streaming service, or an older one after a household picked a newer service,
     * still reads the rest of the household's choices; the next save drops what it left out. An interval past an int's
     * range is left out like any other out of range, and named by the int's nearest bound.
     */
    @Test
    void preferencesThisVersionDoesNotAcceptAreLeftOutLoggedOnceAndDroppedByTheNextSave(CapturedOutput output)
            throws IOException {
        Path file = dir.resolve("sources.json");
        Files.writeString(file, """
                {"version":2,"sources":{},"preferences":{"railOrder":["jellyfin/next-up"],"hiddenRails":[],
                "disabledSources":["tmdb"],"refreshMinutes":{"jellyfin":10,"youtube":2000,"tmdb":99999999999,
                "sports":-99999999999999999999},"locale":"en-GB","region":"GB","providers":["netflix","hulu"]}}""");
        JsonFileSourceSettings settings = new JsonFileSourceSettings(file);

        SourcePreferences read = settings.preferences().orElseThrow();
        settings.preferences();

        assertThat(read).isEqualTo(new SourcePreferences(List.of("jellyfin/next-up"), Set.of(), Set.of("tmdb"),
                Map.of("jellyfin", 10), "en-GB", "GB", List.of("netflix")));
        assertThat(output.getAll().lines().filter(line -> line.contains("WARN")).toList()).singleElement()
                .asString()
                .contains(file.toString(), "refreshMinutes \"youtube\": 2000, refreshMinutes \"tmdb\": 2147483647, "
                        + "refreshMinutes \"sports\": -2147483648, providers \"hulu\"");
        assertThat(Files.readString(file)).as("kept until the next save").contains("hulu", "2000", "99999999999");

        settings.putPreferences(read.withSourceEnabled("tmdb", true));

        assertThat(Files.readString(file)).doesNotContain("hulu", "2000", "99999999999");
        assertThat(new JsonFileSourceSettings(file).preferences()).contains(read.withSourceEnabled("tmdb", true));
    }

    /** What the preferences leave out goes with the next change to them, not with a source's: only then is a copy due. */
    @Test
    void theFileIsKeptOnceBeforeASaveDropsWhatThePreferencesLeftOut() throws IOException {
        Path file = dir.resolve("sources.json");
        Files.writeString(file, """
                {"version":2,"sources":{},"preferences":{"locale":"en-GB","region":"GB","providers":["netflix","hulu"]}}""");
        JsonFileSourceSettings settings = new JsonFileSourceSettings(file);
        SourcePreferences read = settings.preferences().orElseThrow();

        settings.put("jellyfin", new Probe("http://nas:8096", Map.of()));
        assertThat(rejectedCopies()).as("the preferences are still in the file").isEmpty();

        settings.putPreferences(read);
        settings.putPreferences(read.withSourceEnabled("tmdb", false));

        assertThat(rejectedCopies()).singleElement()
                .satisfies(copy -> assertThat(Files.readString(copy)).contains("hulu", "http://nas:8096"));
        assertThat(Files.readString(file)).doesNotContain("hulu");
    }

    private List<Path> rejectedCopies() throws IOException {
        try (var files = Files.list(dir)) {
            return files.filter(file -> file.getFileName().toString().startsWith("sources.rejected-")).toList();
        }
    }

    @Test
    void preferencesWithoutIntervalsReadAsNone() throws IOException {
        Path file = dir.resolve("sources.json");
        Files.writeString(file, """
                {"version":2,"sources":{},"preferences":{"refreshMinutes":null,"locale":"de-DE","region":"DE"}}""");

        assertThat(new JsonFileSourceSettings(file).preferences())
                .hasValueSatisfying(preferences -> assertThat(preferences.refreshMinutes()).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"version\":1,\"sources\":[]}", "{\"version\":2,\"sources\":[]}"})
    void sourcesThatAreNoObjectHoldNoSettings(String document) throws IOException {
        Path file = dir.resolve("sources.json");
        Files.writeString(file, document);

        assertThat(probe(new JsonFileSourceSettings(file), "jellyfin")).isEmpty();
    }
}
