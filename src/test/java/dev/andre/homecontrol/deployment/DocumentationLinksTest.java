package dev.andre.homecontrol.deployment;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CI checks the documentation's links even for a pull request that changes nothing else, which skips the build and
 * the tests. What the check itself finds is tested in scripts/doc-links/test_check.py.
 */
class DocumentationLinksTest {

    private static final String JOB = "doc-links";

    @Test
    void theLinksAreCheckedOnEveryRun() throws IOException {
        Map<?, ?> job = map(jobs().get(JOB));

        assertThat(job.containsKey("if")).as("a condition that could leave the job out").isFalse();
        assertThat(job.containsKey("needs")).as("a job whose failure could leave this one out").isFalse();
        assertThat(steps(job)).anySatisfy(step -> assertThat(step.get("run")).asString()
                .contains("python3 scripts/doc-links/check.py"));
    }

    @Test
    void aBrokenLinkFailsTheRequiredCheckAndAppearsInTheSummary() throws IOException {
        assertThat(needs("ci-passed")).contains(JOB);
        assertThat(needs("pr-summary")).contains(JOB);
    }

    private static Map<?, ?> jobs() throws IOException {
        try (InputStream workflow = Files.newInputStream(Path.of(".github/workflows/ci.yml"))) {
            return map(new Yaml().<Map<?, ?>>load(workflow).get("jobs"));
        }
    }

    private static List<String> needs(String job) throws IOException {
        return ((List<?>) map(jobs().get(job)).get("needs")).stream().map(Object::toString).toList();
    }

    private static List<? extends Map<?, ?>> steps(Map<?, ?> job) {
        return ((List<?>) job.get("steps")).stream().map(DocumentationLinksTest::map).toList();
    }

    private static Map<?, ?> map(Object value) {
        assertThat(value).isInstanceOf(Map.class);
        return (Map<?, ?>) value;
    }
}
