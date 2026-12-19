package dev.andre.homecontrol.sources.youtube;

import dev.andre.homecontrol.config.ConditionalOnModule;
import dev.andre.homecontrol.config.Module;
import dev.andre.homecontrol.content.RailCache;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.DeviceCommands;
import dev.andre.homecontrol.core.DeviceForgottenEvent;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.playback.RefStrategy;
import dev.andre.homecontrol.core.playback.RouteStrategy;
import dev.andre.homecontrol.core.playback.Rung;
import dev.andre.homecontrol.security.LoginService;
import dev.andre.homecontrol.storage.DataDirectory;
import dev.andre.homecontrol.storage.JsonFileSourceSettings;
import dev.andre.homecontrol.storage.SecretStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;

import java.time.Clock;

/** The YouTube module. {@code home-control.youtube.enabled=false} removes all of it. Later tasks add beans here. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnModule(Module.YOUTUBE)
@EnableConfigurationProperties(YouTubeProperties.class)
public class YouTubeConfiguration {

    @Bean
    public Clock youtubeClock() {
        return Clock.systemDefaultZone();
    }

    @Bean
    public YouTubeHttp youTubeHttp(YouTubeProperties properties) {
        return new YouTubeHttp(properties);
    }

    @Bean
    public GoogleOAuthClient googleOAuthClient(YouTubeHttp http, YouTubeProperties properties,
                                               @Qualifier("youtubeClock") Clock clock) {
        return new GoogleOAuthClient(http, properties.oauthBaseUrl(), clock);
    }

    @Bean
    public GoogleTokens googleTokens(GoogleOAuthClient oauth, SecretStore secrets, Clock clock) {
        return new GoogleTokens(oauth, secrets, clock);
    }

    @Bean(destroyMethod = "close")
    public YouTubeAuthorizationService youTubeAuthorizationService(GoogleOAuthClient oauth, SecretStore secrets,
                                                                    GoogleTokens tokens, JsonFileSourceSettings sourceSettings,
                                                                    Clock clock) {
        return new YouTubeAuthorizationService(oauth, secrets, tokens, sourceSettings, clock, true);
    }

    @Bean
    public QuotaLedger youTubeQuotaLedger(DataDirectory data, YouTubeProperties properties, Clock clock) {
        return new QuotaLedger(data.resolve(DataDirectory.YOUTUBE_QUOTA), clock, properties.dailyQuotaUnits(),
                properties.searchesPerDay());
    }

    @Bean
    public YouTubeApiClient youTubeApiClient(YouTubeHttp http, YouTubeProperties properties, GoogleTokens tokens,
                                             QuotaLedger ledger) {
        return new YouTubeApiClient(http, properties.apiBaseUrl(), tokens, ledger);
    }

    @Bean
    public KnownVideos knownVideos() {
        return new KnownVideos(1000);
    }

    @Bean
    public YouTubeSetupService youTubeSetupService(SecretStore secrets, LoginService login,
                                                   JsonFileSourceSettings sourceSettings, GoogleOAuthClient oauth,
                                                   GoogleTokens tokens, YouTubeAuthorizationService authorization,
                                                   ObjectProvider<YouTubeAccount> account, QuotaLedger ledger,
                                                   ObjectProvider<YouTubeContentSource> source,
                                                   ObjectProvider<YouTubePlaylists> playlists,
                                                   ObjectProvider<DeviceQueries> devices) {
        return new YouTubeSetupService(secrets, login, sourceSettings, oauth, tokens, authorization, account, ledger, source,
                playlists, devices);
    }

    @Bean
    public YouTubeAccount youTubeAccount(YouTubeApiClient api, YouTubeSetupService setup) {
        return new YouTubeAccount(api, setup);
    }

    @Bean
    public SubscriptionsFeed subscriptionsFeed(YouTubeApiClient api, YouTubeProperties properties, Clock clock) {
        return new SubscriptionsFeed(api, properties, clock);
    }

    @Bean
    public YouTubePlaylists youTubePlaylists(YouTubeApiClient api, YouTubeProperties properties, Clock clock) {
        return new YouTubePlaylists(api, properties, clock);
    }

    @Bean
    public YouTubeSearch youTubeSearch(YouTubeApiClient api, KnownVideos known, YouTubeProperties properties, Clock clock) {
        return new YouTubeSearch(api, known, properties, clock);
    }

    @Bean
    public YouTubeContentSource youTubeContentSource(YouTubeSetupService setup, SubscriptionsFeed feed, YouTubeApiClient api,
                                                     YouTubePlaylists playlists, YouTubeSearch search, QuotaLedger ledger,
                                                     KnownVideos known, YouTubeProperties properties, Clock clock) {
        return new YouTubeContentSource(setup, feed, api, playlists, search, ledger, known, properties, clock);
    }

    @Bean
    public YouTubeThumbnailController youTubeThumbnailController(YouTubeHttp http, YouTubeProperties properties) {
        return new YouTubeThumbnailController(http, properties);
    }

    @Bean
    public LoungeClient youTubeLoungeClient(YouTubeHttp http, YouTubeProperties properties) {
        return new LoungeClient(http, properties.loungeBaseUrl());
    }

    @Bean
    public ForgottenDevices youTubeForgottenDevices(YouTubeSetupService setup) {
        return new ForgottenDevices(setup);
    }

    /**
     * A forgotten device's YouTube Cast switch goes with it. This module is off, and hears nothing, while
     * {@code home-control.youtube.enabled} is false: a device forgotten then keeps its switch.
     */
    public static final class ForgottenDevices {

        private static final Logger log = LoggerFactory.getLogger(ForgottenDevices.class);

        private final YouTubeSetupService setup;

        ForgottenDevices(YouTubeSetupService setup) {
            this.setup = setup;
        }

        /** The device is gone by now, so a settings file that cannot be written fails nothing else of the forget. */
        @EventListener
        public void forgotten(DeviceForgottenEvent event) {
            try {
                setup.forgetDevice(event.deviceId());
            } catch (RuntimeException e) {
                log.warn("Could not switch YouTube Cast off for the forgotten device {}", event.deviceId(), e);
            }
        }
    }

    /** Needs no Google account: the Lounge switch per Cast device is all that decides. */
    @Bean
    public YouTubeLoungeResolver youTubeLoungeResolver(YouTubeSetupService setup) {
        return new YouTubeLoungeResolver(setup);
    }

    @Bean
    public YouTubeLoungeRouteExecutor youTubeLoungeRouteExecutor(DeviceCommands commands, LoungeClient lounge,
                                                                 YouTubeSetupService setup) {
        return new YouTubeLoungeRouteExecutor(commands, lounge, setup);
    }

    /** A video the Lounge resolver attached, on a Cast receiver. App links still come first. */
    @Bean
    public RouteStrategy youTubeLoungeStrategy() {
        return RefStrategy.of(Rung.CAST_APP, Capability.CAST_RECEIVER, YouTubeLoungeRef.class,
                (lounge, item) -> new YouTubeLoungeRoute(lounge.videoId()));
    }

    /**
     * After either grant, clear both cache layers, have the rail cache list and load the new account's rails at once,
     * and look up the newly authorized channel. The rails do not wait for that lookup: which ones YouTube offers
     * depends on the saved Watch Later and playlist choices, not on the channel, and a lookup that fails leaves them
     * listed all the same. When the lookup names the channel signed in before, the grant brings back its choices
     * afterwards, and the rail cache lists and loads the rails they add at once too, while the others keep loading.
     */
    @Bean
    public ApplicationRunner youTubeConnectHook(YouTubeAuthorizationService authorization, YouTubeAccount account,
                                                YouTubeContentSource source, RailCache rails) {
        return args -> {
            authorization.onConnected(() -> {
                source.forgetAccount();
                rails.accountChanged(YouTubeSettings.SOURCE_ID);
                account.refreshChannel();
            });
            authorization.onChoicesRestored(() -> rails.offeringChanged(YouTubeSettings.SOURCE_ID));
        };
    }

    /**
     * After a disconnect, the rail cache drops the account's rails and lists what YouTube offers now, which is none, at
     * once, so a connected Mac stops showing them without waiting for a dashboard read or the next tick.
     */
    @Bean
    public ApplicationRunner youTubeDisconnectHook(YouTubeSetupService setup, RailCache rails) {
        return args -> setup.onDisconnected(() -> rails.accountChanged(YouTubeSettings.SOURCE_ID));
    }
}
