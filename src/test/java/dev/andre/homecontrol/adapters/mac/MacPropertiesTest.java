package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.adapters.mac.protocol.MacOptions;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MacPropertiesTest {

    @Test
    void defaultsMatchTheProtocol() {
        MacProperties properties = new MacProperties(false, 47800, Duration.ofSeconds(3), Duration.ofSeconds(5),
                Duration.ofSeconds(60), Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(15));

        assertThat(properties.options())
                .isEqualTo(new MacOptions(47800, Duration.ofSeconds(3), Duration.ofSeconds(5)));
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
