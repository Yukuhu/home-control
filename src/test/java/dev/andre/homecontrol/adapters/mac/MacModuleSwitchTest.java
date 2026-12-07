package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DeviceSecrets;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** The module is off unless {@code home-control.mac.enabled=true}: no adapter, no pairing, no properties. */
class MacModuleSwitchTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(DeviceRegistry.class, () -> mock(DeviceRegistry.class))
            .withBean(DeviceSecrets.class, () -> mock(DeviceSecrets.class))
            .withBean(DeviceQueries.class, () -> mock(DeviceQueries.class))
            .withBean(DeviceEnrollment.class, () -> mock(DeviceEnrollment.class))
            .withUserConfiguration(MacConfiguration.class);

    @Test
    void isOffByDefault() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBeansOfType(MacAdapter.class)).isEmpty();
            assertThat(context.getBeansOfType(MacPairing.class)).isEmpty();
            assertThat(context.getBeansOfType(MacProperties.class)).isEmpty();
        });
    }

    @Test
    void canBeSwitchedOn() {
        runner.withPropertyValues("home-control.mac.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(MacAdapter.class)
                        .hasSingleBean(MacPairing.class)
                        .hasSingleBean(MacProperties.class));
    }
}
