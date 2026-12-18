package dev.andre.homecontrol.sources.tmdb;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TmdbPropertiesTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(TmdbProperties.class)
    static class Config {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Config.class);

    @Test
    void theDefaultsAreValid() {
        runner.run(context -> assertThat(context).hasNotFailed()
                .getBean(TmdbProperties.class).extracting(TmdbProperties::railSize).isEqualTo(20));
    }

    @Test
    void aNonPositiveConnectTimeoutFailsAtStartup() {
        runner.withPropertyValues("home-control.tmdb.connect-timeout=0s")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("connectTimeout"));
    }

    @Test
    void aNonPositiveRequestTimeoutFailsAtStartup() {
        runner.withPropertyValues("home-control.tmdb.request-timeout=-1s")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("requestTimeout"));
    }

    @Test
    void aNonPositiveRailSizeFailsAtStartup() {
        runner.withPropertyValues("home-control.tmdb.rail-size=0")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("railSize"));
    }

    @Test
    void aNonPositiveTrendingCandidatesFailsAtStartup() {
        runner.withPropertyValues("home-control.tmdb.trending-candidates=0")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("trendingCandidates"));
    }

    @Test
    void aBareNumberMeansSeconds() {
        runner.withPropertyValues("home-control.tmdb.request-timeout=12")
                .run(context -> assertThat(context.getBean(TmdbProperties.class).requestTimeout())
                        .isEqualTo(Duration.ofSeconds(12)));
    }

    @Test
    void aBlankImageAddressIsNoneAndNoProviderIdsMeanTheDefaults() {
        TmdbProperties properties = new TmdbProperties(true, URI.create("https://api.themoviedb.org/3"), URI.create(""),
                Duration.ofSeconds(5), Duration.ofSeconds(10), 20, 40, Duration.ofHours(24), Duration.ofHours(24),
                Map.of(), false);

        assertThat(properties.imageBaseUrl()).isNull();
        assertThat(properties.providerIds()).isEqualTo(TmdbProperties.DEFAULT_PROVIDER_IDS);
    }

    @Test
    void withNeitherVariableTheProviderIdsAreTheDefaults() throws IOException {
        assertThat(boundWithEnvironment(Map.of()).providerIds()).isEqualTo(TmdbProperties.DEFAULT_PROVIDER_IDS);
    }

    /** docs/user/configuration.md names this variable. */
    @Test
    void theNetflixVariableReplacesNetflixsIdsAndKeepsPrimeVideos() throws IOException {
        TmdbProperties properties = boundWithEnvironment(Map.of("HOME_CONTROL_TMDB_PROVIDER_IDS_NETFLIX", "8,1796,42"));

        assertThat(properties.providerIds())
                .isEqualTo(Map.of("netflix", List.of(8, 1796, 42), "primevideo", List.of(9, 119, 2100)));
    }

    /** docs/user/configuration.md names this variable. */
    @Test
    void thePrimeVideoVariableReplacesPrimeVideosIdsAndKeepsNetflixs() throws IOException {
        TmdbProperties properties = boundWithEnvironment(Map.of("HOME_CONTROL_TMDB_PROVIDER_IDS_PRIMEVIDEO", "9"));

        assertThat(properties.providerIds()).isEqualTo(Map.of("netflix", List.of(8, 1796), "primevideo", List.of(9)));
    }

    /**
     * Binds as the application does: the production application.yaml below the process environment, which Spring
     * reads with its environment-variable name mapping only from the source named systemEnvironment. These variables
     * stand in for the real environment, and Java system properties are left out, so neither can change the result.
     */
    private static TmdbProperties boundWithEnvironment(Map<String, Object> variables) throws IOException {
        StandardEnvironment environment = new StandardEnvironment();
        MutablePropertySources sources = environment.getPropertySources();
        String systemEnvironment = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        sources.replace(systemEnvironment, new SystemEnvironmentPropertySource(systemEnvironment, variables));
        new YamlPropertySourceLoader().load("application.yaml", new ClassPathResource("application.yaml"))
                .forEach(sources::addLast);
        return Binder.get(environment).bindOrCreate("home-control.tmdb", TmdbProperties.class);
    }
}
