package dev.andre.homecontrol.security;

import dev.andre.homecontrol.storage.DataDirectory;
import dev.andre.homecontrol.storage.SecretKeySource;
import dev.andre.homecontrol.storage.SecretStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.config.ConfigDataNotFoundException;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code HOME_CONTROL_SECRET} as a Compose secret, the way the security guide describes: a file of that name in
 * {@code /run/secrets}, and {@code SPRING_CONFIG_IMPORT=configtree:/run/secrets/} in the environment. Reads the
 * production application.yaml alone, whose placeholder has to find the value.
 */
class SecretFromAFileTest {

    private static final String SECRET = "Zm9ydHktZm91ciBjaGFyYWN0ZXJzIGZyb20gb3BlbnNzbA=";

    @TempDir
    Path root;

    private Path data;
    private Path runSecrets;

    @Configuration
    @EnableConfigurationProperties(SecurityProperties.class)
    @Import(SecurityConfiguration.class)
    static class SecretsOnly {

        @Bean
        DataDirectory dataDirectory(@Value("${home-control.data-dir}") Path path) {
            return new DataDirectory(path);
        }
    }

    @BeforeEach
    void directories() throws IOException {
        data = Files.createDirectory(root.resolve("data"));
        runSecrets = root.resolve("run-secrets");
    }

    /** With {@code variables} as the only environment variables. */
    private ConfigurableApplicationContext start(Map<String, String> variables) {
        Map<String, Object> all = new HashMap<>(variables);
        all.put("HOME_CONTROL_DATA_DIR", data.toString());
        all.put("SPRING_CONFIG_LOCATION", "classpath:/application.yaml");
        var environment = new StandardEnvironment();
        environment.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, all));
        return new SpringApplicationBuilder(SecretsOnly.class).web(WebApplicationType.NONE).environment(environment).run();
    }

    private Map<String, String> asTheGuideSays() {
        return Map.of("SPRING_CONFIG_IMPORT", "configtree:" + runSecrets + "/");
    }

    @Test
    void aSecretFileEncryptsTheSecretsAsTheVariableWould() throws IOException {
        Files.createDirectory(runSecrets);
        // openssl ends its output with a line break, which is not part of the value.
        Files.writeString(runSecrets.resolve("HOME_CONTROL_SECRET"), SECRET + "\n");

        try (var app = start(asTheGuideSays())) {
            app.getBean(SecretStore.class).putDeviceSecret("device.webos.0123456789abcdef.client-key", "k");
        }

        assertThat(Files.readString(data.resolve("secrets.json"))).contains("\"HOME_CONTROL_SECRET\"");
        assertThat(data.resolve("secret.key")).doesNotExist();
        SecretStore withTheVariable = new SecretStore(data.resolve("secrets.json"),
                new SecretKeySource(SECRET, data.resolve("secret.key"), new SecureRandom()), new SecureRandom());
        assertThat(withTheVariable.deviceSecretNames()).containsExactly("device.webos.0123456789abcdef.client-key");
    }

    /** What the guide's command leaves on a host without openssl. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void anEmptySecretFileIsAWarning(CapturedOutput output) throws IOException {
        Files.createDirectory(runSecrets);
        Files.createFile(runSecrets.resolve("HOME_CONTROL_SECRET"));

        start(asTheGuideSays()).close();

        // The start sets the logging up anew, so the line is read where a household reads it.
        assertThat(output.getOut().lines().filter(line -> line.contains(" WARN "))).singleElement().asString()
                .contains("HOME_CONTROL_SECRET is set but empty");
    }

    /** Starting without it would quietly encrypt with a secret.key next to the secrets. */
    @Test
    void aSecretThatWasNotMountedStopsTheStart() {
        Map<String, String> variables = asTheGuideSays();

        assertThatThrownBy(() -> start(variables)).isInstanceOf(ConfigDataNotFoundException.class)
                .hasMessageContaining(runSecrets.toString());
        assertThat(data).isEmptyDirectory();
    }
}
