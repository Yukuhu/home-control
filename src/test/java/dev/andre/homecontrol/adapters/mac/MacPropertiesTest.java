package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.adapters.mac.protocol.MacOptions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MacPropertiesTest {

    private static MacProperties bound(Map<String, String> settings) {
        return new Binder(new MapConfigurationPropertySource(settings))
                .bindOrCreate("home-control.mac", MacProperties.class);
    }

    /** Nothing set: every {@code @DefaultValue} applies, and the module is off. */
    @Test
    void nothingSetBindsTheDefaults() {
        assertThat(bound(Map.of())).isEqualTo(new MacProperties(false, 47800, Duration.ofSeconds(3),
                Duration.ofSeconds(5), Duration.ofSeconds(60), Duration.ofSeconds(1), Duration.ofSeconds(5),
                Duration.ofSeconds(15)));
    }

    @Test
    void defaultsMatchTheProtocol() {
        assertThat(bound(Map.of()).options())
                .isEqualTo(new MacOptions(47800, Duration.ofSeconds(3), Duration.ofSeconds(5)));
    }

    /** A wait without a unit is in seconds; what is not set keeps its default. */
    @Test
    void aWaitWithoutAUnitIsInSeconds() {
        MacProperties properties = bound(Map.of("home-control.mac.pairing-timeout", "90",
                "home-control.mac.liveness-interval", "500ms"));

        assertThat(properties.pairingTimeout()).isEqualTo(Duration.ofSeconds(90));
        assertThat(properties.livenessInterval()).isEqualTo(Duration.ofMillis(500));
        assertThat(properties.requestTimeout()).isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void aMaxDelayBelowTheInitialDelayIsRefused() {
        Duration connectTimeout = Duration.ofSeconds(3);
        Duration requestTimeout = Duration.ofSeconds(5);
        Duration pairingTimeout = Duration.ofSeconds(60);
        Duration initialDelay = Duration.ofSeconds(2);
        Duration maxDelay = Duration.ofSeconds(1);
        Duration livenessInterval = Duration.ofSeconds(15);

        assertThatThrownBy(() -> new MacProperties(false, 47800, connectTimeout, requestTimeout, pairingTimeout,
                initialDelay, maxDelay, livenessInterval))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("reconnect-max-delay");
    }
}
