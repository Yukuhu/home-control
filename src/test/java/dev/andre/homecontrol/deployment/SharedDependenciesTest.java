package dev.andre.homecontrol.deployment;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The dependencies that CI's jobs share. A job that does not use them downloads hundreds of files from Maven Central,
 * which answers a burst of requests from CI's runners with 429 and so fails the run.
 */
class SharedDependenciesTest {
    private static final String CI = ".github/workflows/ci.yml";
    private static final String ACTION = "./.github/actions/shared-dependencies";
    private static final String WRITER = "shared-dependencies";
    private static final String RESTORE = "actions/cache/restore@";
    private static final String SAVE = "actions/cache/save@";
    private static final String WITH = "with";
    private static final String USES = "uses";

    @Test
    void everyJobThatRunsGradleUsesThemFirst() throws IOException {
        Map<String, List<Map<String, Object>>> gradleJobs = new TreeMap<>();
        jobs().forEach((name, job) -> gradleJobs.put(name, steps(job)));
        gradleJobs.put("browser-tests", steps(map(load(".github/actions/browser-tests/action.yml"), "runs")));
        gradleJobs.values().removeIf(steps -> steps.stream().noneMatch(SharedDependenciesTest::runsGradle));

        assertThat(gradleJobs)
                .containsOnlyKeys("browser-tests", "checksums", "codeql", "dependency-graph", "image", "jar", WRITER,
                        "sonar", "test")
                .allSatisfy((name, steps) -> {
                    List<String> order = new ArrayList<>();
                    for (Map<String, Object> step : steps) {
                        if (ACTION.equals(step.get(USES))) {
                            order.add("shares");
                        } else if (runsGradle(step)) {
                            order.add("gradle");
                        }
                    }
                    assertThat(order).as(name).startsWith("shares", "gradle").containsOnlyOnce("shares");
                });
    }

    @Test
    void theImageBuiltFromSourceTakesThemOnlyIfMainVerifiedExactlyThese() throws IOException {
        // The parsed metadata in an older copy hides a missing checksum of a parent POM, which then fails the build of
        // everyone who starts from nothing. So when a dependency or a checksum changes, this job does as well.
        List<Map<String, Object>> steps = steps(jobs().get("image"));
        Map<String, Object> outputs = map(load(".github/actions/shared-dependencies/action.yml"), "outputs");

        assertThat(map(outputs, "complete")).containsEntry("value", "${{ steps.restore.outputs.cache-hit == 'true' }}");
        assertThat(using(steps, ACTION)).containsEntry("id", "shared");
        assertThat(map(using(steps, "docker/build-push-action@"), WITH)).containsEntry("build-contexts",
                "${{ steps.shared.outputs.complete == 'true'"
                        + " && format('dependencies={0}', steps.shared.outputs.path) || '' }}");
    }

    @Test
    void codeQlFindsThemInGradlesOwnCache() throws IOException {
        // CodeQL looks for the jars there alone, and fetches those it does not find from Maven Central itself.
        List<Map<String, Object>> steps = steps(jobs().get("codeql"));

        assertThat(using(steps, ACTION)).containsEntry("id", "shared")
                .containsEntry("if", "matrix.language == 'java-kotlin'");
        assertThat(steps).filteredOn(step -> step.get("run") != null).singleElement().satisfies(step -> {
            assertThat(map(step, "env")).containsEntry("SHARED", "${{ steps.shared.outputs.path }}");
            assertThat(step.get("run").toString()).contains("cp -al \"$SHARED/modules-2\" ~/.gradle/caches/");
        });
    }

    @Test
    void whatDependabotsUpdateBringsIsStillVerifiedFromAnEmptyCache() throws IOException {
        // A warm cache can hide a checksum that the generated metadata lacks; see docs/dev/testing.md,
        // Dependency verification.
        assertThat(using(steps(jobs().get("checksums")), ACTION)).containsEntry("if", "env.IS_DEPENDABOT != 'true'");
    }

    @Test
    void onlyMainSavesThemAndOnlyAfterStrictVerification() throws IOException {
        Map<String, Map<String, Object>> jobs = jobs();

        assertThat(jobs.keySet().stream().filter(name -> jobs.get(name).toString().contains(SAVE)))
                .containsExactly(WRITER);
        Map<String, Object> writer = jobs.get(WRITER);
        // No other job waits for it, so a rate limit it runs into holds up no release of its run.
        assertThat(writer).containsEntry("if", "github.event_name == 'push'").doesNotContainKey("continue-on-error");
        assertThat(jobs.values()).noneMatch(job -> String.valueOf(job.get("needs")).contains(WRITER));

        List<Map<String, Object>> steps = steps(writer);
        assertThat(map(using(steps, ACTION), WITH)).containsEntry("lookup-only", true);
        assertThat(steps).filteredOn(step -> step.get("run") != null).singleElement().satisfies(step -> {
            assertThat(step).containsEntry("if", "steps.shared.outputs.complete != 'true'")
                    .containsEntry("id", "download")
                    // Without pipefail, which naming the shell turns on, a failed download would count as done.
                    .containsEntry("shell", "bash");
            assertThat(step.get("run").toString())
                    .contains("--dependency-verification strict", "verifyDependencyChecksums");
            // An empty Gradle home: what is saved is then all this build needs, and nothing it no longer does.
            assertThat(map(step, "env"))
                    .containsEntry("GRADLE_USER_HOME", "${{ runner.temp }}/shared-dependencies-home");
        });
        assertThat(steps.getLast()).isEqualTo(using(steps, SAVE))
                .containsEntry("if", "steps.download.outputs.done == 'true'");
    }

    @Test
    void theActionPointsGradleAtWhatItRestores() throws IOException {
        // A mistake here fails nothing: Gradle would download everything again, as if there were no copy.
        List<Map<String, Object>> steps = steps(map(load(".github/actions/shared-dependencies/action.yml"), "runs"));

        assertThat(map(using(steps, RESTORE), WITH)).containsEntry("path", "~/.gradle-shared-dependencies");
        assertThat(steps.getLast().get("run").toString())
                .contains("directory=\"$HOME/.gradle-shared-dependencies\"\n")
                .contains("echo \"GRADLE_RO_DEP_CACHE=$directory\" >> \"$GITHUB_ENV\"\n");
    }

    /**
     * What a pull request adds is in no copy yet, and a minute was too short once. The project's own properties reach
     * every job, also those whose Gradle has a home of its own, as in the image built from source.
     */
    @Test
    void gradleWaitsFourMinutesForARateLimitInEveryJob() throws IOException {
        String retries = "org.gradle.internal.repository.";

        assertThat(Files.readAllLines(Path.of("gradle.properties"))).contains(
                "systemProp." + retries + "max.tentatives=8", "systemProp." + retries + "initial.backoff=2000");
        assertThat(Files.readString(Path.of(CI))).doesNotContain(retries);
    }

    @Test
    void theyAreFoundUnderTheKeyAndPathTheyAreSavedUnder() throws IOException {
        Map<String, Object> action = load(".github/actions/shared-dependencies/action.yml");
        Map<String, Object> restore = map(using(steps(map(action, "runs")), RESTORE), WITH);
        Map<String, Object> save = map(using(steps(jobs().get(WRITER)), SAVE), WITH);

        assertThat(save).containsEntry("path", restore.get("path"))
                .containsEntry("key", "${{ steps.shared.outputs.key }}");
        assertThat(map(map(action, "outputs"), "key"))
                .containsEntry("value", "${{ steps.restore.outputs.cache-primary-key }}");
        // Without an exact match, the last copy saved still holds most files.
        assertThat(restore.get("key").toString()).startsWith(restore.get("restore-keys").toString());
        for (String file : List.of("gradle/libs.versions.toml", "gradle/verification-metadata.xml",
                "gradle/wrapper/gradle-wrapper.properties")) {
            assertThat(restore.get("key").toString()).contains("'" + file + "'");
            assertThat(Path.of(file)).exists();
        }
    }

    /** Whether the step runs the build, which the Dockerfile and CodeQL's scan of the Java code do as well. */
    private static boolean runsGradle(Map<String, Object> step) {
        String uses = String.valueOf(step.get(USES));
        boolean submits = String.valueOf(step.get(WITH)).contains("download-and-submit");
        return String.valueOf(step.get("run")).contains("./gradlew")
                || uses.startsWith("gradle/actions/") && !submits
                || uses.startsWith("docker/build-push-action@")
                || uses.startsWith("github/codeql-action/init@");
    }

    private static Map<String, Object> using(List<Map<String, Object>> steps, String action) {
        return steps.stream().filter(step -> String.valueOf(step.get(USES)).startsWith(action))
                .reduce((first, second) -> {
                    throw new AssertionError("More than one step uses " + action);
                }).orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> jobs() throws IOException {
        return (Map<String, Map<String, Object>>) load(CI).get("jobs");
    }

    private static Map<String, Object> load(String path) throws IOException {
        try (var input = Files.newInputStream(Path.of(path))) {
            return new Yaml().load(input);
        }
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
