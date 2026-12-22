package dev.andre.homecontrol.deployment;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** CI builds and tests nothing for a pull request that scripts/code-changed.sh calls documentation only. */
class ChangedFilesTest {

    @Test
    void documentationAloneBuildsNothing() throws Exception {
        assertThat(codeChanged("docs/dev/testing.md\nREADME.md\nLICENSE\n")).isEqualTo("false");
    }

    @Test
    void anythingElseOrNothingKnownIsCode() throws Exception {
        assertThat(codeChanged("docs/dev/testing.md\nsrc/main/java/dev/andre/homecontrol/HomeControlApplication.java\n"))
                .isEqualTo("true");
        assertThat(codeChanged("")).isEqualTo("true");
    }

    /** A guide the tests read is one of their inputs; a change to it alone must run them. */
    @Test
    void theGuidesTheTestsReadAreCode() throws Exception {
        List<String> inputs = documentationTheTestsRead();

        assertThat(inputs).contains("docs/user");
        for (String input : inputs) {
            String guide = input.endsWith(".md") ? input : input + "/any-guide.md";
            assertThat(codeChanged(guide + "\n")).as(guide).isEqualTo("true");
        }
    }

    /** A test that starts reading a guide must make it an input of the test task, and so code for CI as well. */
    @Test
    void everyGuideATestReadsIsAnInputOfTheTests() throws Exception {
        List<Path> read = new ArrayList<>();
        try (Stream<Path> sources = Files.walk(Path.of("src/test/java"))) {
            for (Path source : sources.filter(path -> path.toString().endsWith(".java")).toList()) {
                quoted("Path\\.of\\(\"(docs/[^\"]+)\"\\)", source).forEach(path -> read.add(Path.of(path)));
            }
        }
        List<Path> inputs = documentationTheTestsRead().stream().map(Path::of).toList();

        assertThat(read).isNotEmpty()
                .allSatisfy(path -> assertThat(inputs).as("the input for %s", path).anyMatch(path::startsWith));
    }

    /** The guides, and the directories of guides, that build.gradle.kts makes inputs of the test task. */
    private static List<String> documentationTheTestsRead() throws IOException {
        return quoted("\"(docs/[^\"]+)\"", Path.of("build.gradle.kts"));
    }

    private static List<String> quoted(String pattern, Path file) throws IOException {
        return Pattern.compile(pattern).matcher(Files.readString(file)).results().map(match -> match.group(1)).toList();
    }

    private static String codeChanged(String files) throws IOException, InterruptedException {
        Process process = new ProcessBuilder("bash", "scripts/code-changed.sh").redirectErrorStream(true).start();
        try (OutputStream in = process.getOutputStream()) {
            in.write(files.getBytes(StandardCharsets.UTF_8));
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertThat(process.waitFor()).as(output).isZero();
        return output;
    }
}
