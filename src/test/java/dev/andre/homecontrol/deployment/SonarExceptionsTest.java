package dev.andre.homecontrol.deployment;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** The SonarCloud rule exceptions build.gradle.kts declares, and that each covers only what its reason is about. */
class SonarExceptionsTest {

    private static final String PREFIX = "sonar.issue.ignore.multicriteria";
    /** Each tag with its attributes; possessive, so a match never backtracks. */
    private static final Pattern TAG = Pattern.compile("<[^>]*+>");
    private static final Pattern TAB_INDEX = Pattern.compile("\\stabindex=");
    private static final Pattern PROPERTY =
            Pattern.compile("property\\(\\s*\"(" + Pattern.quote(PREFIX) + "[^\"]*)\",\\s*\"([^\"]*)\"\\s*\\)");

    @Test
    void everyExceptionNamesItsRuleAndItsFiles() throws IOException {
        Map<String, String> properties = exceptionProperties();
        List<String> keys = List.of(properties.getOrDefault(PREFIX, "").split(","));

        assertThat(keys).contains("touchpadTabindex");
        for (String key : keys) {
            assertThat(properties).as(key).containsKeys(PREFIX + "." + key + ".ruleKey", PREFIX + "." + key + ".resourceKey");
        }
        assertThat(properties)
                .containsEntry(PREFIX + ".touchpadTabindex.ruleKey", "Web:S6845")
                .containsEntry(PREFIX + ".touchpadTabindex.resourceKey", "**/templates/dashboard.html");
    }

    /** docker:S8431 refuses a base image named by tag and digest, which is how Dependabot updates both Dockerfiles. */
    @Test
    void everyPinnedDockerfileMayNameItsTagToo() throws IOException {
        String files = exceptionProperties().get(PREFIX + ".tagAndDigest.resourceKey");

        for (String dockerfile : List.of("Dockerfile", "scripts/e2e.Dockerfile")) {
            assertThat(Files.readString(Path.of(dockerfile))).as(dockerfile).containsPattern("(?m)^FROM \\S+:\\S+@sha256:");
            // As SonarCloud matches it, from the root of the project.
            assertThat(FileSystems.getDefault().getPathMatcher("glob:" + files).matches(Path.of("/project", dockerfile)))
                    .as("%s covers %s", files, dockerfile).isTrue();
        }
    }

    /** Web:S6845 is ignored in the whole dashboard template, so the touchpad must stay its only tab stop. */
    @Test
    void theTouchpadIsTheDashboardsOnlyTabStop() throws IOException {
        String dashboard = Files.readString(Path.of("src/main/resources/templates/dashboard.html"));

        List<String> tabStops = TAG.matcher(dashboard).results().map(MatchResult::group)
                .filter(tag -> TAB_INDEX.matcher(tag).find()).toList();

        assertThat(tabStops).singleElement().asString().contains("id=\"touchpad\"", "role=\"application\"");
    }

    private static Map<String, String> exceptionProperties() throws IOException {
        Matcher matcher = PROPERTY.matcher(Files.readString(Path.of("build.gradle.kts")));
        return matcher.results().collect(Collectors.toMap(result -> result.group(1), result -> result.group(2)));
    }
}
