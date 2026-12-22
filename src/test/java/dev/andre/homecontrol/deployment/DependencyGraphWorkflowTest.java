package dev.andre.homecontrol.deployment;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The jobs that submit the dependency graph. Gradle runs plugins that nobody has reviewed yet, with dependency
 * verification off, so it must not share a job with a token that can write to the repository.
 */
class DependencyGraphWorkflowTest {
    private static final String SUBMISSION_ACTION = "gradle/actions/dependency-submission@";
    private static final String MODE = "dependency-graph";
    private static final String GENERATE = "dependency-graph";
    private static final String SUBMIT = "dependency-submission";
    private static final String REVIEW = "dependencies";
    private static final String PERMISSIONS = "permissions";
    private static final String CONTENTS = "contents";
    private static final String NEEDS = "needs";
    private static final String WITH = "with";

    @Test
    void noJobRunsGradleWithATokenThatCanWriteToTheRepository() throws IOException {
        Map<String, Object> workflow = workflow();
        // What a job gets that names no permissions of its own.
        assertThat(map(workflow, PERMISSIONS)).isEqualTo(Map.of(CONTENTS, "read"));

        Map<String, Object> jobs = map(workflow, "jobs");
        List<String> writers = jobs.keySet().stream().filter(name -> mayWrite(map(jobs, name))).toList();
        assertThat(writers).containsExactlyInAnyOrder(SUBMIT, "release");
        assertThat(writers).allSatisfy(name ->
                assertThat(steps(map(jobs, name))).noneMatch(DependencyGraphWorkflowTest::runsGradle));
    }

    @Test
    void theGraphIsMadeWithoutWriteAccessAndLeavesNothingInTheSharedCache() throws IOException {
        Map<String, Object> job = job(GENERATE);

        // Verification is off here, so what it downloads must not be saved to the cache of the other Gradle jobs.
        assertThat(stepsUsing(job, SUBMISSION_ACTION)).singleElement()
                .satisfies(step -> assertThat(map(step, WITH))
                        .containsEntry(MODE, "generate-and-upload")
                        .containsEntry("cache-read-only", true));
        assertThat(stepsUsing(job, "actions/checkout@")).singleElement()
                .satisfies(step -> assertThat(map(step, WITH)).containsEntry("persist-credentials", false));
        assertThat(map(job, PERMISSIONS)).isEqualTo(Map.of(CONTENTS, "read"));
        // GitHub replaces a graph only by one with the same correlator, and would keep the alerts of the last graph
        // submitted under another one for good.
        assertThat(map(job, "env")).containsEntry("GITHUB_DEPENDENCY_GRAPH_JOB_CORRELATOR", "ci-dependencies");
    }

    @Test
    void theJobThatMayWriteOnlySubmitsTheGraph() throws IOException {
        Map<String, Object> job = job(SUBMIT);

        assertThat(job).containsEntry(NEEDS, GENERATE).doesNotContainKey("if");
        assertThat(map(job, PERMISSIONS)).isEqualTo(Map.of(CONTENTS, "write"));
        assertThat(steps(job)).singleElement().satisfies(step -> {
            assertThat(step.get("uses").toString()).startsWith(SUBMISSION_ACTION);
            assertThat(map(step, WITH)).containsEntry(MODE, "download-and-submit")
                    .containsEntry("cache-disabled", true);
        });
    }

    @Test
    void thePullRequestIsReviewedAgainstTheSubmittedGraph() throws IOException {
        Map<String, Object> job = job(REVIEW);

        assertThat(job).containsEntry(NEEDS, SUBMIT)
                .containsEntry("if", "github.event_name == 'pull_request'")
                .doesNotContainKey(PERMISSIONS);
        assertThat(stepsUsing(job, "actions/dependency-review-action@")).singleElement()
                .satisfies(step -> assertThat(map(step, WITH)).containsEntry("retry-on-snapshot-warnings", true));
    }

    @Test
    void aFailureOfAnyOfThemShowsOnThePullRequest() throws IOException {
        for (String job : List.of("ci-passed", "pr-summary")) {
            assertThat((List<?>) job(job).get(NEEDS)).as(job).map(Object::toString)
                    .contains(GENERATE, SUBMIT, REVIEW);
        }
    }

    private static boolean mayWrite(Map<String, Object> job) {
        Object permissions = job.get(PERMISSIONS);
        return "write-all".equals(permissions)
                || permissions instanceof Map<?, ?> scopes && "write".equals(scopes.get(CONTENTS));
    }

    /** An action of this repository counts as well: the one that runs the browser tests runs Gradle. */
    private static boolean runsGradle(Map<String, Object> step) {
        String uses = String.valueOf(step.get("uses"));
        if (uses.startsWith(SUBMISSION_ACTION)) {
            return !"download-and-submit".equals(map(step, WITH).get(MODE));
        }
        return uses.startsWith("gradle/") || uses.startsWith("./") || String.valueOf(step.get("run")).contains("gradle");
    }

    private static Map<String, Object> job(String name) throws IOException {
        return map(map(workflow(), "jobs"), name);
    }

    private static Map<String, Object> workflow() throws IOException {
        try (var input = Files.newInputStream(Path.of(".github/workflows/ci.yml"))) {
            return new Yaml().load(input);
        }
    }

    private static List<Map<String, Object>> stepsUsing(Map<String, Object> job, String action) {
        return steps(job).stream().filter(step -> String.valueOf(step.get("uses")).startsWith(action)).toList();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> steps(Map<String, Object> job) {
        return (List<Map<String, Object>>) job.get("steps");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> parent, String key) {
        return (Map<String, Object>) parent.get(key);
    }
}
