package dev.andre.homecontrol.config;

import dev.andre.homecontrol.adapters.sonos.SonosProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.InvalidConfigurationPropertyValueException;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OnModuleConditionTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(Guarded.class);

    @Configuration(proxyBeanMethods = false)
    static class Guarded {

        @Bean
        @ConditionalOnModule(Module.JELLYFIN)
        String jellyfinBean() {
            return "jellyfin";
        }

        @Bean
        @ConditionalOnModule(Module.BLUETOOTH)
        String bluetoothBean() {
            return "bluetooth";
        }

        @Bean
        @ConditionalOnModule(Module.THESPORTSDB)
        String theSportsDbBean() {
            return "thesportsdb";
        }
    }

    @Test
    void aModuleIsOnByDefault() {
        runner.run(context -> assertThat(context).hasBean("jellyfinBean").hasBean("theSportsDbBean"));
    }

    @Test
    void aModuleCanBeSwitchedOff() {
        runner.withPropertyValues("home-control.jellyfin.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean("jellyfinBean"));
    }

    @Test
    void bluetoothIsOffUnlessSwitchedOn() {
        runner.run(context -> assertThat(context).doesNotHaveBean("bluetoothBean"));
        runner.withPropertyValues("home-control.bluetooth.enabled=true")
                .run(context -> assertThat(context).hasBean("bluetoothBean"));
    }

    @Test
    void aModuleIsOffWhenItsParentIs() {
        runner.withPropertyValues("home-control.sports.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean("theSportsDbBean"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "TRUE", "on", "yes", "Yes", "1", " true "})
    void aWordSpringReadsAsTrueSwitchesAModuleOn(String word) {
        runner.withPropertyValues("home-control.bluetooth.enabled=" + word)
                .run(context -> assertThat(context).hasBean("bluetoothBean"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "FALSE", "off", "no", "No", "0"})
    void aWordSpringReadsAsFalseSwitchesAModuleOff(String word) {
        runner.withPropertyValues("home-control.jellyfin.enabled=" + word)
                .run(context -> assertThat(context).doesNotHaveBean("jellyfinBean"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"maybe", "enabled", "\"true\"", "2", "", " "})
    void aSwitchThatMeansNeitherStopsTheStartNamingItsSettingAndValue(String value) {
        // Not withPropertyValues, which drops the spaces.
        runner.withInitializer(context -> context.getEnvironment().getPropertySources()
                .addFirst(new MapPropertySource("switch", Map.of("home-control.bluetooth.enabled", value))))
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOfSatisfying(InvalidConfigurationPropertyValueException.class, invalid -> {
                            assertThat(invalid.getName()).isEqualTo("home-control.bluetooth.enabled");
                            assertThat(invalid.getValue()).isEqualTo(value);
                            assertThat(invalid.getReason()).endsWith("to keep the module off, its default");
                        }));
    }

    /** The condition and the module's own properties record read every word alike, so the two never disagree. */
    @ParameterizedTest
    @ValueSource(strings = {"true", "On", "YES", "1", "false", "off", "no", "0", " yes ", "maybe", "", " "})
    void theConditionReadsAWordAsTheModulesPropertiesBindIt(String word) {
        Optional<Boolean> condition = read(() -> OnModuleCondition.isOn(sonos(word), Module.SONOS));

        assertThat(condition).isEqualTo(read(() ->
                new Binder(new MapConfigurationPropertySource(Map.of("home-control.sonos.enabled", word)))
                        .bind("home-control.sonos", SonosProperties.class).get().enabled()));
    }

    /** What {@code word} was read as, or empty when it was refused. */
    private static Optional<Boolean> read(BooleanSupplier word) {
        try {
            return Optional.of(word.getAsBoolean());
        } catch (BindException | InvalidConfigurationPropertyValueException _) {
            return Optional.empty();
        }
    }

    @Test
    void codeOutsideTheConditionReadsAModuleTheSameWay() {
        assertThat(OnModuleCondition.isOn(new MockEnvironment(), Module.SONOS)).isTrue();
        assertThat(OnModuleCondition.isOn(new MockEnvironment(), Module.BLUETOOTH)).isFalse();
        for (String on : new String[] {"TRUE", "yes", "on", "1"}) {
            assertThat(OnModuleCondition.isOn(sonos(on), Module.SONOS)).as(on).isTrue();
        }
        for (String off : new String[] {"false", "no", "off", "0"}) {
            assertThat(OnModuleCondition.isOn(sonos(off), Module.SONOS)).as(off).isFalse();
        }
        assertThatThrownBy(() -> OnModuleCondition.isOn(sonos("enabled"), Module.SONOS))
                .hasMessageContaining("home-control.sonos.enabled");
        assertThat(OnModuleCondition.isOn(new MockEnvironment().withProperty("home-control.sports.enabled", "false"),
                Module.THESPORTSDB)).isFalse();
    }

    @Test
    void everyModuleNamesItsProperty() {
        assertThat(Module.THESPORTSDB.property()).isEqualTo("home-control.sports.thesportsdb.enabled");
        assertThat(Module.ANDROIDTV.property()).isEqualTo("home-control.androidtv.enabled");
        assertThat(Module.THESPORTSDB.parent()).contains(Module.SPORTS);
    }

    private static MockEnvironment sonos(String value) {
        return new MockEnvironment().withProperty("home-control.sonos.enabled", value);
    }
}
