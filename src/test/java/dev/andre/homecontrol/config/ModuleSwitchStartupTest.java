package dev.andre.homecontrol.config;

import dev.andre.homecontrol.HomeControlApplication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.source.InvalidConfigurationPropertyValueException;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The whole application with a module switch in its environment, as a Compose file sets it. */
@ExtendWith(OutputCaptureExtension.class)
class ModuleSwitchStartupTest {

    /** The application with {@code variables} as environment variables that win over the shell's own. */
    private static SpringApplicationBuilder applicationWith(Map<String, Object> variables) {
        var environment = new SystemEnvironmentPropertySource("test-systemEnvironment", variables);
        return new SpringApplicationBuilder(HomeControlApplication.class)
                .initializers(context -> context.getEnvironment().getPropertySources().addFirst(environment));
    }

    private static String[] arguments(Path dataDir) {
        return new String[] {"--server.port=0", "--home-control.data-dir=" + dataDir};
    }

    @Test
    void theStartLogSaysOnceWhichModulesAreOnAndWhy(@TempDir Path dataDir, CapturedOutput output) {
        try (ConfigurableApplicationContext app = applicationWith(Map.of("HOME_CONTROL_JELLYFIN_ENABLED", "no",
                "HOME_CONTROL_SPORTS_ENABLED", "0", "HOME_CONTROL_YOUTUBE_ENABLED", "Yes")).run(arguments(dataDir))) {
            assertThat(app.isRunning()).isTrue();
        }

        assertThat(output.getOut().lines().filter(line -> line.contains("Modules: "))).singleElement().asString()
                .contains(" INFO ")
                .contains("Modules: androidtv on (default), ")
                .contains(", bluetooth off (default), mac off (default), ")
                .contains(", jellyfin off (home-control.jellyfin.enabled=no), youtube on (default), ")
                .contains(", sports off (home-control.sports.enabled=0), sports.thesportsdb off (sports is off), ");
    }

    @Test
    void aSwitchThatMeansNeitherStopsTheStartWithAMessageInsteadOfAStackTrace(@TempDir Path dataDir,
                                                                             CapturedOutput output) {
        SpringApplicationBuilder application = applicationWith(Map.of("HOME_CONTROL_BLUETOOTH_ENABLED", "maybe"));
        String[] arguments = arguments(dataDir);

        assertThatThrownBy(() -> application.run(arguments))
                .hasRootCauseInstanceOf(InvalidConfigurationPropertyValueException.class);

        assertThat(output.getAll()).contains("APPLICATION FAILED TO START")
                .contains("home-control.bluetooth.enabled")
                .contains("'maybe'")
                .contains("true, on, yes or 1 switches the module on")
                .doesNotContain("\tat ");
    }
}
