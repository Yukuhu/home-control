package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.config.ConditionalOnModule;
import dev.andre.homecontrol.config.Module;
import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DeviceSecrets;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The Mac Media Center module; off unless {@code home-control.mac.enabled=true}. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnModule(Module.MAC)
@EnableConfigurationProperties(MacProperties.class)
public class MacConfiguration {

    @Bean
    public MacAdapter macAdapter(MacProperties properties, DeviceRegistry registry, DeviceSecrets secrets) {
        return new MacAdapter(properties, registry, secrets);
    }

    @Bean
    public MacPairing macPairing(MacProperties properties, DeviceQueries devices, DeviceEnrollment enrollment,
                                 DeviceSecrets secrets) {
        return new MacPairing(properties, devices, enrollment, secrets);
    }
}
