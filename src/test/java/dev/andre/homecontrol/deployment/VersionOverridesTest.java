package dev.andre.homecontrol.deployment;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.module.ModuleDescriptor.Version;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The versions gradle/libs.versions.toml raises above the ones Spring Boot manages, for security releases that Spring
 * Boot does not bring yet. Once it does, the higher version wins and the raise is dead weight.
 */
class VersionOverridesTest {
    private static final Path CATALOG = Path.of("gradle/libs.versions.toml");
    /** Each raised version in the catalog, and the property of Spring Boot's BOM that manages the same library. */
    private static final Map<String, String> RAISES = Map.of(
            "tomcat", "tomcat.version",
            "jackson", "jackson-bom.version");

    @Test
    void everyRaiseIsStillAboveTheVersionSpringBootManages() throws Exception {
        String catalog = Files.readString(CATALOG);
        String bom = springBootBom();

        RAISES.forEach((library, property) -> {
            String raised = only("(?m)^" + library + " = \"([^\"]+)\"$", catalog);
            String managed = only("<" + Pattern.quote(property) + ">([^<]+)<", bom);

            assertThat(Version.parse(raised))
                    .as("Spring Boot manages %s %s itself. Remove '%s' and what uses it from %s and the build scripts.",
                            library, managed, library, CATALOG)
                    .isGreaterThan(Version.parse(managed));
            // A comment that quotes it is wrong after the next Spring Boot update.
            assertThat(catalog.lines().filter(line -> line.startsWith("#")))
                    .as("the comments of %s", CATALOG).noneMatch(line -> line.contains(managed));
        });
    }

    @Test
    void everyRaiseTheCatalogDescribesIsChecked() throws Exception {
        long described = Files.readAllLines(CATALOG).stream()
                .filter(line -> line.startsWith("# Raised above the ")).count();

        assertThat(described).isEqualTo(RAISES.size());
    }

    private static String springBootBom() throws IOException {
        String path = System.getProperty("home-control.test.spring-boot-bom");
        assertThat(path).as("home-control.test.spring-boot-bom is set by build.gradle.kts").isNotBlank();
        return Files.readString(Path.of(path));
    }

    private static String only(String pattern, String text) {
        var matches = Pattern.compile(pattern).matcher(text).results().map(match -> match.group(1)).toList();
        assertThat(matches).as(pattern).hasSize(1);
        return matches.getFirst();
    }
}
