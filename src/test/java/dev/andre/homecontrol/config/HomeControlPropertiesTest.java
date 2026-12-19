package dev.andre.homecontrol.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class HomeControlPropertiesTest {

    /** docs/user/configuration.md and compose.yaml name this variable. */
    @Test
    void theInterfaceSettingBindsFromItsEnvironmentVariable() throws IOException {
        assertThat(boundWithEnvironment(Map.of("HOME_CONTROL_DISCOVERY_INTERFACE", "eth0")).discovery())
                .isEqualTo(new HomeControlProperties.Discovery(true, "eth0"));
    }

    @Test
    void theInterfaceSettingIsTrimmed() throws IOException {
        assertThat(boundWithEnvironment(Map.of("HOME_CONTROL_DISCOVERY_INTERFACE", " 192.168.1.20 ")).discovery()
                .networkInterface()).isEqualTo("192.168.1.20");
    }

    @Test
    void withoutTheSettingTheHostChooses() throws IOException {
        assertThat(boundWithEnvironment(Map.of()).discovery()).isEqualTo(new HomeControlProperties.Discovery(true, ""));
    }

    @Test
    void withNoDiscoveryKeyAtAllTheDefaultsHold() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);

        assertThat(Binder.get(environment).bindOrCreate("home-control", HomeControlProperties.class).discovery())
                .isEqualTo(new HomeControlProperties.Discovery(true, ""));
    }

    /**
     * Binds as the application does: the production application.yaml below the process environment, which Spring
     * reads with its environment-variable name mapping only from the source named systemEnvironment. These variables
     * stand in for the real environment, and Java system properties are left out, so neither can change the result.
     */
    private static HomeControlProperties boundWithEnvironment(Map<String, Object> variables) throws IOException {
        StandardEnvironment environment = new StandardEnvironment();
        MutablePropertySources sources = environment.getPropertySources();
        String systemEnvironment = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        sources.replace(systemEnvironment, new SystemEnvironmentPropertySource(systemEnvironment, variables));
        new YamlPropertySourceLoader().load("application.yaml", new ClassPathResource("application.yaml"))
                .forEach(sources::addLast);
        return Binder.get(environment).bindOrCreate("home-control", HomeControlProperties.class);
    }
}
