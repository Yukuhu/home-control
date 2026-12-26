package dev.andre.homecontrol.sources.tmdb;

import dev.andre.homecontrol.config.ConditionalOnModule;
import dev.andre.homecontrol.config.Module;
import dev.andre.homecontrol.content.RailCache;
import dev.andre.homecontrol.content.SourcePreferencesService;
import dev.andre.homecontrol.core.content.PinnedLinks;
import dev.andre.homecontrol.security.LoginService;
import dev.andre.homecontrol.storage.JsonFileSourceSettings;
import dev.andre.homecontrol.storage.SecretStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/** The TMDB module. {@code home-control.tmdb.enabled=false} removes all of it. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnModule(Module.TMDB)
@EnableConfigurationProperties(TmdbProperties.class)
public class TmdbConfiguration {

    @Bean
    public TmdbClient tmdbClient(TmdbProperties properties) {
        return new TmdbClient(properties);
    }

    @Bean
    public TmdbSetupService tmdbSetupService(TmdbClient client, JsonFileSourceSettings sources,
                                             SecretStore secrets, LoginService login) {
        return new TmdbSetupService(client, sources, secrets, login, Clock.systemUTC());
    }

    /**
     * A row that failed under the old key can wait hours for its next try, so a new one has it loaded at once; after a
     * disconnect it goes at once.
     */
    @Bean
    public ApplicationRunner tmdbChangeHook(TmdbSetupService setup, RailCache rails) {
        return args -> setup.onChanged(() -> rails.accountChanged(TmdbSettings.SOURCE_ID));
    }

    @Bean
    public TmdbImages tmdbImages(TmdbClient client, TmdbProperties properties) {
        return new TmdbImages(client, properties, Clock.systemUTC());
    }

    @Bean
    public TmdbWatchProviders tmdbWatchProviders(TmdbClient client, TmdbProperties properties) {
        return new TmdbWatchProviders(client, properties, Clock.systemUTC());
    }

    @Bean
    public ProviderMatcher providerMatcher(TmdbProperties properties) {
        return new ProviderMatcher(properties.providerIds());
    }

    @Bean
    public TmdbPreferencesListener tmdbPreferencesListener(ApplicationEventPublisher events) {
        return new TmdbPreferencesListener(events);
    }

    @Bean
    public TmdbContentSource tmdbContentSource(TmdbSetupService setup, TmdbClient client, TmdbImages images,
                                               TmdbWatchProviders providers, TmdbProperties properties,
                                               SourcePreferencesService preferencesService, ProviderMatcher matcher,
                                               ObjectProvider<PinnedLinks> pinnedLinks) {
        return new TmdbContentSource(setup, client, images, providers, properties, preferencesService::current,
                matcher, pinnedLinks);
    }
}
