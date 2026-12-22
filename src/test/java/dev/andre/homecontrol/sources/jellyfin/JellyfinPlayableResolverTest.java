package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceCommands;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.core.playback.DevicePlayback;
import dev.andre.homecontrol.core.playback.PlayableRef;
import dev.andre.homecontrol.core.playback.PlayableResolver;
import dev.andre.homecontrol.core.playback.PlaybackPlanner;
import dev.andre.homecontrol.core.playback.Route;
import dev.andre.homecontrol.core.playback.RouteStrategies;
import dev.andre.homecontrol.playback.PlaybackService;
import dev.andre.homecontrol.playback.PlayAttempt;
import dev.andre.homecontrol.playback.PlaybackServiceDevicePlayback;
import dev.andre.homecontrol.testsupport.Planners;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

class JellyfinPlayableResolverTest {

    private static final String ITEM_ID = "3f2a9c1e7b6d4e5f8a9b0c1d2e3f4a5b";
    private static final JellyfinPlayable.Item WANTED =
            new JellyfinPlayable.Item(FakeJellyfinServer.SERVER_ID, ITEM_ID, 6_120_000_000L);

    /** The series {@link #ITEM_ID} is an episode of, and the one it plays next: half watched, as {@link #WANTED} is. */
    private static final JellyfinPlayable.Series SERIES =
            new JellyfinPlayable.Series(FakeJellyfinServer.SERVER_ID, "7c6b5a4f3e2d1c0b9a8f7e6d5c4b3a29");

    private final JellyfinClient client = new JellyfinClient(new JellyfinProperties(true, Duration.ofSeconds(2),
            Duration.ofSeconds(5), 20, Duration.ofSeconds(30)));
    private final JellyfinSetupService setup = mock(JellyfinSetupService.class);
    private final JellyfinSessions sessions = new JellyfinSessions(client, setup, JellyfinSessions::resolve);
    private final JellyfinStreams streams = new JellyfinStreams(client);
    private final JellyfinPlayableResolver resolver = new JellyfinPlayableResolver(setup, sessions, client, streams);
    private FakeJellyfinServer fake;

    @AfterEach
    void closeFake() {
        if (fake != null) {
            fake.close();
        }
    }

    private void connected() throws IOException {
        fake = new FakeJellyfinServer();
        fake.respond("GET", "/Sessions", 200, "sessions.json");
        fake.respond("GET", "/Items/" + ITEM_ID, 200, "item-episode.json");
        fake.respond("POST", "/Items/" + ITEM_ID + "/PlaybackInfo", 200, "playback-info-direct.json");
        given(setup.settings()).willReturn(Optional.of(settings()));
        given(setup.connection()).willReturn(Optional.of(new JellyfinConnection(
                fake.url(), FakeJellyfinServer.ACCESS_TOKEN, "hc-test-device", FakeJellyfinServer.USER_ID)));
    }

    private static JellyfinSettings settings() {
        return settings(Map.of());
    }

    private static JellyfinSettings settings(Map<String, String> sessionLinks) {
        return new JellyfinSettings(URI.create("http://nas:8096"), URI.create("http://192.168.1.20:8096"),
                FakeJellyfinServer.SERVER_ID, "nas", "10.11.2", FakeJellyfinServer.USER_ID, "andre",
                JellyfinSettings.AuthMode.PASSWORD, "hc-test-device", "F007D354", sessionLinks);
    }

    private static JellyfinSettings settingsWithDeviceAddress(URI deviceServerUrl, Map<String, String> sessionLinks) {
        return new JellyfinSettings(URI.create("http://nas:8096"), deviceServerUrl,
                FakeJellyfinServer.SERVER_ID, "nas", "10.11.2", FakeJellyfinServer.USER_ID, "andre",
                JellyfinSettings.AuthMode.PASSWORD, "hc-test-device", "F007D354", sessionLinks);
    }

    private static final Set<Capability> MAC = Set.of(Capability.REMOTE_KEYS, Capability.APP_LINK,
            Capability.JELLYFIN_WEB);
    private static final Device VLC_SHIELD = device("VLC Shield", "10.0.0.6");
    private static final Device THE_MAC = new Device("dev-mac", "Living Room Mac", DeviceKind.MAC, "192.168.1.50",
            Map.of(), Instant.EPOCH);

    private static Device device(String name, String host) {
        return new Device("dev-" + name, name, DeviceKind.ANDROID_TV, host, Map.of(), Instant.EPOCH);
    }

    private static ContentItem item(PlayableRef ref) {
        return new ContentItem(ITEM_ID, "jellyfin", ContentKind.EPISODE, "Northern Lights", null, null, List.of(ref));
    }

    @Test
    void aPairedShieldCanPlayEvenWhenJellyfinIsClosed() throws IOException {
        connected();
        fake.respondJson("GET", "/Sessions", 200, "[]");
        Device shield = device("Shield", "10.0.0.5").withAdapter("androidtv", Map.of());

        PlayableResolver.Resolution resolution = resolver.resolve(WANTED, item(WANTED), shield,
                Set.of(Capability.APP_LINK, Capability.REMOTE_KEYS, Capability.ANDROID_APPS));

        assertThat(resolution.playables()).hasSize(1);
        assertThat(resolution.playables().getFirst().kindLabel()).isEqualTo("Jellyfin app");
        assertThat(resolution.liveCapabilities()).contains(Capability.JELLYFIN_CLIENT);
        assertThat(fake.requests("GET", "/Items/" + ITEM_ID)).isEmpty();
    }

    @Test
    void aMergedShieldOffersCastOnlyAfterTheUserChoosesToRetry() throws IOException {
        connected();
        fake.respondJson("GET", "/Sessions", 200, "[]");
        Device shield = device("Shield", "10.0.0.5").withAdapter("androidtv", Map.of()).withAdapter("cast", Map.of());
        DeviceQueries devices = mock(DeviceQueries.class);
        DeviceCommands commands = mock(DeviceCommands.class);
        given(devices.device(shield.id())).willReturn(Optional.of(shield));
        given(devices.state(shield.id())).willReturn(DeviceState.unpaired());
        given(devices.capabilities(shield.id())).willReturn(Set.of(Capability.APP_LINK, Capability.REMOTE_KEYS,
                Capability.ANDROID_APPS, Capability.CAST_RECEIVER));
        PlaybackService playback = new PlaybackService(devices, commands,
                new PlaybackPlanner(List.of(new JellyfinSessionStrategy(), RouteStrategies.castMessage())),
                List.of(resolver), List.of(new JellyfinRouteExecutor(sessions, devices, commands, Duration.ofSeconds(1))));

        assertThat(playback.attempt(item(WANTED), shield.id(), Set.of()))
                .isInstanceOfSatisfying(PlayAttempt.Failed.class, failed -> {
                    assertThat(failed.route()).isInstanceOf(JellyfinRoute.App.class);
                    assertThat(failed.remaining()).hasSize(1).allMatch(route -> route instanceof Route.CastMessage);
                });
        verify(commands, never()).execute(anyString(), any());

        assertThat(playback.attempt(item(WANTED), shield.id(), Set.of("jellyfin-app")))
                .isInstanceOfSatisfying(PlayAttempt.Played.class,
                        played -> assertThat(played.route()).isInstanceOf(Route.CastMessage.class));
        verify(commands).execute(eq(shield.id()), isA(Action.CastMessage.class));
    }

    /** A merged device whose webOS entry offers keys and app links is no Android TV while that module is off. */
    @Test
    void aDeviceWhoseAndroidTvModuleIsOffGetsNoNativeRoute() throws IOException {
        connected();
        Device merged = device("Living Room", "192.168.1.50").withAdapter("androidtv", Map.of()).withAdapter("webos", Map.of());

        // With the module off only webOS declares anything: keys and app links, but no Android apps.
        PlayableResolver.Resolution resolution = resolver.resolve(WANTED, item(WANTED), merged,
                Set.of(Capability.APP_LINK, Capability.REMOTE_KEYS));

        assertThat(resolution.playables()).containsExactly(
                new JellyfinPlayable.Session("1d2c3b4a59687f6e5d4c3b2a19081726", ITEM_ID, 6_120_000_000L, "Android TV"));
    }

    @Test
    void anOpenAppWinsAndNothingElseIsFetched() throws IOException {
        connected();
        Device livingRoom = device("Living Room", "192.168.1.50");

        PlayableResolver.Resolution resolution = resolver.resolve(WANTED, item(WANTED), livingRoom,
                Set.of(Capability.APP_LINK, Capability.CAST_RECEIVER));

        assertThat(resolution.playables()).containsExactly(
                new JellyfinPlayable.Session("1d2c3b4a59687f6e5d4c3b2a19081726", ITEM_ID, 6_120_000_000L, "Android TV"));
        assertThat(resolution.liveCapabilities()).containsExactly(Capability.JELLYFIN_CLIENT);
        assertThat(resolution.notes()).isEmpty();
        assertThat(fake.requests("GET", "/Items/" + ITEM_ID)).isEmpty();
        assertThat(fake.requests("POST", "/Items/" + ITEM_ID + "/PlaybackInfo")).isEmpty();
    }

    /**
     * Playback code was not changed for the Mac's Jellyfin link: a device with the Mac's capabilities and a link to an
     * open Jellyfin app resolves to that app's session, whatever its address or name.
     */
    @Test
    void aMacPlaysThroughItsLinkedSessionWhateverItsAddressOrName() throws IOException {
        connected();
        String macAppId = "e1d2c3b4a5968778695a4b3c2d1e0f9a";
        String macSession = "5a6b7c8d9e0f4a1b8c2d3e4f5a6b7c8d";
        fake.respondJson("GET", "/Sessions", 200, """
                [{"Id":"%s","UserId":"%s","UserName":"andre","Client":"Jellyfin Web","DeviceName":"Safari",
                  "DeviceId":"%s","RemoteEndPoint":"10.9.9.9","IsActive":true,"SupportsMediaControl":true,
                  "SupportsRemoteControl":true,"LastActivityDate":"2026-12-13T09:00:00.0000000Z",
                  "ServerId":"%s"}]""".formatted(macSession, FakeJellyfinServer.USER_ID, macAppId,
                FakeJellyfinServer.SERVER_ID));
        Device mac = new Device("dev-mac", "Living Room Mac", DeviceKind.MAC, "192.168.1.50", Map.of(), Instant.EPOCH);
        Set<Capability> capabilities = Set.of(Capability.REMOTE_KEYS, Capability.APP_LINK);

        given(setup.settings()).willReturn(Optional.of(settings(Map.of(mac.id(), macAppId))));
        PlayableResolver.Resolution linked = resolver.resolve(WANTED, item(WANTED), mac, capabilities);

        assertThat(linked.playables()).containsExactly(
                new JellyfinPlayable.Session(macSession, ITEM_ID, 6_120_000_000L, "Jellyfin Web"));
        assertThat(linked.liveCapabilities()).containsExactly(Capability.JELLYFIN_CLIENT);

        given(setup.settings()).willReturn(Optional.of(settings()));
        PlayableResolver.Resolution unlinked = resolver.resolve(WANTED, item(WANTED), mac, capabilities);

        assertThat(unlinked.playables()).isEmpty();
        assertThat(unlinked.notes()).containsExactly("no Jellyfin app is open on Living Room Mac");
    }

    @Test
    void aCastDeviceGetsOnlyTheReceiverMessageNoDirectStreamIsFetched() throws IOException {
        connected();
        Device kitchen = device("Kitchen", "10.0.0.9");

        PlayableResolver.Resolution resolution = resolver.resolve(WANTED, item(WANTED), kitchen,
                Set.of(Capability.CAST_RECEIVER, Capability.VOLUME));

        assertThat(resolution.playables()).hasSize(1);
        PlayableRef.CastMessage message = (PlayableRef.CastMessage) resolution.playables().get(0);
        assertThat(message.message().receiverAppId()).isEqualTo("F007D354");
        assertThat(message.message().namespace()).isEqualTo("urn:x-cast:com.connectsdk");
        assertThat(message.message().message()).containsEntry("accessToken", FakeJellyfinServer.ACCESS_TOKEN)
                .containsEntry("receiverName", "Kitchen");
        @SuppressWarnings("unchecked")
        Map<String, Object> options = (Map<String, Object>) message.message().message().get("options");
        assertThat(options).containsEntry("startPositionTicks", 6_120_000_000L);

        // The direct stream is unreachable from a Cast device (the receiver message always wins in the
        // planner), so PlaybackInfo is never requested for one — that request also carries the API key.
        assertThat(fake.requests("POST", "/Items/" + ITEM_ID + "/PlaybackInfo")).isEmpty();

        assertThat(resolution.liveCapabilities()).isEmpty();
        assertThat(resolution.notes()).containsExactly("no Jellyfin app is open on Kitchen");
    }

    @Test
    void aMediaRendererOnlyDeviceGetsTheStreamAndNoReceiverMessage() throws IOException {
        connected();
        Device kitchen = device("Kitchen", "10.0.0.9");

        PlayableResolver.Resolution resolution = resolver.resolve(WANTED, item(WANTED), kitchen,
                Set.of(Capability.MEDIA_RENDERER));

        assertThat(resolution.playables()).hasSize(1);
        PlayableRef.StreamUrl stream = (PlayableRef.StreamUrl) resolution.playables().getFirst();
        assertThat(stream.url()).isEqualTo(URI.create("http://192.168.1.20:8096/Videos/" + ITEM_ID
                + "/stream.mp4?static=true&mediaSourceId=" + ITEM_ID + "&ApiKey=" + FakeJellyfinServer.ACCESS_TOKEN));
        assertThat(stream.mimeType()).isEqualTo("video/mp4");
        assertThat(fake.requests("POST", "/Items/" + ITEM_ID + "/PlaybackInfo")).hasSize(1);

        assertThat(resolution.liveCapabilities()).isEmpty();
        assertThat(resolution.notes()).containsExactly("no Jellyfin app is open on Kitchen");
    }

    @Test
    void aMediaRendererGetsTheAudioStreamOnly() throws IOException {
        String trackId = "c0ffee00c0ffee00c0ffee00c0ffee01";
        connected();
        fake.respond("GET", "/Items/" + trackId, 200, "item-track.json");
        fake.respond("POST", "/Items/" + trackId + "/PlaybackInfo", 200, "playback-info-audio.json");
        Device speaker = new Device("upnp-10-0-0-30", "Kitchen Speaker", DeviceKind.UPNP, "10.0.0.30",
                Map.of("upnp", Map.of()), Instant.now());
        JellyfinPlayable.Item track = new JellyfinPlayable.Item(FakeJellyfinServer.SERVER_ID, trackId, 0);
        ContentItem song = new ContentItem(trackId, "jellyfin", ContentKind.TRACK, "Bunny Song", "The Rabbits", null, List.of(track));

        PlayableResolver.Resolution resolution = resolver.resolve(track, song, speaker,
                java.util.EnumSet.of(Capability.MEDIA_RENDERER, Capability.VOLUME));

        assertThat(resolution.playables()).containsExactly(new PlayableRef.StreamUrl(URI.create("http://192.168.1.20:8096/Audio/"
                + trackId + "/stream.flac?static=true&mediaSourceId=" + trackId + "&ApiKey=" + FakeJellyfinServer.ACCESS_TOKEN),
                "audio/flac"));
        assertThat(resolution.liveCapabilities()).isEmpty();
        assertThat(resolution.notes()).containsExactly("no Jellyfin app is open on Kitchen Speaker");
    }

    @Test
    void aLocalAudioSinkStreamsFromTheServersOwnAddress() throws IOException {
        String trackId = "c0ffee00c0ffee00c0ffee00c0ffee01";
        connected();
        fake.respond("GET", "/Items/" + trackId, 200, "item-track.json");
        fake.respond("POST", "/Items/" + trackId + "/PlaybackInfo", 200, "playback-info-audio.json");
        Device speaker = new Device("bluetooth-aa-bb-cc-dd-ee-ff", "JBL Flip 5", DeviceKind.BLUETOOTH, "AA:BB:CC:DD:EE:FF",
                Map.of("bluetooth", Map.of()), Instant.now());
        JellyfinPlayable.Item track = new JellyfinPlayable.Item(FakeJellyfinServer.SERVER_ID, trackId, 0);
        ContentItem song = new ContentItem(trackId, "jellyfin", ContentKind.TRACK, "Bunny Song", "The Rabbits", null, List.of(track));

        PlayableResolver.Resolution resolution = resolver.resolve(track, song, speaker,
                java.util.EnumSet.of(Capability.LOCAL_AUDIO_SINK, Capability.VOLUME));

        assertThat(resolution.playables()).containsExactly(new PlayableRef.StreamUrl(URI.create("http://nas:8096/Audio/"
                + trackId + "/stream.flac?static=true&mediaSourceId=" + trackId + "&ApiKey=" + FakeJellyfinServer.ACCESS_TOKEN),
                "audio/flac"));
        assertThat(resolution.playables()).noneMatch(ref -> ((PlayableRef.StreamUrl) ref).url().toString().contains("192.0.2.10"));
        assertThat(resolution.notes()).containsExactly("no Jellyfin app is open on JBL Flip 5");
    }

    @Test
    void aMixedDeviceKeepsTheDeviceAddress() throws IOException {
        String trackId = "c0ffee00c0ffee00c0ffee00c0ffee01";
        connected();
        fake.respond("GET", "/Items/" + trackId, 200, "item-track.json");
        fake.respond("POST", "/Items/" + trackId + "/PlaybackInfo", 200, "playback-info-audio.json");
        Device speaker = new Device("mixed-1", "Mixed", DeviceKind.UPNP, "10.0.0.31", Map.of(), Instant.now());
        JellyfinPlayable.Item track = new JellyfinPlayable.Item(FakeJellyfinServer.SERVER_ID, trackId, 0);
        ContentItem song = new ContentItem(trackId, "jellyfin", ContentKind.TRACK, "Bunny Song", "The Rabbits", null, List.of(track));

        PlayableResolver.Resolution resolution = resolver.resolve(track, song, speaker,
                java.util.EnumSet.of(Capability.MEDIA_RENDERER, Capability.LOCAL_AUDIO_SINK));

        assertThat(resolution.playables()).hasSize(1);
        PlayableRef.StreamUrl stream = (PlayableRef.StreamUrl) resolution.playables().getFirst();
        assertThat(stream.url().toString()).startsWith("http://192.168.1.20:8096/");
    }

    @Test
    void aDeviceThatCanOnlyOpenLinksGetsOnlyTheNote() throws IOException {
        connected();
        Device kitchen = device("Kitchen", "10.0.0.9");

        PlayableResolver.Resolution resolution = resolver.resolve(WANTED, item(WANTED), kitchen, Set.of(Capability.APP_LINK));

        assertThat(resolution.playables()).isEmpty();
        assertThat(resolution.notes()).containsExactly("no Jellyfin app is open on Kitchen");
        assertThat(fake.requests("GET", "/Items/" + ITEM_ID)).isEmpty();
    }

    @Test
    void aRendererWithoutADirectFormatAddsANote() throws IOException {
        connected();
        fake.respond("POST", "/Items/" + ITEM_ID + "/PlaybackInfo", 200, "playback-info-transcode-only.json");
        Device kitchen = device("Kitchen", "10.0.0.9");

        PlayableResolver.Resolution resolution = resolver.resolve(WANTED, item(WANTED), kitchen, Set.of(Capability.MEDIA_RENDERER));

        assertThat(resolution.playables()).isEmpty();
        assertThat(resolution.notes()).contains("Jellyfin reports no format this device can play directly");
    }

    @Test
    void notConnectedOrAnotherServerIsExplained() {
        given(setup.settings()).willReturn(Optional.empty());
        given(setup.connection()).willReturn(Optional.empty());
        Device kitchen = device("Kitchen", "10.0.0.9");

        assertThat(resolver.resolve(WANTED, item(WANTED), kitchen, Set.of(Capability.CAST_RECEIVER)).notes())
                .containsExactly("Jellyfin is not connected");

        given(setup.settings()).willReturn(Optional.of(settings()));
        given(setup.connection()).willReturn(Optional.of(new JellyfinConnection(
                URI.create("http://nas:8096"), FakeJellyfinServer.ACCESS_TOKEN, "hc-test-device", FakeJellyfinServer.USER_ID)));
        JellyfinPlayable.Item otherServer = new JellyfinPlayable.Item("other-server", ITEM_ID, 0);

        assertThat(resolver.resolve(otherServer, item(otherServer), kitchen, Set.of(Capability.CAST_RECEIVER)).notes())
                .containsExactly("this item is from a different Jellyfin server");
    }

    @Test
    void jellyfinDownIsANoteNotAnException() throws IOException {
        connected();
        Device kitchen = device("Kitchen", "10.0.0.9");
        fake.close();

        PlayableResolver.Resolution resolution = resolver.resolve(WANTED, item(WANTED), kitchen, Set.of(Capability.CAST_RECEIVER));

        assertThat(resolution.notes()).anySatisfy(note -> assertThat(note).contains("could not ask Jellyfin which apps are open"));
        assertThat(resolution.notes()).anySatisfy(note -> assertThat(note).contains("could not load the item from Jellyfin"));
        assertThat(resolution.playables()).isEmpty();
    }

    @Test
    void resolvesOnlyJellyfinItems() {
        assertThat(resolver.resolves(new PlayableRef.AppLink(URI.create("https://x"), "web"))).isFalse();
    }

    @Test
    void settingsWithoutATokenAreNotConnected() {
        given(setup.settings()).willReturn(Optional.of(settings()));
        given(setup.connection()).willReturn(Optional.empty());

        assertThat(resolver.resolve(WANTED, item(WANTED), device("Kitchen", "10.0.0.9"),
                Set.of(Capability.MEDIA_RENDERER)).notes()).containsExactly("Jellyfin is not connected");
    }

    @Test
    void anItemThatNamesNoServerIsTakenAsThisServers() throws IOException {
        connected();
        JellyfinPlayable.Item unnamed = new JellyfinPlayable.Item(null, ITEM_ID, 0);
        JellyfinPlayable.Item blank = new JellyfinPlayable.Item(" ", ITEM_ID, 0);
        Device kitchen = device("Kitchen", "10.0.0.9");

        assertThat(resolver.resolve(unnamed, item(unnamed), kitchen, Set.of(Capability.MEDIA_RENDERER)).playables())
                .hasSize(1);
        assertThat(resolver.resolve(blank, item(blank), kitchen, Set.of(Capability.MEDIA_RENDERER)).playables())
                .hasSize(1);
    }

    @Test
    void aStreamQuestionJellyfinCannotAnswerIsANote() throws IOException {
        connected();
        fake.respondJson("POST", "/Items/" + ITEM_ID + "/PlaybackInfo", 500, "{}");

        PlayableResolver.Resolution resolution = resolver.resolve(WANTED, item(WANTED), device("Kitchen", "10.0.0.9"),
                Set.of(Capability.MEDIA_RENDERER));

        assertThat(resolution.playables()).isEmpty();
        assertThat(resolution.notes()).anySatisfy(note ->
                assertThat(note).startsWith("could not ask Jellyfin how to stream the item ("));
    }

    @Test
    void aMacResolvesToTheWebReferenceWithoutAskingJellyfin() throws IOException {
        connected();

        PlayableResolver.Resolution resolution = resolver.resolve(WANTED, item(WANTED), THE_MAC, MAC);

        assertThat(resolution.playables()).containsExactly(new JellyfinPlayable.Web(ITEM_ID, 6_120_000_000L));
        assertThat(resolution.liveCapabilities()).containsExactly(Capability.JELLYFIN_CLIENT);
        assertThat(resolution.notes()).isEmpty();
        assertThat(fake.requests()).isEmpty();
    }

    @Test
    void aMacsPlayFromTheStartCarriesNoResumePoint() throws IOException {
        connected();
        JellyfinPlayable.Item fromStart = WANTED.fromStart();

        assertThat(resolver.resolve(fromStart, item(fromStart), THE_MAC, MAC).playables())
                .containsExactly(new JellyfinPlayable.Web(ITEM_ID, 0));
    }

    @Test
    void aMacsPreviewIsYesThroughTheSessionKeyAtOnce() throws IOException {
        connected();
        DeviceQueries devices = mock(DeviceQueries.class);
        given(devices.device(THE_MAC.id())).willReturn(Optional.of(THE_MAC));
        given(devices.state(THE_MAC.id())).willReturn(DeviceState.unpaired());
        given(devices.capabilities(THE_MAC.id())).willReturn(MAC);
        PlaybackPlanner planner = new PlaybackPlanner(Stream.concat(RouteStrategies.core().stream(),
                Stream.of(new JellyfinSessionStrategy())).toList());
        PlaybackService playback = new PlaybackService(devices, mock(DeviceCommands.class), planner,
                List.of(resolver), List.of());

        DevicePlayback.Preview preview = new PlaybackServiceDevicePlayback(playback, planner, devices)
                .preview(THE_MAC.id(), item(WANTED));

        assertThat(preview.playable()).isEqualTo(DevicePlayback.Playable.YES);
        assertThat(preview.routeKey()).isEqualTo("jellyfin-session");
        assertThat(fake.requests()).isEmpty();
    }

    @Test
    void aMacWithoutAnAddressForDevicesIsLookedUpAsToday() throws IOException {
        connected();
        String macAppId = "e1d2c3b4a5968778695a4b3c2d1e0f9a";
        String macSession = "5a6b7c8d9e0f4a1b8c2d3e4f5a6b7c8d";
        fake.respondJson("GET", "/Sessions", 200, """
                [{"Id":"%s","UserId":"%s","UserName":"andre","Client":"Jellyfin Web","DeviceName":"Safari",
                  "DeviceId":"%s","RemoteEndPoint":"10.9.9.9","IsActive":true,"SupportsMediaControl":true,
                  "SupportsRemoteControl":true,"LastActivityDate":"2026-12-13T09:00:00.0000000Z",
                  "ServerId":"%s"}]""".formatted(macSession, FakeJellyfinServer.USER_ID, macAppId,
                FakeJellyfinServer.SERVER_ID));
        URI local = URI.create("http://localhost:8096");

        given(setup.settings()).willReturn(Optional.of(settingsWithDeviceAddress(local, Map.of(THE_MAC.id(), macAppId))));
        PlayableResolver.Resolution linked = resolver.resolve(WANTED, item(WANTED), THE_MAC, MAC);

        assertThat(linked.playables()).containsExactly(
                new JellyfinPlayable.Session(macSession, ITEM_ID, 6_120_000_000L, "Jellyfin Web"));

        given(setup.settings()).willReturn(Optional.of(settingsWithDeviceAddress(local, Map.of())));
        PlayableResolver.Resolution unlinked = resolver.resolve(WANTED, item(WANTED), THE_MAC, MAC);

        assertThat(unlinked.playables()).isEmpty();
        assertThat(unlinked.notes()).containsExactly("no Jellyfin app is open on Living Room Mac");
        assertThat(fake.requests("GET", "/Sessions")).hasSize(2);
    }

    @Test
    void aMacWithoutKeysIsLookedUpAsToday() throws IOException {
        connected();
        fake.respondJson("GET", "/Sessions", 200, "[]");

        PlayableResolver.Resolution resolution = resolver.resolve(WANTED, item(WANTED), THE_MAC,
                Set.of(Capability.APP_LINK, Capability.JELLYFIN_WEB));

        assertThat(resolution.notes()).containsExactly("no Jellyfin app is open on Living Room Mac");
        assertThat(fake.requests("GET", "/Sessions")).hasSize(1);
    }

    @Test
    void androidTvsCapabilitiesWinOverTheMacs() throws IOException {
        connected();
        Device shield = device("Shield", "10.0.0.5");

        PlayableResolver.Resolution resolution = resolver.resolve(WANTED, item(WANTED), shield,
                Set.of(Capability.APP_LINK, Capability.REMOTE_KEYS, Capability.ANDROID_APPS, Capability.JELLYFIN_WEB));

        assertThat(resolution.playables()).containsExactly(new JellyfinPlayable.App(ITEM_ID, 6_120_000_000L));
    }

    @Test
    void aMacMergedWithACastDeviceAlsoGetsTheReceiverMessage() throws IOException {
        connected();
        Set<Capability> merged = Set.of(Capability.REMOTE_KEYS, Capability.APP_LINK, Capability.JELLYFIN_WEB,
                Capability.CAST_RECEIVER);

        PlayableResolver.Resolution resolution = resolver.resolve(WANTED, item(WANTED), THE_MAC, merged);

        assertThat(resolution.playables()).hasSize(2);
        assertThat(resolution.playables().get(0)).isEqualTo(new JellyfinPlayable.Web(ITEM_ID, 6_120_000_000L));
        assertThat(resolution.playables().get(1)).isInstanceOf(PlayableRef.CastMessage.class);
    }

    /** Every kind of device that plays Jellyfin items: whether it plays in an app, a receiver or from a stream. */
    static Stream<Arguments> everyJellyfinRoute() {
        Set<Capability> tv = Set.of(Capability.APP_LINK, Capability.REMOTE_KEYS);
        return Stream.of(
                arguments("Android TV's Jellyfin app", device("Shield", "10.0.0.5"),
                        Set.of(Capability.APP_LINK, Capability.REMOTE_KEYS, Capability.ANDROID_APPS),
                        JellyfinPlayable.App.class),
                arguments("VLC on Android TV", VLC_SHIELD,
                        Set.of(Capability.APP_LINK, Capability.REMOTE_KEYS, Capability.ANDROID_APPS),
                        JellyfinPlayable.Vlc.class),
                arguments("the open app of a webOS TV", new Device("lg", "Living Room", DeviceKind.WEBOS, "192.168.1.50",
                        Map.of(), Instant.EPOCH), tv, JellyfinPlayable.Session.class),
                arguments("the open app of a Tizen TV", new Device("samsung", "Living Room", DeviceKind.TIZEN,
                        "192.168.1.50", Map.of(), Instant.EPOCH), tv, JellyfinPlayable.Session.class),
                arguments("the Mac's Jellyfin session", THE_MAC, MAC, JellyfinPlayable.Web.class),
                arguments("the Cast receiver", device("Kitchen", "10.0.0.9"), Set.of(Capability.CAST_RECEIVER),
                        PlayableRef.CastMessage.class),
                arguments("a media renderer", device("Kitchen", "10.0.0.9"), Set.of(Capability.MEDIA_RENDERER),
                        PlayableRef.StreamUrl.class));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("everyJellyfinRoute")
    void aSeriesPlaysItsNextUpEpisodeAsIfThatHadBeenAskedFor(String route, Device device, Set<Capability> capabilities,
                                                             Class<? extends PlayableRef> playable) throws IOException {
        connected();
        fake.withSeries();
        given(setup.settings()).willReturn(Optional.of(
                settings().withPlayer(VLC_SHIELD.id(), JellyfinSettings.Player.VLC)));

        PlayableResolver.Resolution episode = resolver.resolve(WANTED, item(WANTED), device, capabilities);
        PlayableResolver.Resolution series = resolver.resolve(SERIES, item(SERIES), device, capabilities);

        assertThat(series.playables()).as(route).singleElement().isInstanceOf(playable);
        assertThat(series.playables()).isEqualTo(episode.playables());
        assertThat(series.liveCapabilities()).isEqualTo(episode.liveCapabilities());
        assertThat(series.notes()).isEqualTo(episode.notes());
        assertThat(episode.plays()).as("an item plays itself").isNull();
        assertThat(series.plays().title()).isEqualTo("Northern Lights");
        assertThat(series.plays().subtitle()).isEqualTo("S2:E5 · The Long Night");
    }

    /** Whether the play sheet offers to start over, and what it plays then: a film and a series' episode alike. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("everyJellyfinRoute")
    void aPlayFromTheStartTakesTheSameRouteWithoutTheResumePoint(String route, Device device,
                                                                 Set<Capability> capabilities,
                                                                 Class<? extends PlayableRef> playable) throws IOException {
        connected();
        fake.withSeries();
        given(setup.settings()).willReturn(Optional.of(
                settings().withPlayer(VLC_SHIELD.id(), JellyfinSettings.Player.VLC)));
        DeviceQueries devices = mock(DeviceQueries.class);
        given(devices.device(device.id())).willReturn(Optional.of(device));
        given(devices.capabilities(device.id())).willReturn(capabilities);
        PlaybackService playback = new PlaybackService(devices, mock(DeviceCommands.class), Planners.production(),
                List.of(resolver), List.of());
        // VLC and a plain stream know no resume point: with them Play starts at the beginning anyway.
        boolean keepsThePlace = playable != JellyfinPlayable.Vlc.class && playable != PlayableRef.StreamUrl.class;

        for (JellyfinPlayable.InLibrary wanted : List.of(WANTED, SERIES)) {
            Route usual = playback.preview(item(wanted), device.id(), false).routes().getFirst();
            Route fromStart = playback.preview(item(wanted), device.id(), true).routes().getFirst();

            assertThat(usual.resumes()).as(route).isEqualTo(keepsThePlace);
            assertThat(fromStart.key()).isEqualTo(usual.key());
            assertThat(fromStart.resumes()).as(route + " from the start").isFalse();
            if (fromStart instanceof JellyfinRoute jellyfin) {
                assertThat(jellyfin.startPositionTicks()).isZero();
            }
            if (fromStart instanceof Route.CastMessage cast) {
                assertThat(cast.message().message().get("options")).asInstanceOf(InstanceOfAssertFactories.MAP)
                        .containsKey("items").doesNotContainKey("startPositionTicks");
            }
        }
    }

    @Test
    void aSeriesFromTheStartPlaysItsNextUpEpisodeFromTheBeginning() throws IOException {
        connected();
        fake.withSeries();

        assertThat(resolver.resolve(SERIES.fromStart(), item(SERIES), THE_MAC, MAC).playables())
                .containsExactly(new JellyfinPlayable.Web(ITEM_ID, 0));
    }

    @Test
    void aSeriesWithoutAnEpisodeSaysSo() throws IOException {
        connected();
        fake.withSeries().withoutEpisodes();

        PlayableResolver.Resolution resolution = resolver.resolve(SERIES, item(SERIES), THE_MAC, MAC);

        assertThat(resolution.playables()).isEmpty();
        assertThat(resolution.notes()).containsExactly("Jellyfin has no episode of this series to play");
        assertThat(resolution.plays()).isNull();
    }

    @Test
    void aSeriesIsANoteWhenJellyfinCannotSayWhichEpisodeIsNext() throws IOException {
        connected();
        fake.respondJson("GET", "/Shows/NextUp", 500, "{}");

        PlayableResolver.Resolution refused = resolver.resolve(SERIES, item(SERIES), THE_MAC, MAC);

        assertThat(refused.playables()).isEmpty();
        assertThat(refused.notes()).singleElement().asString()
                .startsWith("could not ask Jellyfin for the next episode (").contains("answered HTTP 500");

        JellyfinPlayable.Series noId = new JellyfinPlayable.Series(FakeJellyfinServer.SERVER_ID, "../Users");
        assertThat(resolver.resolve(noId, item(noId), THE_MAC, MAC).notes())
                .containsExactly("could not ask Jellyfin for the next episode (Not a Jellyfin id)");
    }

    @Test
    void aSeriesOfAnotherServerIsNotLookedFor() throws IOException {
        connected();
        JellyfinPlayable.Series other = new JellyfinPlayable.Series("other", SERIES.seriesId());

        assertThat(resolver.resolve(other, item(other), THE_MAC, MAC).notes())
                .containsExactly("this item is from a different Jellyfin server");
        assertThat(fake.requests()).isEmpty();
    }

    /** The play sheet and the Mac name the episode before anything runs, and a renderer shows the episode's title. */
    @Test
    void thePreviewOfASeriesNamesTheEpisodeAndPlaysNothing() throws IOException {
        connected();
        fake.withSeries();
        Device kitchen = device("Kitchen", "10.0.0.9");
        DeviceQueries devices = mock(DeviceQueries.class);
        given(devices.device(kitchen.id())).willReturn(Optional.of(kitchen));
        given(devices.capabilities(kitchen.id())).willReturn(Set.of(Capability.MEDIA_RENDERER));
        DeviceCommands commands = mock(DeviceCommands.class);
        PlaybackPlanner planner = new PlaybackPlanner(RouteStrategies.core());
        PlaybackService playback = new PlaybackService(devices, commands, planner, List.of(resolver), List.of());

        assertThat(playback.preview(item(SERIES), kitchen.id())).satisfies(preview -> {
            assertThat(preview.plays()).isEqualTo("S2:E5 · The Long Night");
            assertThat(preview.routes()).singleElement().isInstanceOfSatisfying(Route.Render.class, render -> {
                assertThat(render.title()).isEqualTo("Northern Lights");
                assertThat(render.subtitle()).isEqualTo("S2:E5 · The Long Night");
            });
        });
        assertThat(new PlaybackServiceDevicePlayback(playback, planner, devices).preview(kitchen.id(), item(SERIES))
                .description()).isEqualTo("S2:E5 · The Long Night · Stream directly to this device (DLNA/UPnP)");
        verifyNoInteractions(commands);
    }

    @Test
    void aMacIsToldWhenJellyfinIsNotConnectedOrTheItemIsAnotherServers() throws IOException {
        given(setup.settings()).willReturn(Optional.empty());
        given(setup.connection()).willReturn(Optional.empty());

        PlayableResolver.Resolution disconnected = resolver.resolve(WANTED, item(WANTED), THE_MAC, MAC);

        assertThat(disconnected.playables()).isEmpty();
        assertThat(disconnected.notes()).containsExactly("Jellyfin is not connected");

        connected();
        JellyfinPlayable.Item other = new JellyfinPlayable.Item("other", ITEM_ID, 0);
        PlayableResolver.Resolution foreign = resolver.resolve(other, item(other), THE_MAC, MAC);

        assertThat(foreign.playables()).isEmpty();
        assertThat(foreign.notes()).containsExactly("this item is from a different Jellyfin server");
    }
}
