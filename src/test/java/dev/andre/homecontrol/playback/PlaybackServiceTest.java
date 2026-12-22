package dev.andre.homecontrol.playback;

import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.ActionFailedException;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceCommands;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceNotFoundException;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.playback.AppLinks;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.core.playback.DelegatedRoute;
import dev.andre.homecontrol.core.playback.PlayableRef;
import dev.andre.homecontrol.core.playback.PlayableResolver;
import dev.andre.homecontrol.core.playback.PlaybackPlanner;
import dev.andre.homecontrol.core.playback.Route;
import dev.andre.homecontrol.core.playback.RouteExecutor;
import dev.andre.homecontrol.core.playback.RouteStrategies;
import dev.andre.homecontrol.core.playback.UnroutableException;
import dev.andre.homecontrol.sources.jellyfin.JellyfinPlayable;
import dev.andre.homecontrol.sources.jellyfin.JellyfinRoute;
import dev.andre.homecontrol.sources.workflows.WorkflowCastRef;
import dev.andre.homecontrol.sources.workflows.WorkflowCastRoute;
import dev.andre.homecontrol.sources.workflows.WorkflowConfiguration;
import dev.andre.homecontrol.sources.youtube.YouTubeConfiguration;
import dev.andre.homecontrol.sources.youtube.YouTubeLoungeRef;
import dev.andre.homecontrol.sources.youtube.YouTubeLoungeRoute;
import dev.andre.homecontrol.testsupport.Planners;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class PlaybackServiceTest {

    private final DeviceQueries devices = mock(DeviceQueries.class);
    private final DeviceCommands commands = mock(DeviceCommands.class);
    private final PlaybackService defaultService = new PlaybackService(devices, commands,
            new PlaybackPlanner(List.of(RouteStrategies.appLink())));
    private final Device shield = new Device("shield", "Shield", DeviceKind.ANDROID_TV, "10.0.0.5",
            Map.of("androidtv", Map.of()), Instant.now());
    private final RouteExecutor executor = mock(RouteExecutor.class);

    private static final JellyfinPlayable.Item WANTED = new JellyfinPlayable.Item("srv", "item-1", 600L);
    private static final ContentItem JELLYFIN_ITEM = new ContentItem("item-1", "jellyfin", ContentKind.EPISODE,
            "Northern Lights", null, null, List.of(WANTED));

    private static PlayableResolver resolverReturning(PlayableResolver.Resolution resolution) {
        return new PlayableResolver() {
            @Override
            public boolean resolves(PlayableRef ref) {
                return ref instanceof JellyfinPlayable.Item;
            }

            @Override
            public Resolution resolve(PlayableRef ref, ContentItem item, Device device, Set<Capability> capabilities) {
                return resolution;
            }
        };
    }

    @Test
    void workflowPlansWithoutExecutingAndPlayDelegatesExactlyOnce() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(Set.of(Capability.CAST_RECEIVER));
        var route = new WorkflowCastRoute("w-0123456789ab", 1, "single");
        var item = new ContentItem("w-0123456789ab", "workflows", ContentKind.VIDEO, "News", null, null,
                List.of(new WorkflowCastRef("w-0123456789ab", 1, "single")));
        given(executor.keys()).willReturn(Set.of("workflow-cast"));
        var workflows = new PlaybackService(devices, commands,
                new PlaybackPlanner(List.of(new WorkflowConfiguration().workflowCastStrategy())),
                List.of(), List.of(executor));
        assertThat(workflows.plan(item, "shield")).isEqualTo(route);
        assertThat(workflows.preview(item, "shield").routes()).containsExactly(route);
        verify(executor, never()).execute(any(), any());
        assertThat(workflows.play(item, "shield")).isEqualTo(route);
        verify(executor).execute(route, shield);
        verify(commands, never()).execute(any(), any());
    }

    @Test
    void executesARenderRoute() {
        Device speaker = new Device("upnp-10-0-0-30", "Kitchen Speaker", DeviceKind.UPNP, "10.0.0.30",
                Map.of("upnp", Map.of()), Instant.now());
        given(devices.device("upnp-10-0-0-30")).willReturn(Optional.of(speaker));
        given(devices.capabilities("upnp-10-0-0-30")).willReturn(EnumSet.of(Capability.MEDIA_RENDERER, Capability.VOLUME));
        PlaybackService renderers = new PlaybackService(devices, commands, new PlaybackPlanner(List.of(RouteStrategies.appLink(),
                RouteStrategies.castLoad(), RouteStrategies.castStream(), RouteStrategies.renderer())));

        Route route = renderers.play(AppLinks.fromUrl("http://nas.local/music/song.flac"), "upnp-10-0-0-30");

        assertThat(route).isInstanceOf(Route.Render.class);
        verify(commands).execute("upnp-10-0-0-30",
                new Action.PlayMedia(URI.create("http://nas.local/music/song.flac"), "audio/flac", "song.flac", null));
    }

    @Test
    void executesALocalPlaybackRoute() {
        Device speaker = new Device("bluetooth-aa-bb-cc-dd-ee-ff", "JBL Flip 5", DeviceKind.BLUETOOTH, "AA:BB:CC:DD:EE:FF",
                Map.of("bluetooth", Map.of()), Instant.now());
        given(devices.device("bluetooth-aa-bb-cc-dd-ee-ff")).willReturn(Optional.of(speaker));
        given(devices.capabilities("bluetooth-aa-bb-cc-dd-ee-ff")).willReturn(EnumSet.of(Capability.LOCAL_AUDIO_SINK, Capability.VOLUME));
        PlaybackService local = new PlaybackService(devices, commands, new PlaybackPlanner(List.of(RouteStrategies.appLink(),
                RouteStrategies.castStream(), RouteStrategies.renderer(), RouteStrategies.localSink())));

        Route route = local.play(AppLinks.fromUrl("http://nas.local/music/song.mp3"), "bluetooth-aa-bb-cc-dd-ee-ff");

        assertThat(route).isInstanceOf(Route.PlayLocally.class);
        verify(commands).execute("bluetooth-aa-bb-cc-dd-ee-ff",
                new Action.PlayMedia(URI.create("http://nas.local/music/song.mp3"), "audio/mpeg", "song.mp3", null));
    }

    @Test
    void aResolvedSessionRunsThroughItsExecutorNotTheDevice() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.APP_LINK));
        given(executor.keys()).willReturn(Set.of("jellyfin-session"));
        PlaybackService service = new PlaybackService(devices, commands, Planners.production(),
                List.of(resolverReturning(new PlayableResolver.Resolution(
                        List.of(new JellyfinPlayable.Session("s1", "item-1", 600L, "Android TV")),
                        Set.of(Capability.JELLYFIN_CLIENT), List.of()))),
                List.of(executor));

        Route route = service.play(JELLYFIN_ITEM, "shield");

        assertThat(route).isEqualTo(new JellyfinRoute.Session("s1", "item-1", 600L, "Android TV"));
        verify(executor).execute((DelegatedRoute) route, shield);
        verify(commands, never()).execute(any(), any());
    }

    /** An item may stand for another, as a series stands for its next episode: that one's title goes to the device. */
    @Test
    void whatPlaysInTheItemsPlaceIsNamedAndSentToTheDevice() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.MEDIA_RENDERER));
        URI stream = URI.create("http://nas/x.mp4");
        ContentItem series = new ContentItem("series-1", "jellyfin", ContentKind.VIDEO, "Northern Lights", "TV series",
                null, List.of(WANTED));
        ContentItem episode = new ContentItem("item-1", "jellyfin", ContentKind.EPISODE, "Northern Lights",
                "S2:E5 · The Long Night", null, List.of(WANTED));

        assertThat(playing(stream, episode).preview(series, "shield").plays()).isEqualTo("S2:E5 · The Long Night");
        assertThat(playing(stream, episode).play(series, "shield"))
                .isEqualTo(new Route.Render(stream, "video/mp4", "Northern Lights", "S2:E5 · The Long Night"));
        assertThat(playing(stream, null).preview(series, "shield").plays()).as("the item itself").isNull();
        assertThat(playing(stream, JELLYFIN_ITEM).preview(series, "shield").plays())
                .as("an episode without a number or a name").isEqualTo("Northern Lights");
        ContentItem film = new ContentItem("film-1", "jellyfin", ContentKind.MOVIE, "Sintel", "2010", null, List.of(WANTED));
        assertThat(playing(stream, film).preview(series, "shield").plays()).isEqualTo("Sintel");
    }

    private PlaybackService playing(URI stream, ContentItem plays) {
        return new PlaybackService(devices, commands, Planners.production(),
                List.of(resolverReturning(new PlayableResolver.Resolution(
                        List.of(new PlayableRef.StreamUrl(stream, "video/mp4")), Set.of(), List.of(), plays))),
                List.of());
    }

    @Test
    void resolverNotesExplainWhyNothingRoutes() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.APP_LINK));
        PlaybackService service = new PlaybackService(devices, commands, Planners.production(),
                List.of(resolverReturning(new PlayableResolver.Resolution(List.of(), Set.of(),
                        List.of("no Jellyfin app is open on Shield")))),
                List.of());

        assertThatThrownBy(() -> service.play(JELLYFIN_ITEM, "shield"))
                .isInstanceOf(UnroutableException.class)
                .hasMessage("Shield: no Jellyfin app is open on Shield");
    }

    @Test
    void notesPrefixThePlannersOwnReasons() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.APP_LINK));
        PlaybackService service = new PlaybackService(devices, commands, Planners.production(),
                List.of(resolverReturning(new PlayableResolver.Resolution(
                        List.of(new PlayableRef.StreamUrl(URI.create("http://nas/x.mp4?ApiKey=k"), "video/mp4")),
                        Set.of(), List.of("no Jellyfin app is open on Shield")))),
                List.of());

        assertThat(service.plan(JELLYFIN_ITEM, "shield")).isEqualTo(new Route.Unroutable(
                "no Jellyfin app is open on Shield; this device cannot play a direct stream"));
        verify(commands, never()).execute(any(), any());
    }

    @Test
    void plansAndExecutesTheRoute() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.APP_LINK));
        URI uri = URI.create("https://www.youtube.com/watch?v=abc");

        Route route = defaultService.play(AppLinks.fromUrl(uri.toString()), "shield");

        assertThat(route).isEqualTo(new Route.OpenAppLink(uri, "youtube"));
        verify(commands).execute("shield", new Action.OpenAppLink(uri));
    }

    @Test
    void namesTheDeviceWhenNothingRoutes() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.noneOf(Capability.class));

        var link = AppLinks.fromUrl("https://example.org/a");
        assertThatThrownBy(() -> defaultService.play(link, "shield"))
                .isInstanceOf(UnroutableException.class)
                .hasMessageContaining("Shield")
                .hasMessageContaining("cannot open app links");
        verify(commands, never()).execute(any(), any());
    }

    @Test
    void anUnknownDeviceIsNotFound() {
        given(devices.device("ghost")).willReturn(Optional.empty());

        var link = AppLinks.fromUrl("https://example.org/a");
        assertThatThrownBy(() -> defaultService.play(link, "ghost"))
                .isInstanceOf(DeviceNotFoundException.class);
    }

    @Test
    void executesACastRoute() {
        PlaybackService castService = new PlaybackService(devices, commands,
                new PlaybackPlanner(List.of(RouteStrategies.appLink(), RouteStrategies.castLoad(), RouteStrategies.castStream())));
        Device castDevice = new Device("kitchen", "Kitchen", DeviceKind.CAST, "10.0.0.9", Map.of("cast", Map.of()), Instant.now());
        given(devices.device("kitchen")).willReturn(Optional.of(castDevice));
        given(devices.capabilities("kitchen")).willReturn(EnumSet.of(Capability.CAST_RECEIVER, Capability.VOLUME));

        Route route = castService.play(AppLinks.fromUrl("http://nas.local/films/bunny.mp4"), "kitchen");

        assertThat(route).isInstanceOfSatisfying(Route.Cast.class, cast -> {
            assertThat(cast.receiverAppId()).isEqualTo("CC1AD845");
            verify(commands).execute("kitchen", cast.action());
        });
    }

    @Test
    void previewResolvesOnceAndListsRoutesWithoutExecuting() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.APP_LINK, Capability.CAST_RECEIVER));
        PlaybackService service = new PlaybackService(devices, commands,
                new PlaybackPlanner(List.of(RouteStrategies.appLink(), RouteStrategies.castStream())));
        URI uri = URI.create("https://www.youtube.com/watch?v=abc");
        ContentItem item = new ContentItem("x", "test", ContentKind.VIDEO, "Title", null, null,
                List.of(new PlayableRef.AppLink(uri, "youtube"),
                        new PlayableRef.StreamUrl(URI.create("http://nas/x.mp4"), "video/mp4")));

        PlaybackPreview preview = service.preview(item, "shield");

        assertThat(preview.routes()).extracting(Route::key).containsExactly("app-link", "cast:CC1AD845");
        assertThat(preview.reason()).isNull();
        verify(commands, never()).execute(any(), any());
    }

    @Test
    void previewAndAttemptKeepTheResolversNotes() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.APP_LINK));
        PlaybackService service = new PlaybackService(devices, commands, Planners.production(),
                List.of(resolverReturning(new PlayableResolver.Resolution(
                        List.of(new PlayableRef.StreamUrl(URI.create("http://nas/x.mp4?ApiKey=k"), "video/mp4")),
                        Set.of(), List.of("no Jellyfin app is open on Shield")))),
                List.of());
        String reason = "no Jellyfin app is open on Shield; this device cannot play a direct stream";

        assertThat(service.preview(JELLYFIN_ITEM, "shield").reason()).isEqualTo(reason);
        assertThat(service.attempt(JELLYFIN_ITEM, "shield", Set.of()))
                .isEqualTo(new PlayAttempt.Unroutable(shield, reason));
        verify(commands, never()).execute(any(), any());
    }

    @Test
    void previewExplainsWhenNothingRoutes() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.noneOf(Capability.class));
        PlaybackService service = new PlaybackService(devices, commands, new PlaybackPlanner(List.of(RouteStrategies.appLink())));
        ContentItem item = new ContentItem("x", "test", ContentKind.VIDEO, "Title", null, null,
                List.of(new PlayableRef.AppLink(URI.create("https://x"), "web")));

        PlaybackPreview preview = service.preview(item, "shield");

        assertThat(preview.routes()).isEmpty();
        assertThat(preview.reason()).contains("cannot open app links");
    }

    @Test
    void attemptPlaysTheFirstRouteAndReportsTheRest() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.APP_LINK, Capability.CAST_RECEIVER));
        PlaybackService service = new PlaybackService(devices, commands,
                new PlaybackPlanner(List.of(RouteStrategies.appLink(), RouteStrategies.castStream())));
        URI uri = URI.create("https://www.youtube.com/watch?v=abc");
        ContentItem item = new ContentItem("x", "test", ContentKind.VIDEO, "Title", null, null,
                List.of(new PlayableRef.AppLink(uri, "youtube"),
                        new PlayableRef.StreamUrl(URI.create("http://nas/x.mp4"), "video/mp4")));

        PlayAttempt attempt = service.attempt(item, "shield", Set.of());

        assertThat(attempt).isInstanceOfSatisfying(PlayAttempt.Played.class, played -> {
            assertThat(played.route().key()).isEqualTo("app-link");
            assertThat(played.remaining()).extracting(Route::key).containsExactly("cast:CC1AD845");
        });
        verify(commands).execute("shield", new Action.OpenAppLink(uri));
    }

    @Test
    void attemptReportsTheFailedRouteAndTheNextOne() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.APP_LINK, Capability.CAST_RECEIVER));
        PlaybackService service = new PlaybackService(devices, commands,
                new PlaybackPlanner(List.of(RouteStrategies.appLink(), RouteStrategies.castStream())));
        ContentItem item = new ContentItem("x", "test", ContentKind.VIDEO, "Title", null, null,
                List.of(new PlayableRef.AppLink(URI.create("https://www.youtube.com/watch?v=abc"), "youtube"),
                        new PlayableRef.StreamUrl(URI.create("http://nas/x.mp4"), "video/mp4")));
        willThrow(new ActionFailedException("Shield refused to open the link"))
                .given(commands).execute(eq("shield"), any(Action.OpenAppLink.class));

        PlayAttempt attempt = service.attempt(item, "shield", Set.of());

        assertThat(attempt).isInstanceOfSatisfying(PlayAttempt.Failed.class, failed -> {
            assertThat(failed.route().key()).isEqualTo("app-link");
            assertThat(failed.remaining()).extracting(Route::key).containsExactly("cast:CC1AD845");
            assertThat(failed.cause()).hasMessage("Shield refused to open the link");
        });
        verify(commands, never()).execute(eq("shield"), any(Action.CastLoad.class));
    }

    @Test
    void attemptSkipsRoutesByKey() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.APP_LINK, Capability.CAST_RECEIVER));
        PlaybackService service = new PlaybackService(devices, commands,
                new PlaybackPlanner(List.of(RouteStrategies.appLink(), RouteStrategies.castStream())));
        ContentItem item = new ContentItem("x", "test", ContentKind.VIDEO, "Title", null, null,
                List.of(new PlayableRef.AppLink(URI.create("https://www.youtube.com/watch?v=abc"), "youtube"),
                        new PlayableRef.StreamUrl(URI.create("http://nas/x.mp4"), "video/mp4")));

        PlayAttempt attempt = service.attempt(item, "shield", Set.of("app-link"));

        assertThat(attempt).isInstanceOfSatisfying(PlayAttempt.Played.class,
                played -> assertThat(played.route()).isInstanceOf(Route.Cast.class));
        verify(commands).execute(eq("shield"), any(Action.CastLoad.class));
    }

    @Test
    void attemptWithEverythingSkippedIsUnroutable() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.APP_LINK, Capability.CAST_RECEIVER));
        PlaybackService service = new PlaybackService(devices, commands,
                new PlaybackPlanner(List.of(RouteStrategies.appLink(), RouteStrategies.castStream())));
        ContentItem item = new ContentItem("x", "test", ContentKind.VIDEO, "Title", null, null,
                List.of(new PlayableRef.AppLink(URI.create("https://www.youtube.com/watch?v=abc"), "youtube"),
                        new PlayableRef.StreamUrl(URI.create("http://nas/x.mp4"), "video/mp4")));

        PlayAttempt attempt = service.attempt(item, "shield", Set.of("app-link", "cast:CC1AD845"));

        assertThat(attempt).isEqualTo(new PlayAttempt.Unroutable(shield, "no other way to play this"));
    }

    @Test
    void offlineAndUnsupportedAreFailuresToo() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.APP_LINK));
        PlaybackService service = new PlaybackService(devices, commands, new PlaybackPlanner(List.of(RouteStrategies.appLink())));
        ContentItem item = new ContentItem("x", "test", ContentKind.VIDEO, "Title", null, null,
                List.of(new PlayableRef.AppLink(URI.create("https://x"), "web")));
        willThrow(new DeviceOfflineException("Shield is not connected"))
                .given(commands).execute(eq("shield"), any(Action.OpenAppLink.class));

        assertThat(service.attempt(item, "shield", Set.of()))
                .isInstanceOfSatisfying(PlayAttempt.Failed.class,
                        failed -> assertThat(failed.cause()).isInstanceOf(DeviceOfflineException.class));

        willThrow(new IllegalStateException("boom")).given(commands).execute(eq("shield"), any(Action.OpenAppLink.class));

        assertThatThrownBy(() -> service.attempt(item, "shield", Set.of())).isInstanceOf(IllegalStateException.class);
    }

    /**
     * The household's bug report quotes this line: which device, which route, what went wrong and why. The stream URL
     * the route played carries a key, which the line never repeats.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aFailedAttemptLogsOneLineNamingTheDeviceTheRouteAndTheCause(CapturedOutput output) {
        Device speaker = new Device("upnp-10-0-0-30", "Kitchen Speaker", DeviceKind.UPNP, "10.0.0.30",
                Map.of("upnp", Map.of()), Instant.now());
        given(devices.device("upnp-10-0-0-30")).willReturn(Optional.of(speaker));
        given(devices.capabilities("upnp-10-0-0-30")).willReturn(EnumSet.of(Capability.MEDIA_RENDERER));
        PlaybackService service = new PlaybackService(devices, commands,
                new PlaybackPlanner(List.of(RouteStrategies.renderer())));
        ContentItem item = new ContentItem("song-1", "jellyfin", ContentKind.TRACK, "Song", null, null,
                List.of(new PlayableRef.StreamUrl(
                        URI.create("http://nas.local/Audio/1/stream.flac?api_key=CANARY-4f1d"), "audio/flac")));
        willThrow(new ActionFailedException("Kitchen Speaker refused to play a stream: 714 Illegal MIME-type",
                new IOException("SOAP fault")))
                .given(commands).execute(eq("upnp-10-0-0-30"), any(Action.PlayMedia.class));

        assertThat(service.attempt(item, "upnp-10-0-0-30", Set.of())).isInstanceOf(PlayAttempt.Failed.class);

        assertThat(output.getOut().lines().filter(line -> line.contains("PlaybackService")))
                .singleElement().asString()
                .contains(" INFO ")
                .contains("Play of an item from jellyfin on upnp-10-0-0-30 through render failed: ActionFailedException"
                        + " (IOException): Kitchen Speaker refused to play a stream: 714 Illegal MIME-type");
        assertThat(output.getAll()).doesNotContain("CANARY");
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void anUnroutableAttemptLogsWhyNothingRoutes(CapturedOutput output) {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.noneOf(Capability.class));
        PlaybackService service = new PlaybackService(devices, commands,
                new PlaybackPlanner(List.of(RouteStrategies.appLink())));
        ContentItem item = new ContentItem("x", "pinned", ContentKind.VIDEO, "Title", null, null,
                List.of(new PlayableRef.AppLink(URI.create("https://www.youtube.com/watch?v=abc"), "youtube")));

        assertThat(service.attempt(item, "shield", Set.of())).isInstanceOf(PlayAttempt.Unroutable.class);

        assertThat(output.getOut().lines().filter(line -> line.contains("PlaybackService")))
                .singleElement().asString()
                .contains(" INFO ")
                .contains("Play of an item from pinned on shield found no route: ")
                .contains("cannot open app links");
    }

    /** A play that worked is the steady state: it leaves no line. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aPlayedAttemptIsNotLogged(CapturedOutput output) {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.APP_LINK));
        PlaybackService service = new PlaybackService(devices, commands,
                new PlaybackPlanner(List.of(RouteStrategies.appLink())));
        ContentItem item = new ContentItem("x", "pinned", ContentKind.VIDEO, "Title", null, null,
                List.of(new PlayableRef.AppLink(URI.create("https://www.youtube.com/watch?v=abc"), "youtube")));

        assertThat(service.attempt(item, "shield", Set.of())).isInstanceOf(PlayAttempt.Played.class);

        assertThat(output.getOut()).doesNotContain("PlaybackService");
    }

    @Test
    void sourceSideRoutesUseTheirExecutor() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.APP_LINK));
        given(executor.keys()).willReturn(Set.of("jellyfin-session"));
        PlaybackService service = new PlaybackService(devices, commands, Planners.production(),
                List.of(resolverReturning(new PlayableResolver.Resolution(
                        List.of(new JellyfinPlayable.Session("s1", "item-1", 600L, "Android TV")),
                        Set.of(Capability.JELLYFIN_CLIENT), List.of()))),
                List.of(executor));

        PlayAttempt attempt = service.attempt(JELLYFIN_ITEM, "shield", Set.of());

        assertThat(attempt).isInstanceOfSatisfying(PlayAttempt.Played.class,
                played -> assertThat(played.route()).isEqualTo(new JellyfinRoute.Session("s1", "item-1", 600L, "Android TV")));
        verify(executor).execute(new JellyfinRoute.Session("s1", "item-1", 600L, "Android TV"), shield);

        willThrow(new ActionFailedException("Jellyfin refused")).given(executor).execute(any(), any());

        assertThat(service.attempt(JELLYFIN_ITEM, "shield", Set.of()))
                .isInstanceOfSatisfying(PlayAttempt.Failed.class,
                        failed -> assertThat(failed.cause()).hasMessage("Jellyfin refused"));
    }

    /** The household's choice holds for the way the play takes, and for the next one when that failed. */
    @Test
    void anAttemptFromTheStartDropsTheResumePointOnEveryRoute() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.CAST_RECEIVER));
        given(executor.keys()).willReturn(Set.of("jellyfin-app"));
        PlayableResolver both = new PlayableResolver() {
            @Override
            public boolean resolves(PlayableRef ref) {
                return ref instanceof JellyfinPlayable.Item;
            }

            @Override
            public Resolution resolve(PlayableRef ref, ContentItem item, Device device, Set<Capability> capabilities) {
                long ticks = ((JellyfinPlayable.Item) ref).resumeTicks();
                return new Resolution(List.of(new JellyfinPlayable.App("item-1", ticks), new PlayableRef.CastMessage(
                        new Action.CastMessage("F007D354", "urn:x-cast:x", Map.of("ticks", ticks)), "a receiver", ticks > 0)),
                        Set.of(Capability.JELLYFIN_CLIENT), List.of());
            }
        };
        PlaybackService service = new PlaybackService(devices, commands, Planners.production(), List.of(both),
                List.of(executor));

        assertThat(service.preview(JELLYFIN_ITEM, "shield", false)).returns(true, PlaybackPreview::resumes);
        assertThat(service.preview(JELLYFIN_ITEM, "shield", true)).returns(false, PlaybackPreview::resumes);
        service.attempt(JELLYFIN_ITEM, "shield", Set.of(), true);
        service.attempt(JELLYFIN_ITEM, "shield", Set.of("jellyfin-app"), true);
        service.attempt(JELLYFIN_ITEM, "shield", Set.of(), false);

        verify(executor).execute(new JellyfinRoute.App("item-1", 0), shield);
        verify(commands).execute("shield", new Action.CastMessage("F007D354", "urn:x-cast:x", Map.of("ticks", 0L)));
        verify(executor).execute(new JellyfinRoute.App("item-1", 600L), shield);
    }

    /** A source that keeps no resume point plays as it always does. */
    @Test
    void anItemWithoutAResumePointIgnoresTheChoiceToStartOver() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.APP_LINK));
        ContentItem film = new ContentItem("x", "tmdb", ContentKind.MOVIE, "Title", null, null,
                List.of(new PlayableRef.AppLink(URI.create("https://www.netflix.com/title/1"), "netflix")), 0.4);

        PlaybackPreview usual = defaultService.preview(film, "shield", false);

        assertThat(usual.resumes()).isFalse();
        assertThat(defaultService.preview(film, "shield", true)).isEqualTo(usual);
        assertThat(new PlaybackPreview(shield, List.of(), "no route").resumes()).isFalse();
    }

    @Test
    void executesACastMessageRoute() {
        PlaybackPlanner castMessagePlanner = new PlaybackPlanner(List.of(RouteStrategies.castMessage()));
        PlaybackService castMessageService = new PlaybackService(devices, commands, castMessagePlanner);
        Device castDevice = new Device("kitchen", "Kitchen", DeviceKind.CAST, "10.0.0.9", Map.of("cast", Map.of()), Instant.now());
        given(devices.device("kitchen")).willReturn(Optional.of(castDevice));
        given(devices.capabilities("kitchen")).willReturn(EnumSet.of(Capability.CAST_RECEIVER));
        PlayableRef.CastMessage message = new PlayableRef.CastMessage(
                new Action.CastMessage("F007D354", "urn:x-cast:com.connectsdk", Map.of("command", "PlayNow")),
                "the Jellyfin receiver");
        ContentItem item = new ContentItem("x", "test", ContentKind.VIDEO, "Title", null, null, List.of(message));

        Route route = castMessageService.play(item, "kitchen");

        assertThat(route).isInstanceOfSatisfying(Route.CastMessage.class,
                cast -> verify(commands).execute("kitchen", cast.action()));
    }

    private final Device kitchen = new Device("kitchen", "Kitchen", DeviceKind.CAST, "10.0.0.9",
            Map.of("cast", Map.of()), Instant.now());
    private static final URI WATCH = URI.create("https://www.youtube.com/watch?v=aqz-KE-bpKQ");
    private static final ContentItem LOUNGE_ITEM = new ContentItem("aqz-KE-bpKQ", "youtube", ContentKind.VIDEO,
            "Big Buck Bunny", null, null, List.of(new YouTubeLoungeRef("aqz-KE-bpKQ")));

    @Test
    void aLoungeRouteRunsThroughItsExecutor() {
        given(devices.device("kitchen")).willReturn(Optional.of(kitchen));
        given(devices.capabilities("kitchen")).willReturn(EnumSet.of(Capability.CAST_RECEIVER));
        given(executor.keys()).willReturn(Set.of("youtube-lounge"));
        PlaybackService service = new PlaybackService(devices, commands,
                new PlaybackPlanner(List.of(new YouTubeConfiguration().youTubeLoungeStrategy())), List.of(), List.of(executor));

        Route route = service.play(LOUNGE_ITEM, "kitchen");

        assertThat(route).isEqualTo(new YouTubeLoungeRoute("aqz-KE-bpKQ"));
        verify(executor).execute((DelegatedRoute) route, kitchen);
        verify(commands, never()).execute(any(), any());
    }

    @Test
    void withoutAnExecutorTheLoungeRouteIsSwitchedOff() {
        given(devices.device("kitchen")).willReturn(Optional.of(kitchen));
        given(devices.capabilities("kitchen")).willReturn(EnumSet.of(Capability.CAST_RECEIVER));
        PlaybackService service = new PlaybackService(devices, commands,
                new PlaybackPlanner(List.of(new YouTubeConfiguration().youTubeLoungeStrategy())), List.of(), List.of());

        assertThatThrownBy(() -> service.play(LOUNGE_ITEM, "kitchen"))
                .isInstanceOf(UnroutableException.class)
                .hasMessage("Kitchen: YouTube is switched off on this server");
    }

    @Test
    void attemptFallsThroughToLoungeAfterAFailedAppLink() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.APP_LINK, Capability.CAST_RECEIVER));
        given(executor.keys()).willReturn(Set.of("youtube-lounge"));
        PlaybackService service = new PlaybackService(devices, commands,
                Planners.production(), List.of(), List.of(executor));
        ContentItem item = LOUNGE_ITEM.withPlayables(List.of(new PlayableRef.AppLink(WATCH, "youtube"),
                new YouTubeLoungeRef("aqz-KE-bpKQ")));
        willThrow(new ActionFailedException("Shield refused to open the link"))
                .given(commands).execute(eq("shield"), any(Action.OpenAppLink.class));

        assertThat(service.attempt(item, "shield", Set.of()))
                .isInstanceOfSatisfying(PlayAttempt.Failed.class, failed -> {
                    assertThat(failed.route().key()).isEqualTo("app-link");
                    assertThat(failed.remaining()).containsExactly(new YouTubeLoungeRoute("aqz-KE-bpKQ"));
                });
        verify(executor, never()).execute(any(), any());

        assertThat(service.attempt(item, "shield", Set.of("app-link")))
                .isInstanceOfSatisfying(PlayAttempt.Played.class,
                        played -> assertThat(played.route()).isEqualTo(new YouTubeLoungeRoute("aqz-KE-bpKQ")));
        verify(executor).execute(new YouTubeLoungeRoute("aqz-KE-bpKQ"), shield);
    }

    @Test
    void aDelegatedRouteGoesToTheExecutorForItsKey() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(Set.of(Capability.CAST_RECEIVER));
        RouteExecutor other = mock(RouteExecutor.class);
        given(other.keys()).willReturn(Set.of("youtube-lounge"));
        given(executor.keys()).willReturn(Set.of("workflow-cast"));
        var item = new ContentItem("w-0123456789ab", "workflows", ContentKind.VIDEO, "News", null, null,
                List.of(new WorkflowCastRef("w-0123456789ab", 1, "single")));
        var service = new PlaybackService(devices, commands,
                new PlaybackPlanner(List.of(new WorkflowConfiguration().workflowCastStrategy())),
                List.of(), List.of(other, executor));

        service.play(item, "shield");

        verify(executor).execute(new WorkflowCastRoute("w-0123456789ab", 1, "single"), shield);
        verify(other, never()).execute(any(), any());
    }

    @Test
    void aDelegatedRouteWithoutItsExecutorSaysItsSourceIsSwitchedOff() {
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.capabilities("shield")).willReturn(EnumSet.of(Capability.APP_LINK));
        PlaybackService service = new PlaybackService(devices, commands, Planners.production(),
                List.of(resolverReturning(new PlayableResolver.Resolution(
                        List.of(new JellyfinPlayable.Session("s1", "item-1", 600L, "Android TV")),
                        Set.of(Capability.JELLYFIN_CLIENT), List.of()))),
                List.of());

        assertThatThrownBy(() -> service.play(JELLYFIN_ITEM, "shield"))
                .isInstanceOf(UnroutableException.class)
                .hasMessage(shield.name() + ": Jellyfin is switched off on this server");
    }

    @Test
    void twoExecutorsForOneKeyFailConstruction() {
        RouteExecutor other = mock(RouteExecutor.class);
        given(other.keys()).willReturn(Set.of("jellyfin-session"));
        given(executor.keys()).willReturn(Set.of("jellyfin-session", "jellyfin-app"));
        PlaybackPlanner planner = new PlaybackPlanner(List.of());
        List<RouteExecutor> both = List.of(executor, other);

        assertThatThrownBy(() -> new PlaybackService(devices, commands, planner, List.of(), both))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Two route executors claim jellyfin-session");
    }
}
