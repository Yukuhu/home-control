package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.config.ConditionalOnModule;
import dev.andre.homecontrol.content.RailCache;
import dev.andre.homecontrol.config.Module;
import dev.andre.homecontrol.core.DeviceCommands;
import dev.andre.homecontrol.core.DeviceForgottenEvent;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.content.JellyfinAccess;
import dev.andre.homecontrol.core.playback.RouteStrategy;
import dev.andre.homecontrol.security.LoginService;
import dev.andre.homecontrol.storage.JsonFileSourceSettings;
import dev.andre.homecontrol.storage.SecretStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;

import java.time.Clock;

/** The Jellyfin module. {@code home-control.jellyfin.enabled=false} removes all of it. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnModule(Module.JELLYFIN)
@EnableConfigurationProperties(JellyfinProperties.class)
public class JellyfinConfiguration {

    @Bean
    public JellyfinClient jellyfinClient(JellyfinProperties properties) {
        return new JellyfinClient(properties);
    }

    @Bean
    public JellyfinSetupService jellyfinSetupService(JellyfinClient client, JsonFileSourceSettings sources,
                                                     SecretStore secrets, LoginService login) {
        return new JellyfinSetupService(client, sources, secrets, login);
    }

    /**
     * Another account or server has other rails: the cached ones are dropped as soon as it changes, and the ones
     * Jellyfin offers now are listed and loaded at once, so a device that shows the rows gets them without waiting for
     * the cache's next tick or a dashboard.
     */
    @Bean
    public ApplicationRunner jellyfinChangeHook(JellyfinSetupService setup, RailCache rails) {
        return args -> setup.onChanged(() -> rails.accountChanged(JellyfinSettings.SOURCE_ID));
    }

    @Bean
    public ForgottenDevices jellyfinForgottenDevices(JellyfinSetupService setup) {
        return new ForgottenDevices(setup);
    }

    /**
     * A forgotten device's link and player choice go with it. This module is off, and hears nothing, while
     * {@code home-control.jellyfin.enabled} is false: a device forgotten then keeps both.
     */
    public static final class ForgottenDevices {

        private static final Logger log = LoggerFactory.getLogger(ForgottenDevices.class);

        private final JellyfinSetupService setup;

        ForgottenDevices(JellyfinSetupService setup) {
            this.setup = setup;
        }

        /** The device is gone by now, so a settings file that cannot be written fails nothing else of the forget. */
        @EventListener
        public void forgotten(DeviceForgottenEvent event) {
            try {
                setup.forgetDevice(event.deviceId());
            } catch (RuntimeException e) {
                log.warn("Could not remove the Jellyfin link and player choice of the forgotten device {}",
                        event.deviceId(), e);
            }
        }
    }

    @Bean
    public JellyfinAccess jellyfinAccess(JellyfinSetupService setup, JellyfinClient client) {
        return new JellyfinDeviceAccess(setup, client);
    }

    @Bean
    public JellyfinContentSource jellyfinContentSource(JellyfinClient client, JellyfinSetupService setup,
                                                        JellyfinProperties properties) {
        return new JellyfinContentSource(client, setup, properties, Clock.systemUTC());
    }

    @Bean
    public JellyfinSessions jellyfinSessions(JellyfinClient client, JellyfinSetupService setup) {
        return new JellyfinSessions(client, setup);
    }

    @Bean
    public JellyfinStreams jellyfinStreams(JellyfinClient client) {
        return new JellyfinStreams(client);
    }

    @Bean
    public JellyfinPlayableResolver jellyfinPlayableResolver(JellyfinSetupService setup, JellyfinSessions sessions,
                                                              JellyfinClient client, JellyfinStreams streams) {
        return new JellyfinPlayableResolver(setup, sessions, client, streams);
    }

    @Bean
    public JellyfinVlcExecutor jellyfinVlcExecutor(JellyfinSetupService setup, JellyfinClient client,
                                                   DeviceQueries devices, DeviceCommands commands,
                                                   JellyfinProperties properties) {
        return new JellyfinVlcExecutor(setup, client, devices, commands, properties.startupTimeout());
    }

    @Bean
    public JellyfinRouteExecutor jellyfinRouteExecutor(JellyfinSessions sessions, DeviceQueries devices,
                                                       DeviceCommands commands, JellyfinProperties properties) {
        return new JellyfinRouteExecutor(sessions, devices, commands, properties.startupTimeout());
    }

    @Bean
    public RouteStrategy jellyfinSessionStrategy() {
        return new JellyfinSessionStrategy();
    }
}
