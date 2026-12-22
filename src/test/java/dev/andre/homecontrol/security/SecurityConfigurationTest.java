package dev.andre.homecontrol.security;

import ch.qos.logback.classic.Level;
import dev.andre.homecontrol.storage.DataDirectory;
import dev.andre.homecontrol.testsupport.LoggedLines;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Says when {@code HOME_CONTROL_SECRET} arrived without a value, which application.yaml alone cannot tell from unset. */
class SecurityConfigurationTest {

    private static final String VARIABLE = "HOME_CONTROL_SECRET";

    @TempDir
    Path dir;

    private void start(String secret, MockEnvironment environment) {
        SecurityProperties properties = new SecurityProperties(secret, List.of(), 5, 50, Duration.ofMinutes(15),
                List.of(), false, List.of());
        new SecurityConfiguration().secretStore(new DataDirectory(dir), properties, new SecureRandom(), environment);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " "})
    void aSecretThatIsSetToNothingIsAWarning(String nothing) {
        try (LoggedLines lines = new LoggedLines(SecurityConfiguration.class)) {
            start(nothing, new MockEnvironment().withProperty(VARIABLE, nothing));

            assertThat(lines.at(Level.WARN)).containsExactly("HOME_CONTROL_SECRET is set but empty, so the secrets are"
                    + " encrypted with secret.key, which lies next to them: a copy of the data directory opens them."
                    + " With a value, the next start encrypts them with that instead");
        }
    }

    @Test
    void noSecretAndASecretWithAValueAreNoWarning() {
        try (LoggedLines lines = new LoggedLines(SecurityConfiguration.class)) {
            start("", new MockEnvironment());
            start("sixteen-chars-16", new MockEnvironment().withProperty(VARIABLE, "sixteen-chars-16"));
            // home-control.security.secret, set directly, wins over an empty variable.
            start("sixteen-chars-16", new MockEnvironment().withProperty(VARIABLE, ""));

            assertThat(lines.all()).isEmpty();
        }
    }
}
