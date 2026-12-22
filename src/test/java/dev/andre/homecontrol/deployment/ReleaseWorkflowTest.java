package dev.andre.homecontrol.deployment;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static java.util.function.Function.identity;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toMap;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a push to main releases: the commits' features and fixes, and otherwise the libraries and the base image that
 * have changed in what ships. scripts/release-plan.sh decides it, and runs here in a small repository of its own. That
 * repository's gradlew stands in for Gradle: it lists what the checkout's gradle/libraries.txt names.
 */
class ReleaseWorkflowTest {
    private static final Path PLAN = Path.of("scripts/release-plan.sh").toAbsolutePath();
    private static final Path NEWEST_RELEASE = Path.of("scripts/check-newest-release.sh").toAbsolutePath();
    private static final Path SHIPPED_LIBRARIES = Path.of("scripts/check-shipped-libraries.sh").toAbsolutePath();
    private static final String DOCKERFILE = "Dockerfile";
    private static final String LIBRARIES = "gradle/libraries.txt";
    private static final String TOOLS = "gradle/libs.versions.toml";
    private static final String LAST_RELEASE = "v0.26.1";
    private static final String NEXT_PATCH = "0.26.2";
    private static final String NEXT_MINOR = "v0.27.0";
    private static final String OLD_BASE = "9d77fb5aea608a432ba5d27f56955e785b8f7f2f646672f702d1c662d4de556c";
    private static final String NEW_BASE = "daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a";
    private static final String NOTHING = "nothing will be published";
    private static final String NO_RELEASE = "release=false";
    private static final String BUMP_BASE = "build(deps): bump eclipse-temurin";
    private static final String SKIPPED = "SKIPPED";
    private static final String ON_MAIN = "ON_MAIN";
    private static final String NEXT = "NEXT";
    private static final String TAG = "TAG";
    private static final String CHANGELOG = "CHANGELOG";
    private static final String OVERTAKEN = "another one came in after this run began";
    private static final String OUTPUT_FILE = "GITHUB_OUTPUT";

    @TempDir
    Path repository;
    @TempDir
    Path runner;

    @BeforeEach
    void theLastReleaseIsTagged() throws Exception {
        git("init", "-q", "-b", "main");
        write(DOCKERFILE, dockerfile("build-1", OLD_BASE));
        write(LIBRARIES, "com.example:jackson\t3.3.0\ncom.example:tomcat\t11.0.29\n");
        write(TOOLS, "errorprone = \"2.53.0\"\n");
        write("src/main/java/App.java", "class App {}\n");
        write("gradlew", """
                #!/usr/bin/env bash
                echo "$PWD" >> "%s"
                while (($#)); do
                  case "$1" in
                    --init-script) init="$2"; shift ;;
                    -PshippedLibrariesFile=*) list="${1#*=}" ;;
                    -*) ;;
                    *) task="$1" ;;
                  esac
                  shift
                done
                # Like Gradle, it knows the task only from the script that adds it.
                grep -qF "tasks.register(\\"$task\\")" "$init" || exit 1
                cat gradle/libraries.txt > "$list"
                """.formatted(gradleRuns()));
        Files.setPosixFilePermissions(repository.resolve("gradlew"), PosixFilePermissions.fromString("rwxr-xr-x"));
        commit("fix: the last release");
        git("tag", LAST_RELEASE);
    }

    @Test
    void anUpdatedLibraryReleasesAPatchThatNamesIt() throws Exception {
        write(LIBRARIES, "com.example:tomcat\t11.0.30\ncom.example:jackson\t3.3.0\n");
        commit("build(deps): bump the tomcat group");

        Plan plan = push();

        assertThat(plan.outputs()).containsExactly(
                "release=true", "version=0.26.2", "majorminor=0.26", "tag=v0.26.2", "previous=v0.26.1");
        assertThat(plan.notes()).isEqualTo("""
                ### Dependency updates

                * com.example:tomcat: 11.0.29 to 11.0.30
                """);
        assertThat(plan.summary())
                .contains("Releasing v0.26.2 (was v0.26.1).", "com.example:tomcat: 11.0.29 to 11.0.30");
    }

    @Test
    void aLibraryThatComesOrGoesReleasesAPatchToo() throws Exception {
        write(LIBRARIES, "com.example:jackson\t3.3.0\ncom.example:tomcat-core\t12.0.0\n");
        commit("build: move to the next Tomcat");

        assertThat(push().notes()).contains("""
                * com.example:tomcat-core: 12.0.0 added
                * com.example:tomcat: 11.0.29 removed
                """);
    }

    @Test
    void aRebuiltBaseImageReleasesAPatchWithoutAskingGradle() throws Exception {
        write(DOCKERFILE, dockerfile("build-1", NEW_BASE));
        commit(BUMP_BASE);

        Plan plan = push();

        assertThat(plan.outputs()).contains("release=true", "version=0.26.2");
        assertThat(plan.notes()).contains(
                "* The base image eclipse-temurin:25-jre, rebuilt: sha256:9d77fb5aea60 to sha256:daac5882d913\n");
        assertThat(gradleRuns()).doesNotExist();
    }

    @Test
    void anUpdateOfABuildToolReleasesNothing() throws Exception {
        write(DOCKERFILE, dockerfile("build-2", OLD_BASE));
        write(TOOLS, "errorprone = \"2.54.0\"\n");
        commit("build(deps): bump the build image and Error Prone");

        Plan plan = push();

        assertThat(plan.outputs()).containsExactly(NO_RELEASE);
        assertThat(plan.summary()).contains(NOTHING);
        assertThat(plan.notes()).isEmpty();
        // Gradle was asked at both commits, and never in the checkout, where the jar is built.
        assertThat(gradleRuns()).content().hasLineCount(2).doesNotContain(repository.toString());
    }

    @Test
    void gradleIsNotAskedWhenNoBuildFileChanged() throws Exception {
        for (String file : List.of("src/main/java/App.java", "core/src/main/java/Core.java",
                "docs/user/devices.md", ".github/workflows/ci.yml", "scripts/e2e.sh", "casaos/docker-compose.yml",
                "README.md", "compose.yaml")) {
            write(file, "changed\n");
        }
        commit("refactor: everything but the build");

        assertThat(push().outputs()).containsExactly(NO_RELEASE);
        assertThat(gradleRuns()).doesNotExist();
    }

    @Test
    void whatWasReleasedIsNotReleasedAgain() throws Exception {
        write(DOCKERFILE, dockerfile("build-1", NEW_BASE));
        commit(BUMP_BASE);
        git("tag", "v0.26.2");

        assertThat(push().outputs()).containsExactly(NO_RELEASE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "false"})
    void anOlderRunDoesNotReleaseOverANewerVersion(String skipped) throws Exception {
        write(DOCKERFILE, dockerfile("build-1", NEW_BASE));
        commit(BUMP_BASE);
        write("src/main/java/App.java", "class App { }\n");
        commit("fix: released from a later push");
        git("tag", "v0.26.2");
        git("checkout", "-q", "--detach", "HEAD~1");

        // Whether the older commit is a feature or a fix itself, or changes only what ships.
        Plan plan = plan(Map.of(SKIPPED, skipped, NEXT, NEXT_PATCH, TAG, "v" + NEXT_PATCH, ON_MAIN, "true"));

        assertThat(plan.outputs()).containsExactly(NO_RELEASE);
        assertThat(plan.summary()).contains("v0.26.2", NOTHING);
    }

    /**
     * The failed jobs of an older run can be started again without the job that plans, so the jobs that publish look
     * once more before they move {@code latest}.
     */
    @ParameterizedTest
    @CsvSource({"release, PREVIOUS TAG", "release-bluetooth, TAG"})
    void aJobThatPublishesFirstLooksForANewerRelease(String job, String variables) throws Exception {
        Map<String, Object> first = steps(job).stream().filter(step -> step.get("run") != null).findFirst().orElseThrow();
        List<String> names = List.of(variables.split(" "));

        assertThat(first)
                .containsEntry("run", "scripts/check-newest-release.sh "
                        + names.stream().map(name -> "\"$" + name + "\"").collect(joining(" ")))
                .containsEntry("env", names.stream().collect(toMap(identity(),
                        name -> "${{ needs.jar.outputs." + name.toLowerCase(Locale.ROOT) + " }}")));
    }

    @Test
    void nothingIsPublishedOnceANewerReleaseCameIn() throws Exception {
        theRepositoryIsItsOwnRemote();
        // Newer than v0.26.1 only as text.
        git("tag", "v0.9.0");
        assertThat(script(NEWEST_RELEASE, LAST_RELEASE).exitCode()).isZero();

        git("tag", NEXT_MINOR);

        Result overtaken = script(NEWEST_RELEASE, LAST_RELEASE);
        assertThat(overtaken.exitCode()).isEqualTo(1);
        assertThat(overtaken.output()).contains("::error::", NEXT_MINOR, LAST_RELEASE, OVERTAKEN);
    }

    /** The release job pushes its tag before it makes the GitHub release and the attestation, which can fail. */
    @Test
    void aRunThatFailedAfterItTaggedItsReleaseIsToldWhatIsMissing() throws Exception {
        theRepositoryIsItsOwnRemote();
        tagAsCiDoes(NEXT_MINOR);

        Result again = script(NEWEST_RELEASE, LAST_RELEASE, NEXT_MINOR);

        assertThat(again.exitCode()).isEqualTo(1);
        assertThat(again.output()).contains("::error::This run has already published and tagged v0.27.0.",
                "docs/dev/ci-and-releases.md#from-the-version-to-the-image").doesNotContain(OVERTAKEN);
    }

    /** An older run that failed before it published had planned the version that the next one then released. */
    @Test
    void theSameVersionFromAnotherCommitIsAnotherRelease() throws Exception {
        theRepositoryIsItsOwnRemote();
        write("src/main/java/App.java", "class App { }\n");
        commit("fix: released from a later push");
        tagAsCiDoes(NEXT_MINOR);
        git("checkout", "-q", "--detach", "HEAD~1");

        Result overtaken = script(NEWEST_RELEASE, LAST_RELEASE, NEXT_MINOR);

        assertThat(overtaken.exitCode()).isEqualTo(1);
        assertThat(overtaken.output()).contains("::error::", OVERTAKEN);
    }

    @Test
    void theFirstReleaseHasNoneBeforeIt() throws Exception {
        git("tag", "-d", LAST_RELEASE);

        Plan plan = plan(Map.of(SKIPPED, "false", NEXT, "0.1.0", TAG, "v0.1.0", ON_MAIN, "true"));

        assertThat(plan.outputs()).contains("release=true", "tag=v0.1.0", "previous=v0.0.0");
        theRepositoryIsItsOwnRemote();
        assertThat(script(NEWEST_RELEASE, "v0.0.0").exitCode()).isZero();
    }

    @Test
    void aPullRequestOnlySaysWhatMergingWouldRelease() throws Exception {
        write(LIBRARIES, "com.example:jackson\t3.3.1\ncom.example:tomcat\t11.0.29\n");
        commit("build(deps): bump jackson");

        Plan plan = plan(Map.of(SKIPPED, "true", ON_MAIN, "false"));

        assertThat(plan.outputs()).containsExactly(NO_RELEASE);
        assertThat(plan.summary()).contains("Merging this would release v0.26.2 (now v0.26.1).",
                "* com.example:jackson: 3.3.0 to 3.3.1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"exit 1", "exit 0",
            "for argument in \"$@\"; do if [[ \"$argument\" == -P* ]]; then true > \"${argument#*=}\"; fi; done"})
    void aComparisonThatFailsFailsTheRun(String brokenGradle) throws Exception {
        // Gradle that fails, writes no list, or an empty one.
        write("gradlew", "#!/usr/bin/env bash\n" + brokenGradle + "\n");
        commit("build: change how the build works");

        Plan plan = push();

        assertThat(plan.exitCode()).isEqualTo(1);
        assertThat(plan.outputs()).isEmpty();
        assertThat(plan.log()).contains("::error::", LAST_RELEASE);
    }

    @Test
    void aRuntimeWithoutAPinnedBaseImageFailsTheRun() throws Exception {
        write(DOCKERFILE, "FROM eclipse-temurin:25-jre\n");
        commit("build: no longer pin the base image");

        Plan plan = push();

        assertThat(plan.exitCode()).isEqualTo(1);
        assertThat(plan.outputs()).isEmpty();
        assertThat(plan.log()).contains("::error::", "eclipse-temurin:25-jre");
    }

    /** A test tool is on Gradle's other classpaths, and a list of one of those would release the app for it. */
    @Test
    void onlyWhatTheJarPacksCounts() throws Exception {
        assertThat(Path.of("scripts/shipped-libraries.init.gradle.kts")).content()
                .contains("configurations.named(\"productionRuntimeClasspath\")").doesNotContain("runtimeClasspath");
    }

    /** CI runs this check on the jar it has built, so that the list cannot stray from what is packed. */
    @Test
    void theListOfLibrariesIsTheOneInTheJar() throws Exception {
        write(LIBRARIES, "com.example:jackson\t3.3.0\norg.springframework.boot:spring-boot-starter-web\t4.2.0\n");

        Result check = script(SHIPPED_LIBRARIES, jarWith("home-control-core-0.26.2", "jackson-3.3.0"));

        assertThat(check.exitCode()).as(check.output()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"jackson-3.3.0", "jackson-3.3.0 tomcat-11.0.30",
            "jackson-3.3.0 tomcat-11.0.29 httpclient5-5.6.5"})
    void aListThatIsNotTheOneInTheJarFailsTheRun(String packed) throws Exception {
        Result check = script(SHIPPED_LIBRARIES, jarWith(packed.split(" ")));

        assertThat(check.exitCode()).isEqualTo(1);
        assertThat(check.output()).contains("::error::");
    }

    @Test
    void withoutAReleaseThereIsNothingToCompareWith() throws Exception {
        git("tag", "-d", LAST_RELEASE);

        Plan plan = push();

        assertThat(plan.outputs()).containsExactly(NO_RELEASE);
        assertThat(plan.summary()).contains(NOTHING);
    }

    @Test
    void aFeatureOrAFixReleasesWhatTheCommitsAskForWithoutComparing() throws Exception {
        write(LIBRARIES, "com.example:jackson\t3.3.1\ncom.example:tomcat\t11.0.29\n");
        commit("feat: a feature beside an update");
        // Text of a commit message: it must reach the notes as it is and never run.
        String changelog = "### Features\n\n* a \"feature\" $(touch pwned) `touch pwned` ${HOME}";

        Plan plan = plan(Map.of(SKIPPED, "false", NEXT, "0.27.0", TAG, NEXT_MINOR, ON_MAIN, "true",
                CHANGELOG, changelog));

        assertThat(plan.outputs()).containsExactly(
                "release=true", "version=0.27.0", "majorminor=0.27", "tag=v0.27.0", "previous=v0.26.1");
        assertThat(plan.notes()).isEqualTo(changelog + "\n");
        assertThat(repository.resolve("pwned")).doesNotExist();
        assertThat(gradleRuns()).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "false"})
    void aBreakingChangeIsRefusedWhileTheProjectIsBelowOne(String onMain) throws Exception {
        Plan plan = plan(Map.of(SKIPPED, "false", NEXT, "1.0.0", TAG, "v1.0.0", ON_MAIN, onMain));

        assertThat(plan.exitCode()).isEqualTo(1);
        assertThat(plan.outputs()).isEmpty();
        assertThat(plan.log()).contains("::error::Refusing to promote v0.26.1 to 1.0.0.");
    }

    @Test
    void aVersionStepThatSaysNothingFailsTheRun() throws Exception {
        Plan plan = plan(Map.of(SKIPPED, "", ON_MAIN, "true"));

        assertThat(plan.exitCode()).isEqualTo(1);
        assertThat(plan.outputs()).isEmpty();
    }

    @Test
    void ciDecidesWithTheScriptBeforeItBuildsTheJar() throws Exception {
        List<Map<String, Object>> steps = steps("jar");
        List<String> order = new ArrayList<>(steps.stream()
                .map(step -> String.valueOf(step.getOrDefault("uses", step.get("run"))).strip()).toList());
        order.replaceAll(step -> step.replaceFirst("@[0-9a-f]{40}$", ""));

        // The action leaves its token in the remote's address; it goes before Gradle runs any third-party code.
        assertThat(order).containsSubsequence(
                "TriPSs/conventional-changelog-action",
                "git remote set-url origin \"$GITHUB_SERVER_URL/$GITHUB_REPOSITORY.git\"",
                "./.github/actions/shared-dependencies",
                "gradle/actions/setup-gradle",
                "scripts/release-plan.sh",
                "./gradlew bootJar ${VERSION:+\"-PreleaseVersion=$VERSION\"}",
                "scripts/check-shipped-libraries.sh build/libs/*.jar");

        Map<String, Object> plan = steps.stream().filter(step -> "plan".equals(step.get("id")))
                .findFirst().orElseThrow();
        assertThat(map(plan, "env")).containsOnly(
                Map.entry(SKIPPED, "${{ steps.version.outputs.skipped }}"),
                Map.entry(NEXT, "${{ steps.version.outputs.version }}"),
                Map.entry(TAG, "${{ steps.version.outputs.tag }}"),
                Map.entry(CHANGELOG, "${{ steps.version.outputs.clean_changelog }}"),
                Map.entry(ON_MAIN, "${{ github.event_name == 'push' && github.ref == 'refs/heads/main' }}"),
                Map.entry("NOTES", "${{ runner.temp }}/notes.md"));
        assertThat(steps).filteredOn(step -> step.get("run") != null)
                .noneMatch(step -> step.get("run").toString().contains("${{"));
    }

    /** The smoke tests push the image they ran once there is a version, and Gradle, so third-party code, plans it. */
    @Test
    void aPullRequestNeverHasAVersionToPush() throws Exception {
        assertThat(map(map(jobs(), "jar"), "outputs"))
                .containsEntry("version", "${{ github.event_name == 'push' && steps.plan.outputs.version || '' }}");
    }

    @Test
    void aReleaseStillWaitsForEveryGateAndHappensOnMainAlone() throws Exception {
        Map<String, Object> release = map(jobs(), "release");

        assertThat(release).containsEntry("needs",
                        List.of("jar", "test", "image", "smoke", "e2e-chromium", "e2e-firefox", "e2e-webkit", "sonar"))
                .containsEntry("if", "github.event_name == 'push' && github.ref == 'refs/heads/main'"
                        + " && needs.jar.outputs.release == 'true'");
    }

    @Test
    void theImageStartsFromABaseImageTheScriptCanCompare() throws Exception {
        List<String> stages = Files.readAllLines(Path.of(DOCKERFILE)).stream()
                .filter(line -> line.startsWith("FROM ")).toList();

        assertThat(stages.getLast()).matches("FROM [a-z0-9./-]+:[a-z0-9.-]+@sha256:[0-9a-f]{64}");
    }

    private static String dockerfile(String buildImage, String base) {
        return """
                FROM gradle:%s AS build
                FROM scratch AS jar
                COPY --from=build /app.jar /
                FROM eclipse-temurin:25-jre@sha256:%s
                COPY --from=jar /*.jar /app/app.jar
                """.formatted(buildImage, base);
    }

    /** Where the stand-in for Gradle notes each run; missing if it never ran. */
    private Path gradleRuns() {
        return runner.resolve("gradle-runs");
    }

    /** The jar of the app, as far as the check of its libraries reads it. */
    private String jarWith(String... libraries) throws IOException {
        Path jar = runner.resolve("app.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new ZipEntry("BOOT-INF/classpath.idx"));
            for (String library : libraries) {
                zip.write(("- \"BOOT-INF/lib/" + library + ".jar\"\n").getBytes(StandardCharsets.UTF_8));
            }
        }
        return jar.toString();
    }

    /** Runs a script of the project in the repository. */
    private Result script(Path script, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("bash", script.toString()));
        command.addAll(Arrays.asList(arguments));
        return run(new ProcessBuilder(command).directory(repository.toFile()).redirectErrorStream(true));
    }

    private Plan push() throws Exception {
        return plan(Map.of(SKIPPED, "true", ON_MAIN, "true"));
    }

    private Plan plan(Map<String, String> inputs) throws Exception {
        Path outputs = Files.writeString(runner.resolve(OUTPUT_FILE), "");
        Path summary = Files.writeString(runner.resolve("summary"), "");
        Path notes = runner.resolve("notes.md");
        ProcessBuilder builder = new ProcessBuilder("bash", PLAN.toString()).directory(repository.toFile())
                .redirectErrorStream(true);
        for (String input : List.of(SKIPPED, NEXT, TAG, CHANGELOG, ON_MAIN)) {
            builder.environment().put(input, inputs.getOrDefault(input, ""));
        }
        builder.environment().putAll(Map.of(OUTPUT_FILE, outputs.toString(),
                "GITHUB_STEP_SUMMARY", summary.toString(), "NOTES", notes.toString()));
        Result result = run(builder);
        return new Plan(result.exitCode(), Files.readAllLines(outputs), Files.readString(summary),
                Files.exists(notes) ? Files.readString(notes) : "", result.output());
    }

    private record Plan(int exitCode, List<String> outputs, String summary, String notes, String log) {
    }

    private void write(String file, String content) throws IOException {
        Path path = repository.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }

    private void commit(String message) throws Exception {
        git("add", "--all");
        gitAsTest("commit", "-q", "-m", message);
    }

    /** Tags the commit with an annotated tag: an object of its own, which names the commit. */
    private void tagAsCiDoes(String tag) throws Exception {
        gitAsTest("tag", "-a", tag, "-m", tag);
    }

    private void theRepositoryIsItsOwnRemote() throws Exception {
        git("remote", "add", "origin", repository.toString());
    }

    private void gitAsTest(String... arguments) throws Exception {
        List<String> all = new ArrayList<>(List.of("-c", "user.name=test", "-c", "user.email=test@example.invalid",
                "-c", "commit.gpgsign=false", "-c", "tag.gpgsign=false"));
        all.addAll(Arrays.asList(arguments));
        git(all.toArray(String[]::new));
    }

    private void git(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(Arrays.asList(arguments));
        Result result = run(new ProcessBuilder(command).directory(repository.toFile()).redirectErrorStream(true));
        assertThat(result.exitCode()).as(result.output()).isZero();
    }

    private static Result run(ProcessBuilder builder) throws IOException, InterruptedException {
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Result(process.waitFor(), output);
    }

    private record Result(int exitCode, String output) {
    }

    private static Map<String, Object> jobs() throws IOException {
        try (InputStream input = Files.newInputStream(Path.of(".github/workflows/ci.yml"))) {
            return map(new Yaml().load(input), "jobs");
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> steps(String job) throws IOException {
        return (List<Map<String, Object>>) map(jobs(), job).get("steps");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> parent, String key) {
        return (Map<String, Object>) parent.get(key);
    }
}
