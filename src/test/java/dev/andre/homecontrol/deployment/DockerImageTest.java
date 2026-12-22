package dev.andre.homecontrol.deployment;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.io.ClassPathResource;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The one Dockerfile, and what CI and the HEALTHCHECK rely on in it. */
class DockerImageTest {
    private static final String JDK_JAVA_OPTIONS = "JDK_JAVA_OPTIONS";
    private static final String JAVA_TOOL_OPTIONS = "JAVA_TOOL_OPTIONS";
    private static final String COMPOSE = "compose.yaml";
    private static final String CASAOS = "casaos/docker-compose.yml";
    private static final String CASAOS_BLUETOOTH = "casaos/docker-compose.bluetooth.yml";
    private static final String SERVICE = "shield-remote";

    @Test
    void theRuntimeTakesItsJarFromTheJarStage() throws Exception {
        String dockerfile = Files.readString(Path.of("Dockerfile"));

        assertThat(dockerfile).contains("\nFROM scratch AS jar\n");
        assertThat(runtime(dockerfile)).contains("\nCOPY --from=jar /*.jar /app/app.jar\n");
        assertThat(Path.of("Dockerfile.dist")).doesNotExist();
    }

    @Test
    void ciPassesTheJarItBuiltAsTheJarStage() throws Exception {
        // CI builds the jar once and hands it to every image build, which then skips Gradle. The tested build and
        // the build that pushes the tested image must be the same build.
        Map<String, Object> action = map(load(".github/actions/smoke-image/action.yml"), "runs");

        assertThat(stepsUsing(action, "docker/build-push-action@")).hasSize(2)
                .allSatisfy(step -> assertThat(map(step, "with"))
                        .containsEntry("context", ".")
                        .containsEntry("file", "Dockerfile")
                        .containsEntry("build-contexts", "jar=dist"));
    }

    @Test
    void theBuildStageUsesTheWrapperWithAGradleCache() throws Exception {
        String dockerfile = Files.readString(Path.of("Dockerfile"));

        assertThat(dockerfile).contains("\nENV GRADLE_USER_HOME=/gradle-home\n")
                .contains("""

                        RUN --mount=type=cache,target=/gradle-home \\
                            --mount=type=bind,from=dependencies,target=/dependencies,rw \\
                            if [ -d /dependencies/modules-2 ]; then export GRADLE_RO_DEP_CACHE=/dependencies; fi \\
                            && ./gradlew --no-daemon bootJar
                        """)
                // Nothing is there unless CI brings it, so a build from source downloads and verifies its dependencies.
                .contains("\nFROM scratch AS dependencies\n\n");
    }

    @Test
    void theGradleTheWrapperDownloadsIsVerified() throws Exception {
        // A build from source downloads Gradle inside the image build; the wrapper checks it against this checksum,
        // as every other download of the build is checked (the base images by digest, the dependencies by
        // gradle/verification-metadata.xml).
        String properties = Files.readString(Path.of("gradle/wrapper/gradle-wrapper.properties"));

        assertThat(properties).containsPattern("(?m)^distributionSha256Sum=[0-9a-f]{64}$");
    }

    /** The build copies the whole checkout, so what is only on this machine must not reach the builder. */
    @Test
    void whatGitIgnoresStaysOutOfTheBuild() throws Exception {
        List<String> ignoredByDocker = Files.readAllLines(Path.of(".dockerignore"));

        List<String> ignoredByGit = Files.readAllLines(Path.of(".gitignore")).stream()
                .filter(line -> !line.isBlank() && !line.startsWith("#") && !line.startsWith("!"))
                .map(line -> line.replaceFirst("/\\*?$", ""))
                // Docker takes every pattern from the top; Git one without a slash at any depth.
                .map(name -> name.contains("/") ? name.replaceFirst("^/", "") : "**/" + name).toList();
        assertThat(ignoredByGit).contains("data", "**/build", "**/*.p12");
        assertThat(ignoredByDocker).containsAll(ignoredByGit);
    }

    @Test
    void theImageChecksItsHealth() throws Exception {
        String runtime = runtime(Files.readString(Path.of("Dockerfile")));

        assertThat(runtime).contains("HEALTHCHECK ")
                .contains("/dev/tcp/127.0.0.1/${SERVER_PORT:-8080}")
                .contains("GET /health HTTP/1.0\\\\r\\\\nHost: 127.0.0.1\\\\r\\\\n");
    }

    @Test
    void theJvmExitsWhenItRunsOutOfMemory() throws Exception {
        // Exit code 3 lets `restart: unless-stopped` recover an app whose session loops or rail ticker an
        // OutOfMemoryError ended. It sits on the command line, after JDK_JAVA_OPTIONS, so no option there drops it.
        String runtime = runtime(Files.readString(Path.of("Dockerfile")));

        assertThat(runtime).contains("\nENTRYPOINT [\"java\", \"-XX:+ExitOnOutOfMemoryError\", \"-jar\", "
                + "\"/app/app.jar\", \"--home-control.data-dir=/data\"]");
        // The image leaves both variables to the household.
        assertThat(runtime.lines().filter(line -> line.startsWith("ENV ") || line.startsWith("ARG ")))
                .isNotEmpty()
                .noneMatch(line -> line.contains(JDK_JAVA_OPTIONS) || line.contains(JAVA_TOOL_OPTIONS));
    }

    @ParameterizedTest
    @ValueSource(strings = {COMPOSE, "compose.bluetooth.yaml", CASAOS, CASAOS_BLUETOOTH})
    void noManifestReplacesTheEntrypoint(String manifest) throws Exception {
        // The Java options are the household's to set; a manifest that set them, or its own entrypoint, would
        // take the place of what they set or of the image's exit on running out of memory.
        Map<String, Object> service = map(map(load(manifest), "services"), SERVICE);

        assertThat(service).isNotNull().doesNotContainKey("entrypoint");
        assertThat(String.valueOf(service.get("environment")))
                .doesNotContain(JDK_JAVA_OPTIONS).doesNotContain(JAVA_TOOL_OPTIONS);
    }

    @ParameterizedTest
    @ValueSource(strings = {COMPOSE, CASAOS})
    void theDefaultManifestsTakeAwayWhatTheAppDoesNotNeed(String manifest) throws Exception {
        // CasaOS runs the app as root in the host's network: without this, code that gets to run in it could capture the
        // LAN's traffic, send its own under another device's address, and change the app. The app needs its port,
        // multicast, /data and a scratch directory.
        Map<String, Object> service = map(map(load(manifest), "services"), SERVICE);

        assertThat(service).containsEntry("cap_drop", List.of("ALL"))
                .containsEntry("security_opt", List.of("no-new-privileges:true"))
                .containsEntry("read_only", true)
                .containsEntry("tmpfs", List.of("/tmp"))
                .doesNotContainKeys("cap_add", "privileged", "devices");
    }

    @Test
    void theSmokeTestStartsTheImageWithWhatTheManifestsLeaveIt() throws Exception {
        // A change that needs a capability, or a write outside /data and /tmp, must fail in CI and not on a server.
        String script = Files.readString(Path.of("scripts/smoke-test-image.sh"));

        assertThat(script.lines()).contains(
                "  confinement=(--cap-drop ALL --security-opt no-new-privileges:true --read-only --tmpfs /tmp)");
        assertThat(script.lines().filter(line -> line.contains("docker run") && !line.contains("--entrypoint")
                && !line.startsWith("#")))
                .as("every start of the app").isNotEmpty()
                .allMatch(line -> line.contains("\"${confinement[@]}\""));
    }

    @ParameterizedTest
    @ValueSource(strings = {COMPOSE, CASAOS, CASAOS_BLUETOOTH})
    void theContainersLogIsBounded(String manifest) throws Exception {
        // Docker keeps a container's log without a limit, on many a home server on an SD card.
        assertThat(map(map(map(load(manifest), "services"), SERVICE), "logging"))
                .containsEntry("driver", "json-file")
                .containsEntry("options", Map.of("max-size", "10m", "max-file", "3"));
    }

    @ParameterizedTest
    @ValueSource(strings = {COMPOSE, CASAOS, CASAOS_BLUETOOTH})
    void dockerLetsTheAppFinishStopping(String manifest) throws Exception {
        // The app first waits for the requests in flight and then closes its connections and players. Docker kills it
        // when the grace period, 10 s unless a manifest says otherwise, is over.
        Duration requestsInFlight = lifecycle().getTimeoutPerShutdownPhase();
        Object grace = map(map(load(manifest), "services"), SERVICE).get("stop_grace_period");

        assertThat(grace).isNotNull();
        assertThat(DurationStyle.detectAndParse(grace.toString()))
                .isGreaterThanOrEqualTo(requestsInFlight.plusSeconds(15));
    }

    @Test
    void theComposeFileShowsHowToSetTheTimeZone() throws Exception {
        assertThat(Files.readString(Path.of(COMPOSE))).contains("\n    # environment:\n    #   TZ: Europe/Berlin\n");
    }

    /** What application.yaml says about starting and stopping, and Spring Boot's defaults for the rest. */
    private static LifecycleProperties lifecycle() throws Exception {
        var sources = new MutablePropertySources();
        new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yaml"))
                .forEach(sources::addLast);
        return new Binder(ConfigurationPropertySources.from(sources))
                .bindOrCreate("spring.lifecycle", LifecycleProperties.class);
    }

    private static String runtime(String dockerfile) {
        return dockerfile.substring(dockerfile.lastIndexOf("\nFROM "));
    }

    private static Map<String, Object> load(String path) throws Exception {
        try (InputStream input = Files.newInputStream(Path.of(path))) {
            return new Yaml().load(input);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> parent, String key) {
        return (Map<String, Object>) parent.get(key);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> stepsUsing(Map<String, Object> job, String action) {
        return ((List<Map<String, Object>>) job.get("steps")).stream()
                .filter(step -> String.valueOf(step.get("uses")).startsWith(action)).toList();
    }
}
