package dev.andre.homecontrol.deployment;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Releases and the changelog are made from commit messages, so CI checks every commit of a pull request. */
class CommitMessagesTest {

    @Test
    void conventionalSubjectsPass() throws Exception {
        Result result = check("""
                feat: GET /health answers ok without a login
                fix(web): the setup page keeps its scroll position
                build(deps): bump org.bouncycastle:bcprov-jdk18on from 1.85 to 1.86
                build(deps-dev): bump c8 from 10.1.3 to 10.1.4 in /scripts/pr-summary
                fix(deps): raise Tomcat above the version Spring Boot manages
                refactor: core becomes a Gradle module of its own
                revert: feat: a feature that broke the build
                Revert "feat: GET /health answers ok without a login"
                """);

        assertThat(result.exitCode()).as(result.output()).isZero();
    }

    @Test
    void everyOtherSubjectFailsTheCheckByName() throws Exception {
        Result result = check("""
                feat: this one is fine
                Add a thing
                feature: an unknown type
                fix:a missing space
                fix:\s
                Fix: a capital type
                """);

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.output())
                .contains("Not a Conventional Commit: Add a thing")
                .contains("Not a Conventional Commit: feature: an unknown type")
                .contains("Not a Conventional Commit: fix:a missing space")
                .contains("Not a Conventional Commit: fix: \n")
                .contains("Not a Conventional Commit: Fix: a capital type")
                .doesNotContain("this one is fine");
    }

    /** A feature or a fix releases the app, so one of what is not in it would release the same app again. */
    @Test
    void aFeatureOrFixOfWhatNeverShipsFailsWithTheTypeToWrite() throws Exception {
        Result result = check("""
                fix(ci): retry a download that Maven Central throttled
                feat(test): a fake Sonos speaker
                fix(tests): wait for the speaker instead of a second
                feat(e2e): a page object for the remote
                fix(build): raise commons-lang3 on the build classpath
                fix(docs): correct a link
                fix(deps-dev): bump c8 from 10.1.3 to 10.1.4
                fix(web): the setup page keeps its scroll position
                ci: share the dependencies
                """);

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.output())
                .contains("Releases an unchanged app: fix(ci): retry a download that Maven Central throttled"
                        + " (write ci: instead)\n")
                .contains("Releases an unchanged app: feat(test): a fake Sonos speaker (write test: instead)\n")
                .contains("instead of a second (write test: instead)\n")
                .contains("a page object for the remote (write test: instead)\n")
                .contains("on the build classpath (write build: instead)\n")
                .contains("correct a link (write docs: instead)\n")
                .contains("bump c8 from 10.1.3 to 10.1.4 (write build: instead)\n")
                .contains("7 commit message(s)")
                .doesNotContain("scroll position", "share the dependencies");
    }

    /** One on main stops every run there, and a pull request of documentation alone builds nothing that stops at it. */
    @Test
    void aBreakingMarkerFailsByName() throws Exception {
        Result result = check("""
                refactor!: core becomes a Gradle module of its own
                feat(config)!: read the port from HOME_CONTROL_PORT alone
                docs: say what a breaking change is
                Revert "feat!: read the port from HOME_CONTROL_PORT alone"
                """);

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.output())
                .contains("Marks a breaking change: refactor!: core becomes a Gradle module of its own\n")
                .contains("Marks a breaking change: feat(config)!: read the port from HOME_CONTROL_PORT alone\n")
                .contains("2 commit message(s)")
                .doesNotContain("say what", "Revert \"");
    }

    /** What the changelog action takes for a breaking change's footer, wherever it stands in the body. */
    @ParameterizedTest
    @ValueSource(strings = {"BREAKING CHANGE: the port moves", "BREAKING-CHANGE: the port moves",
            "breaking change of the port, which", "  * Breaking change: the port moves", "Breaking change"})
    void aBodyLineThatMarksABreakingChangeFails(String line) throws Exception {
        Result result = check("The port was read from two places.\n" + line + "\n\nCo-Authored-By: someone\n",
                "--bodies");

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.output()).contains("Marks a breaking change: " + line + "\n");
    }

    @Test
    void aBodyThatOnlySpeaksOfOnePasses() throws Exception {
        Result result = check("""
                This breaks a Compose file that sets the old name. It is a breaking change
                in all but name. Not a type: a line of a body need not follow Conventional Commits.

                breaking changes, in the plural, are no footer
                """, "--bodies");

        assertThat(result.exitCode()).as(result.output()).isZero();
        assertThat(check("", "--bodies").exitCode()).isZero();
    }

    @Test
    void ciChecksEveryCommitOfAPullRequest() throws Exception {
        Map<String, Object> jobs = map(load(".github/workflows/ci.yml"), "jobs");
        Map<String, Object> commits = map(jobs, "commits");

        assertThat(commits).containsEntry("if", "github.event_name == 'pull_request'");
        assertThat(maps(commits, "steps").getLast())
                // Without pipefail, which naming the shell turns on, a git log that fails would pass as no commits.
                .containsEntry("shell", "bash")
                .containsEntry("run", """
                        git log --no-merges --format=%s "$BASE..$HEAD" | scripts/check-commits.sh
                        git log --no-merges --format=%b "$BASE..$HEAD" | scripts/check-commits.sh --bodies
                        """);
        assertThat(objects(map(jobs, "ci-passed"), "needs")).contains("commits");
    }

    private static Result check(String input, String... options) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("bash", "scripts/check-commits.sh"));
        command.addAll(List.of(options));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try (OutputStream in = process.getOutputStream()) {
            in.write(input.getBytes(StandardCharsets.UTF_8));
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Result(process.waitFor(), output);
    }

    private record Result(int exitCode, String output) {
    }

    private static Map<String, Object> load(String path) throws IOException {
        try (InputStream input = Files.newInputStream(Path.of(path))) {
            return new Yaml().load(input);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> parent, String key) {
        return (Map<String, Object>) parent.get(key);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> maps(Map<String, Object> parent, String key) {
        return (List<Map<String, Object>>) parent.get(key);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> objects(Map<String, Object> parent, String key) {
        return (List<Object>) parent.get(key);
    }
}
