package dev.andre.homecontrol.content;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A locale, region or wait the rails could not use fails startup and names its setting, not the dashboard later. */
class ContentPropertiesTest {

    private static final ContentProperties.Rails RAILS =
            new ContentProperties.Rails(true, Duration.ofSeconds(15), Duration.ofMinutes(1), 4, Map.of());
    private static final ContentProperties.Search SEARCH = new ContentProperties.Search(Duration.ofSeconds(8));

    @Test
    void aLocaleAndATwoLetterRegionAreAcceptedInAnyLetterCase() {
        ContentProperties properties = new ContentProperties(RAILS, SEARCH, "en-US", "US");

        assertThat(properties.locale()).isEqualTo("en-US");
        assertThat(properties.region()).isEqualTo("US");
        assertThatCode(() -> new ContentProperties(RAILS, SEARCH, "en-us", "us")).doesNotThrowAnyException();
    }

    @Test
    void aLocaleTheRailsCannotUseNamesItsSetting() {
        for (String locale : new String[] {"en_US", "english"}) {
            assertThatThrownBy(() -> new ContentProperties(RAILS, SEARCH, locale, "DE"))
                    .as(locale).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("home-control.content.locale (HOME_CONTROL_LOCALE)")
                    .hasMessageContaining(locale);
        }
    }

    @Test
    void aRegionTheRailsCannotUseNamesItsSetting() {
        assertThatThrownBy(() -> new ContentProperties(RAILS, SEARCH, "de-DE", "usa"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("home-control.content.region (HOME_CONTROL_REGION)")
                .hasMessageContaining("\"usa\"");
    }

    /** Half a millisecond is no tick either: the scheduler counts in milliseconds. */
    @ParameterizedTest
    @CsvSource({"rails.tick, 0s", "rails.tick, -15s", "rails.tick, 500us", "rails.retry-after-failure, 0s",
            "rails.refresh-intervals.jellyfin, 0s", "rails.refresh-intervals.jellyfin, -1m", "search.timeout, 0s"})
    void aWaitOfNothingStopsTheStartNamingItsSetting(String setting, String value) {
        new ApplicationContextRunner().withUserConfiguration(Bound.class)
                .withPropertyValues("home-control.content." + setting + "=" + value)
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageStartingWith("home-control.content." + setting + " (")
                        .hasMessageContaining("must be more than zero"));
    }

    @Test
    void aShortWaitIsAccepted() {
        new ApplicationContextRunner().withUserConfiguration(Bound.class)
                .withPropertyValues("home-control.content.rails.tick=1ms",
                        "home-control.content.rails.refresh-intervals.jellyfin=30s")
                .run(context -> {
                    ContentProperties.Rails rails = context.getBean(ContentProperties.class).rails();
                    assertThat(rails.tick()).isEqualTo(Duration.ofMillis(1));
                    assertThat(rails.refreshIntervals()).containsExactly(Map.entry("jellyfin", Duration.ofSeconds(30)));
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ContentProperties.class)
    static class Bound {
    }
}
