package dev.andre.homecontrol.sources.workflows;

import dev.andre.homecontrol.adapters.net.DeviceRefusedException;
import dev.andre.homecontrol.content.RailPreferences;
import dev.andre.homecontrol.core.DeviceCommands;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.sources.http.OutboundAddressPolicy;
import dev.andre.homecontrol.core.*;
import dev.andre.homecontrol.core.playback.*;
import dev.andre.homecontrol.playback.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import static dev.andre.homecontrol.sources.workflows.WorkflowIntegrationFixture.ID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkflowCastRouteExecutorTest {
    private static final WorkflowProperties PROPS =
            new WorkflowProperties(true, true, java.time.Duration.ofSeconds(5), java.time.Duration.ofSeconds(10), 8, 2097152, 3);
    private final WorkflowIntegrationFixture fixture = new WorkflowIntegrationFixture(false);
    private final WorkflowRunner runner = mock(WorkflowRunner.class);
    private final DeviceQueries devices = mock(DeviceQueries.class);
    private final DeviceCommands commands = mock(DeviceCommands.class);
    private final RailPreferences preferences = mock(RailPreferences.class);
    private final Device tv = new Device("tv", "TV", DeviceKind.ANDROID_TV, "10.0.0.1", Map.of(), Instant.now());
    private final WorkflowCastRoute route = new WorkflowCastRoute(ID, 1, "single");
    private final WorkflowRunner.ResolvedMedia media = new WorkflowRunner.ResolvedMedia(
            URI.create("https://media.example/play?token=fresh-secret"), "audio/aac", "News");
    private WorkflowCastRouteExecutor executor;

    @BeforeEach void setup() {
        when(preferences.sourceEnabled("workflows")).thenReturn(true);
        when(devices.capabilities("tv")).thenReturn(Set.of(Capability.CAST_RECEIVER));
        when(runner.resolve(fixture.definition, "single")).thenReturn(media);
        executor = new WorkflowCastRouteExecutor(fixture.store, runner, devices, commands, preferences);
    }

    @Test void sendsOneDefaultReceiverLoadWithFreshUrlMimeAndTitle() {
        executor.execute(route, tv);
        var action = ArgumentCaptor.forClass(Action.class);
        verify(commands).execute(eq("tv"), action.capture());
        var cast = (Action.CastLoad) action.getValue();
        assertThat(cast.receiverAppId()).isEqualTo("CC1AD845");
        assertThat(cast.load()).containsEntry("autoplay", true);
        @SuppressWarnings("unchecked") var payload = (Map<String, Object>) cast.load().get("media");
        assertThat(payload).containsEntry("contentUrl", "https://media.example/play?token=fresh-secret")
                .containsEntry("contentId", "https://media.example/play?token=fresh-secret")
                .containsEntry("contentType", "audio/aac")
                .containsEntry("metadata", Map.of("metadataType", 0, "title", "News"));
        verify(runner).resolve(fixture.definition, "single");
    }

    @Test void generatedCatalogPreviewAndPlayUseOnlyFreshTokenAtTheDevice() throws Exception {
        try (var server = new FakeWorkflowServer()) {
            server.respond("/catalog", 200, "{\"token\":\"old-secret\",\"items\":[{\"id\":\"news\",\"title\":\"News\"}]}");
            var draft = WorkflowFixtures.generated();
            var main = draft.calls().getFirst();
            draft = new WorkflowDraft(draft.name(), true, draft.mode(), draft.kind(),
                    List.of(new WorkflowDraft.Call("main", WorkflowDraft.CallScope.SHARED, server.url("/catalog").toString(),
                            List.of(), main.variables())), draft.listing(), null,
                    new WorkflowDraft.Cast(server.url("/media").toString() + "?id={A}&token={C}", "video/mp4"));
            var generated = new WorkflowIntegrationFixture(draft);
            var properties = new WorkflowProperties(true, true, java.time.Duration.ofSeconds(5),
                    java.time.Duration.ofSeconds(15), 4, 2097152, 3);
            try (var http = new WorkflowHttpClient(properties, new OutboundAddressPolicy(true, java.net.InetAddress::getAllByName))) {
                var realRunner = new WorkflowRunner(http, properties);
                var source = new WorkflowContentSource(generated.store, realRunner,
                        new WorkflowCatalogs(generated.store), preferences);
                var item = source.rail(ID).items().getFirst();
                var cast = new WorkflowCastRouteExecutor(generated.store, realRunner, devices, commands, preferences);
                when(devices.device("tv")).thenReturn(Optional.of(tv));
                var playback = new PlaybackService(devices, commands, new PlaybackPlanner(List.of(new WorkflowConfiguration().workflowCastStrategy())),
                        List.of(), List.of(cast));
                assertThat(source.item(item.id())).contains(item);
                assertThat(playback.plan(item, "tv")).isInstanceOf(WorkflowCastRoute.class);
                assertThat(playback.preview(item, "tv").routes()).hasSize(1);
                assertThat(server.count("/catalog")).isEqualTo(1);
                server.respond("/catalog", 200, "{\"token\":\"fresh-secret\",\"items\":[{\"id\":\"other\",\"title\":\"Other\"},{\"id\":\"news\",\"title\":\"Fresh News\"}]}");
                assertThat(playback.attempt(item, "tv", Set.of())).isInstanceOf(PlayAttempt.Played.class);
                var action = ArgumentCaptor.forClass(Action.class);
                verify(commands).execute(eq("tv"), action.capture());
                @SuppressWarnings("unchecked") var payload = (Map<String, Object>) ((Action.CastLoad) action.getValue()).load().get("media");
                assertThat(payload).containsEntry("contentUrl", server.url("/media") + "?id=news&token=fresh-secret");
                assertThat(payload.toString()).doesNotContain("old-secret");
                assertThat(payload).containsEntry("metadata", Map.of("metadataType", 0, "title", "Fresh News"));
                assertThat(server.count("/catalog")).isEqualTo(2);
                assertThat(server.count("/media")).isZero();
                // A subsequent user retry fetches again; a missing entry never sends another command.
                server.respond("/catalog", 200, "{\"token\":\"secret\",\"items\":[]}");
                assertThat(playback.attempt(item, "tv", Set.of())).isInstanceOf(PlayAttempt.Failed.class);
                verify(commands, times(1)).execute(any(), any());
            }
        }
    }

    @Test void disappearedPreciseNumericIdCannotCastItsRoundedNeighbor() {
        var generated = new WorkflowIntegrationFixture(true);
        var client = mock(WorkflowHttpClient.class);
        when(client.fetch(any(), any(), anyLong())).thenReturn(
                "{\"token\":\"old\",\"items\":[{\"id\":9007199254740992.0,\"title\":\"Selected\"}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                "{\"token\":\"fresh\",\"items\":[{\"id\":9007199254740993.0,\"title\":\"Other\"}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var realRunner = new WorkflowRunner(client, PROPS);
        var source = new WorkflowContentSource(generated.store, realRunner, new WorkflowCatalogs(generated.store), preferences);
        var item = source.rail(ID).items().getFirst();
        var cast = new WorkflowCastRouteExecutor(generated.store, realRunner, devices, commands, preferences);
        when(devices.device("tv")).thenReturn(Optional.of(tv));
        var playback = new PlaybackService(devices, commands, new PlaybackPlanner(List.of(new WorkflowConfiguration().workflowCastStrategy())), List.of(), List.of(cast));
        assertThat(playback.attempt(item, "tv", Set.of())).isInstanceOf(PlayAttempt.Failed.class);
        verify(commands, never()).execute(any(), any());
        verify(client, never()).checkMedia(any(), any(), anyLong());
    }

    /** Three slow workflows refresh together, as after a start, and hold every slot of the refreshes. */
    @Test void aPlayGoesThroughWhileSlowRefreshesHoldEverySlotOfTheirs() throws Exception {
        var stalled = new CountDownLatch(8);
        var release = new CountDownLatch(1);
        // Longer than the test takes: no stalled call gives its slot back by itself.
        var properties = new WorkflowProperties(true, true, Duration.ofSeconds(5), Duration.ofSeconds(60), 8, 2_097_152, 3);
        try (var server = new FakeWorkflowServer(); var http = loopbackClient(properties);
             var refreshes = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var realRunner = new WorkflowRunner(http, properties);
                var refreshing = Stream.of("/slow-1", "/slow-2", "/slow-3").map(slow -> {
                    server.respond(slow + "/list", 200, "{\"token\":\"t\",\"items\":[{\"id\":\"a\",\"title\":\"A\"},"
                            + "{\"id\":\"b\",\"title\":\"B\"},{\"id\":\"c\",\"title\":\"C\"}]}");
                    for (String entry : List.of("a", "b", "c")) {
                        server.block(slow + "/images/" + entry, true, stalled, release);
                    }
                    var definition = new WorkflowDefinition(WorkflowDefinition.SCHEMA_VERSION, ID, 1,
                            WorkflowFixtures.chain(server.url(slow)));
                    return refreshes.submit(() -> realRunner.catalog(definition));
                }).toList();
                assertThat(stalled.await(10, TimeUnit.SECONDS)).as("the refreshes hold all eight slots").isTrue();
                server.respond("/fast", 200, "{\"id\":\"news\",\"token\":\"fresh\"}");

                playing(server.url("/fast"), http, properties).execute(route, tv);

                verify(commands).execute(eq("tv"), any(Action.CastLoad.class));
                assertThat(refreshing).as("the slow refreshes still run").noneMatch(Future::isDone);
                release.countDown();
                for (var refresh : refreshing) assertThat(refresh.get(10, TimeUnit.SECONDS)).hasSize(3);
            } finally { release.countDown(); }
        }
    }

    @Test void aPlayThatFindsNoFreeSlotFailsAtOnceWithAReasonAndSendsNothing() throws Exception {
        var stalled = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var properties = new WorkflowProperties(true, true, Duration.ofSeconds(5), Duration.ofSeconds(60), 8, 1,
                2_097_152, 3, Duration.ofSeconds(60), Duration.ofSeconds(60));
        try (var server = new FakeWorkflowServer(); var http = loopbackClient(properties);
             var plays = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                server.block("/slow", true, stalled, release);
                server.respond("/fast", 200, "{\"id\":\"news\",\"token\":\"fresh\"}");
                var slow = playing(server.url("/slow"), http, properties);
                var fast = playing(server.url("/fast"), http, properties);
                var first = plays.submit(() -> catchThrowable(() -> slow.execute(route, tv)));
                assertThat(stalled.await(10, TimeUnit.SECONDS)).isTrue();

                var second = plays.submit(() -> catchThrowable(() -> fast.execute(route, tv)));

                assertThat(second.get(10, TimeUnit.SECONDS)).isInstanceOf(ActionFailedException.class)
                        .hasMessage("Call main: busy; try again later");
                assertThat(first).isNotDone();
                assertThat(server.count("/fast")).isZero();
                verify(commands, never()).execute(any(), any());
            } finally { release.countDown(); }
        }
    }

    private WorkflowCastRouteExecutor playing(URI source, WorkflowHttpClient http, WorkflowProperties properties) {
        return new WorkflowCastRouteExecutor(new WorkflowIntegrationFixture(WorkflowFixtures.single(source)).store,
                new WorkflowRunner(http, properties), devices, commands, preferences);
    }

    /** Every host resolves to 127.0.0.1: the fake server is reachable and media.example passes the address check. */
    private static WorkflowHttpClient loopbackClient(WorkflowProperties properties) {
        return new WorkflowHttpClient(properties, new OutboundAddressPolicy(true,
                host -> new java.net.InetAddress[]{java.net.InetAddress.ofLiteral("127.0.0.1")}));
    }

    @Test void wrongDeviceAndDisabledSourceNeverFetchOrSend() {
        when(devices.capabilities("tv")).thenReturn(Set.of(Capability.APP_LINK));
        assertThatThrownBy(() -> executor.execute(route, tv)).isInstanceOf(UnsupportedActionException.class);
        when(devices.capabilities("tv")).thenReturn(Set.of(Capability.CAST_RECEIVER));
        when(preferences.sourceEnabled("workflows")).thenReturn(false);
        assertThatThrownBy(() -> executor.execute(route, tv)).isInstanceOf(ActionFailedException.class);
        verifyNoInteractions(runner);
        verify(commands, never()).execute(any(), any());
    }

    @Test void staleDisabledAndDeletedWorkflowsNeverFetchOrSend() {
        fixture.store.update(ID, 1, fixture.definition.draft(), fixture.request);
        assertThatThrownBy(() -> executor.execute(route, tv)).isInstanceOf(ActionFailedException.class);
        fixture.store.setEnabled(ID, 2, false, fixture.request);
        var disabledRoute = new WorkflowCastRoute(ID, 3, "single");
        assertThatThrownBy(() -> executor.execute(disabledRoute, tv)).isInstanceOf(ActionFailedException.class);
        fixture.store.remove(ID, 3, fixture.request);
        assertThatThrownBy(() -> executor.execute(route, tv)).isInstanceOf(ActionFailedException.class);
        verifyNoInteractions(runner);
        verify(commands, never()).execute(any(), any());
    }

    @Test void fetchFailureBecomesFailedAttemptAndNeverSends() {
        when(runner.resolve(any(), any())).thenThrow(new WorkflowException(WorkflowException.Stage.FETCH, "request failed"));
        when(devices.device("tv")).thenReturn(Optional.of(tv));
        var service = new PlaybackService(devices, commands, new PlaybackPlanner(List.of(new WorkflowConfiguration().workflowCastStrategy())), List.of(), List.of(executor));
        var item = new ContentItem(ID, "workflows", ContentKind.VIDEO, "News", null, null,
                List.of(new WorkflowCastRef(ID, 1, "single")));
        assertThat(service.attempt(item, "tv", Set.of())).isInstanceOfSatisfying(PlayAttempt.Failed.class,
                failed -> assertThat(failed.cause()).hasMessageContaining("Fetch JSON"));
        verify(commands, never()).execute(any(), any());
    }

    @Test void editsDuringResolutionCancelDispatch() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(runner.resolve(any(), any())).thenAnswer(call -> {
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return media;
        });
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var play = workers.submit(() -> executor.execute(route, tv));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                fixture.store.update(ID, 1, fixture.definition.draft(), fixture.request);
            } finally { release.countDown(); }
            assertThatThrownBy(() -> play.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(ActionFailedException.class);
        }
        verify(commands, never()).execute(any(), any());
    }

    @Test void sourceDisabledDuringResolutionCancelsDispatch() {
        when(runner.resolve(any(), any())).thenAnswer(call -> {
            when(preferences.sourceEnabled("workflows")).thenReturn(false);
            return media;
        });
        assertThatThrownBy(() -> executor.execute(route, tv)).isInstanceOf(ActionFailedException.class)
                .hasCauseInstanceOf(WorkflowException.class);
        verify(commands, never()).execute(any(), any());
    }

    @Test void capabilityRemovedDuringResolutionCancelsDispatch() {
        when(runner.resolve(any(), any())).thenAnswer(call -> {
            when(devices.capabilities("tv")).thenReturn(Set.of(Capability.APP_LINK));
            return media;
        });
        assertThatThrownBy(() -> executor.execute(route, tv)).isInstanceOf(UnsupportedActionException.class);
        verify(commands, never()).execute(any(), any());
    }

    /** The log line says what kind of failure it was, although the receiver's own words may hold the media URL. */
    @Test void aReceiverFailureIsLoggedByItsKindsNotByTheReceiversWords() {
        doThrow(new ActionFailedException("TV refused to load the media: https://media.example/?token=CANARY-6d2e",
                new DeviceRefusedException("https://media.example/?token=CANARY-6d2e")))
                .when(commands).execute(any(), any());

        var failure = catchThrowable(() -> executor.execute(route, tv));

        assertThat(FailureText.of(failure)).isEqualTo("ActionFailedException (DeviceRefusedException):"
                + " Workflow: Cast receiver could not start playback");
    }

    @Test void receiverFailuresAreRedactedAndOfflineUnsupportedTypesArePreserved() {
        var refusal = new ActionFailedException("Receiver refused https://media.example/?token=secret-marker");
        doThrow(refusal).when(commands).execute(any(), any());
        // The refusal stays the cause, so the log can name what kind it was; only the message is shown.
        assertThatThrownBy(() -> executor.execute(route, tv)).isInstanceOf(ActionFailedException.class)
                .hasMessageNotContaining("secret-marker").hasMessageNotContaining("media.example")
                .cause().isSameAs(refusal);
        doThrow(new DeviceOfflineException("offline")).when(commands).execute(any(), any());
        assertThatThrownBy(() -> executor.execute(route, tv)).isInstanceOf(DeviceOfflineException.class);
        doThrow(new UnsupportedActionException("unsupported")).when(commands).execute(any(), any());
        assertThatThrownBy(() -> executor.execute(route, tv)).isInstanceOf(UnsupportedActionException.class);
    }

    @Test void anotherSourcesRouteIsRefusedWithoutFetchingOrSending() {
        DelegatedRoute other = new DelegatedRoute() {
            @Override public String source() { return "Other"; }
            @Override public String key() { return "other"; }
            @Override public String describe() { return "Other route"; }
        };

        assertThatThrownBy(() -> executor.execute(other, tv))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Not a workflow route");
        verifyNoInteractions(runner, commands);
    }

    @Test void aWorkflowRouteNamesItsSourceAndWhatItDoes() {
        assertThat(route.source()).isEqualTo("Workflows");
        assertThat(route.key()).isEqualTo(WorkflowCastRoute.ROUTE_KEY);
        assertThat(route.describe()).isEqualTo("Cast with the Default Media Receiver");
        assertThat(new WorkflowCastRef(ID, 1, "single").kindLabel()).isEqualTo("workflow Cast");
    }
}
