package dev.andre.homecontrol.deployment;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * scripts/gradle.sh and scripts/e2e.sh, which build and test in a container on a machine without a JDK. A stand-in for
 * Docker notes what they run. What they run in and download is pinned, as everything else the build uses is.
 */
class BuildScriptsTest {
    private static final Path E2E_DOCKERFILE = Path.of("scripts/e2e.Dockerfile");

    @TempDir
    Path directory;

    @BeforeEach
    void standInForDocker() throws Exception {
        // It has no image yet, so e2e.sh builds one.
        Path docker = Files.writeString(directory.resolve("docker"), """
                #!/usr/bin/env bash
                echo "$*" >> "%s"
                if [[ "$1 $2" == "image inspect" ]]; then exit 1; fi
                """.formatted(directory.resolve("runs")));
        Files.setPosixFilePermissions(docker, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    @Test
    void gradleRunsInTheImageTheAppIsBuiltIn() throws Exception {
        String image = only("(?m)^FROM (gradle:\\S+@sha256:[0-9a-f]{64}) AS build$", Path.of("Dockerfile"));

        assertThat(run("scripts/gradle.sh", "test")).singleElement().asString()
                .startsWith("run --rm ").endsWith(" " + image + " ./gradlew --no-daemon -q test");
    }

    @Test
    void theBrowserTestImageIsBuiltWithTheChecksumsGradleVerifies() throws Exception {
        String version = only("(?m)^playwright = \"([^\"]+)\"$", Path.of("gradle/libs.versions.toml"));

        List<String> runs = run("scripts/e2e.sh", "-Pe2eBrowsers=chromium");

        assertThat(runs).hasSize(3);
        assertThat(runs.get(1)).startsWith("build ")
                .contains("--build-arg PLAYWRIGHT_VERSION=" + version + " ",
                        "--build-arg DRIVER_SHA256=" + checksum("driver-" + version + ".jar") + " ",
                        "--build-arg DRIVER_BUNDLE_SHA256=" + checksum("driver-bundle-" + version + ".jar") + " ");
        assertThat(runs.getLast()).endsWith(" home-control-e2e:playwright-" + version
                + " ./gradlew --no-daemon -q e2eTest -Pe2eBrowsers=chromium");
    }

    @Test
    void theBrowserTestImageChecksWhatItDownloadsBeforeItUnpacksIt() throws Exception {
        String dockerfile = Files.readString(E2E_DOCKERFILE);

        only("(?m)^FROM (gradle:\\S+@sha256:[0-9a-f]{64})$", E2E_DOCKERFILE);
        assertThat(dockerfile).containsSubsequence("fetch driver.jar", "fetch bundle.jar",
                "\"$DRIVER_SHA256  driver.jar\" \"$DRIVER_BUNDLE_SHA256  bundle.jar\" | sha256sum -c -;",
                "unzip -q driver.jar", "unzip -q bundle.jar");
    }

    private static String checksum(String jar) throws Exception {
        return only("<artifact name=\"" + Pattern.quote(jar) + "\">\\s*<sha256 value=\"([0-9a-f]{64})\"",
                Path.of("gradle/verification-metadata.xml"));
    }

    private static String only(String pattern, Path file) throws Exception {
        List<String> matches = Pattern.compile(pattern).matcher(Files.readString(file)).results()
                .map(match -> match.group(1)).toList();
        assertThat(matches).as("%s in %s", pattern, file).hasSize(1);
        return matches.getFirst();
    }

    /** What the script ran in Docker, one command a line. */
    private List<String> run(String... command) throws Exception {
        List<String> script = new ArrayList<>(List.of("bash"));
        script.addAll(List.of(command));
        ProcessBuilder builder = new ProcessBuilder(script).redirectErrorStream(true);
        builder.environment().put("HC_CONTAINER_RUNTIME", directory.resolve("docker").toString());
        builder.environment().put("HOME", directory.toString());
        builder.environment().remove("HC_GRADLE_IMAGE");
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as(output).isZero();
        return Files.readAllLines(directory.resolve("runs"));
    }
}
