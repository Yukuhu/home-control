package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.config.ConditionalOnModule;
import dev.andre.homecontrol.config.Module;
import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DeviceSecrets;
import dev.andre.homecontrol.core.content.HomeFeed;
import dev.andre.homecontrol.core.content.JellyfinAccess;
import dev.andre.homecontrol.core.playback.DevicePlayback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The Mac Media Center module; off unless {@code home-control.mac.enabled=true}. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnModule(Module.MAC)
@EnableConfigurationProperties(MacProperties.class)
public class MacConfiguration {

    /**
     * The rows and playback (ADR 0010) and Jellyfin (ADR 0011) reach the Mac only through the core ports, when the
     * application has them.
     */
    @Bean
    public MacAdapter macAdapter(MacProperties properties, DeviceRegistry registry, DeviceSecrets secrets,
                                 ObjectProvider<HomeFeed> feed, ObjectProvider<DevicePlayback> playback,
                                 ObjectProvider<JellyfinAccess> jellyfin) {
        return new MacAdapter(properties, registry, secrets,
                new MacContent(feed::getIfAvailable, playback::getIfAvailable, jellyfin::getIfAvailable));
    }

    @Bean
    public MacPairing macPairing(MacProperties properties, DeviceQueries devices, DeviceEnrollment enrollment,
                                 DeviceSecrets secrets) {
        return new MacPairing(properties, devices, enrollment, secrets);
    }
}
