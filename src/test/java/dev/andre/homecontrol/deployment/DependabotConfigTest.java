package dev.andre.homecontrol.deployment;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Which updates Dependabot puts into one pull request. One that changes a library of the app releases it
 * (docs/dev/ci-and-releases.md), so the libraries that ship come together, and apart from the tools that do not.
 */
class DependabotConfigTest {
    private static final List<Path> BUILD_SCRIPTS = List.of(Path.of("build.gradle.kts"),
            Path.of("core/build.gradle.kts"), Path.of("protocols/build.gradle.kts"));
    private static final String LIBRARIES = "libraries";
    private static final String TOOLS = "tools";
    private static final List<String> SMALL_UPDATES = List.of("minor", "patch");
    private static final List<String> EVERYTHING = List.of("*");

    @Test
    void theLibrariesInTheAppComeInOneGroupAndSpringBootOnItsOwn() throws Exception {
        Map<String, String> catalog = catalog();
        Set<String> shipped = shippedAliases();

        assertThat(shipped).contains("protobuf-java", "jackson-bom", "spring-boot-dependencies");
        for (String alias : shipped) {
            String name = catalog.get(alias);
            // Spring Boot decides the versions of dozens of libraries, and one of its releases can need changes here.
            assertThat(groupsOf(name, SMALL_UPDATES)).as("the groups of %s", name)
                    .isEqualTo(name.startsWith("org.springframework.boot") ? List.of() : List.of(LIBRARIES));
        }
    }

    @Test
    void whatOnlyBuildsOrTestsComesInAnother() throws Exception {
        Map<String, String> tools = catalog();
        tools.keySet().removeAll(shippedAliases());
        // Generates code for the protobuf library of the same version. The plugin comes with the Spring Boot library.
        tools.keySet().removeAll(List.of("protoc", "plugin spring-boot"));

        assertThat(tools).containsKeys("plugin spotless", "plugin protobuf", "playwright", "commons-lang3");
        assertThat(tools.values()).allSatisfy(name ->
                assertThat(groupsOf(name, SMALL_UPDATES)).as("the groups of %s", name).containsExactly(TOOLS));
        assertThat(groupsOf("com.google.protobuf:protoc", SMALL_UPDATES)).containsExactly(LIBRARIES);
    }

    /** A major update comes alone, so that one which needs work holds up nothing else. */
    @Test
    void aMajorUpdateBringsOnlyWhatWorksTogether() throws Exception {
        List<String> major = List.of("major");

        assertThat(groupsOf("com.helger:ph-css", major)).isEmpty();
        assertThat(groupsOf("com.google.errorprone:error_prone_core", major)).isEmpty();
        assertThat(groupsOf("com.google.protobuf:protobuf-java", major))
                .isEqualTo(groupsOf("com.google.protobuf:protoc", major)).hasSize(1);
        assertThat(groupsOf("org.bouncycastle:bcprov-jdk18on", major)).hasSize(1);
        assertThat(groupsOf("com.github.hypfvieh:dbus-java-core", major)).hasSize(1);
    }

    /** One that is left over from a library the build no longer names itself updates nothing, but reads as if it did. */
    @Test
    void everyPatternNamesSomethingInTheCatalog() throws Exception {
        List<String> patterns = groups(ecosystem("gradle")).values().stream()
                .flatMap(group -> objects(group, "patterns").stream()).map(Object::toString).toList();
        Collection<String> names = catalog().values();

        assertThat(patterns).isNotEmpty().allSatisfy(pattern ->
                assertThat(names).as("what %s names", pattern).anyMatch(name -> matches(pattern, name)));
    }

    @Test
    void anActionComesOnceForAllTheFilesThatUseIt() throws Exception {
        Map<String, Object> actions = ecosystem("github-actions");

        assertThat(objects(actions, "directories")).containsExactly("/", "/.github/actions/*");
        assertThat(groups(actions).values()).singleElement()
                .satisfies(group -> assertThat(group).containsOnly(Map.entry("patterns", EVERYTHING)));
    }

    @Test
    void theBaseImagesComeTogether() throws Exception {
        Map<String, Object> docker = ecosystem("docker");

        // The app's image, and the one scripts/e2e.sh runs the browser tests in.
        assertThat(objects(docker, "directories")).containsExactly("/", "/scripts");
        assertThat(groups(docker).values()).singleElement()
                .satisfies(group -> assertThat(group).containsOnly(Map.entry("patterns", EVERYTHING)));
    }

    /** What is in the jar: the catalog's entries in the app's own dependencies, those it needs only to run included. */
    private static Set<String> shippedAliases() throws IOException {
        Pattern dependency = Pattern.compile(
                "\\b(?:implementation|api|runtimeOnly)\\((?:platform\\()?libs\\.([a-z0-9.]+)\\)");
        Set<String> aliases = new TreeSet<>();
        for (Path script : BUILD_SCRIPTS) {
            dependency.matcher(Files.readString(script)).results()
                    .forEach(match -> aliases.add(match.group(1).replace('.', '-')));
        }
        return aliases;
    }

    /** The name Dependabot knows each entry of the version catalog by. */
    private static Map<String, String> catalog() throws IOException {
        Pattern entry = Pattern.compile("^([a-z0-9-]+) = \\{ (module|id) = \"([^\"]+)\"");
        Map<String, String> names = new TreeMap<>();
        for (String line : Files.readAllLines(Path.of("gradle/libs.versions.toml"))) {
            entry.matcher(line).results().forEach(match -> names.put(
                    ("id".equals(match.group(2)) ? "plugin " : "") + match.group(1), match.group(3)));
        }
        return names;
    }

    /** The groups that take an update of one of these sizes; one that names no size takes them all. */
    private static List<String> groupsOf(String name, List<String> sizes) throws IOException {
        return groups(ecosystem("gradle")).entrySet().stream()
                .filter(group -> group.getValue().get("update-types") == null
                        || objects(group.getValue(), "update-types").stream().anyMatch(sizes::contains))
                .filter(group -> objects(group.getValue(), "patterns").stream()
                        .anyMatch(pattern -> matches(pattern.toString(), name)))
                .map(Map.Entry::getKey).toList();
    }

    private static boolean matches(String pattern, String name) {
        String regex = Stream.of(pattern.split("\\*", -1)).map(Pattern::quote).collect(Collectors.joining(".*"));
        return name.matches(regex);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> ecosystem(String name) throws IOException {
        try (InputStream input = Files.newInputStream(Path.of(".github/dependabot.yml"))) {
            Map<String, Object> config = new Yaml().load(input);
            return ((List<Map<String, Object>>) config.get("updates")).stream()
                    .filter(update -> name.equals(update.get("package-ecosystem"))).findFirst().orElseThrow();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> groups(Map<String, Object> ecosystem) {
        return (Map<String, Map<String, Object>>) ecosystem.getOrDefault("groups", Map.of());
    }

    @SuppressWarnings("unchecked")
    private static List<Object> objects(Map<String, Object> parent, String key) {
        return (List<Object>) parent.get(key);
    }
}
