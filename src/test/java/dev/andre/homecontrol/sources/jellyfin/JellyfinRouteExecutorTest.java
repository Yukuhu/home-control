package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.ActionFailedException;
import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceCommands;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.RemoteKey;
import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.core.playback.DelegatedRoute;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.awaitility.Awaitility.await;

class JellyfinRouteExecutorTest {

    private final JellyfinSessions sessions = mock(JellyfinSessions.class);
    private final DeviceQueries devices = mock(DeviceQueries.class);
    private final DeviceCommands commands = mock(DeviceCommands.class);
    // Retry (1 s) intentionally outlasts the startup timeout (500 ms), as RETRY (2 s) outlasted the old 1 s timeout:
    // aLaunchThatNeverReachesJellyfinCannotUseAnOldSession relies on a single launch attempt before giving up.
    private final JellyfinRouteExecutor executor = new JellyfinRouteExecutor(sessions, devices, commands, Duration.ofMillis(500),
            Duration.ofSeconds(1), Duration.ofMillis(10));
    private final Device shield = new Device("shield", "Shield", DeviceKind.ANDROID_TV, "10.0.0.5",
            Map.of("androidtv", Map.of()), Instant.now());
    private final Device browser = new Device("browser", "Browser", DeviceKind.CAST, "10.0.0.6",
            Map.of(), Instant.now());
    private static final Action.OpenAppLink LAUNCH = new Action.OpenAppLink(URI.create("market://launch?id=org.jellyfin.androidtv"));
    private static final String NOT_READY = "Jellyfin did not become ready on Shield; check that the app is installed, "
            + "sign in on the TV, and link it under Setup → Jellyfin apps if needed";
    private final Device mac = new Device("mac", "Living Room Mac", DeviceKind.MAC, "10.0.0.9",
            Map.of("mac", Map.of()), Instant.now());
    private static final Action.OpenAppLink OPEN_ON_MAC = new Action.OpenAppLink(URI.create("mmc:jellyfin"));
    private static final DelegatedRoute ON_MAC = new JellyfinRoute.Web("item-1", 600L);
    private static final String MAC_NOT_READY = "Jellyfin on Living Room Mac was not ready in time. If it is still "
            + "signing in or loading, try again in a moment.";
    // For a Mac's plays that end in PlayNow: the production startup timeout, so the Mac's own 12 s, with the retry and
    // pause above. They end as soon as the session is found, so they are no slower, and a stalled runner has room.
    private final JellyfinRouteExecutor macExecutor = new JellyfinRouteExecutor(sessions, devices, commands,
            Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofMillis(10));

    private static DeviceState ready() {
        return DeviceState.initial().withStatus(DeviceStatus.CONNECTED).withPower(true)
                .withCurrentApp("org.jellyfin.androidtv");
    }

    private static DeviceState home() {
        return DeviceState.initial().withStatus(DeviceStatus.CONNECTED).withPower(true).withCurrentApp("home");
    }

    /** A Mac is played to with the bounded {@code PlayNow}; neither overload may be called. */
    private void verifyNoPlayNow() {
        verify(sessions, never()).playNow(anyString(), anyString(), anyLong());
        verify(sessions, never()).playNow(anyString(), anyString(), anyLong(), any(Duration.class));
    }

    private static JellyfinSession session(String id) {
        return new JellyfinSession(id, "jf-shield", "Shield", "Android TV", "10.0.0.5", Instant.now(), true);
    }

    /** The Android TV module is on, so the Shield runs Android apps, unless a test says otherwise. */
    @BeforeEach
    void androidTvIsOn() {
        given(devices.capabilities("shield")).willReturn(Set.of(Capability.REMOTE_KEYS, Capability.APP_LINK,
                Capability.ANDROID_APPS));
    }

    @Test
    // These production constants are the actual values; independently constructed durations are the expectations.
    @SuppressWarnings("java:S3415")
    void productionWaitsAreTwoSecondsBetweenCommandsAndAQuarterSecondPerStep() {
        assertThat(JellyfinRouteExecutor.RETRY).isEqualTo(Duration.ofSeconds(2));
        assertThat(JellyfinRouteExecutor.PAUSE_STEP).isEqualTo(Duration.ofMillis(250));
    }

    @Test
    void executesOnlySessionRoutes() {
        assertThat(executor.keys()).containsExactlyInAnyOrder("jellyfin-session", "jellyfin-app");
    }

    @Test
    void tellsTheSessionToPlay() {
        executor.execute(new JellyfinRoute.Session("s1", "item-1", 600L, "Web"), browser);

        verify(sessions).playNow("s1", "item-1", 600L);
        verifyNoInteractions(commands);
        verify(devices, never()).state(anyString());
    }

    /**
     * Android TV switched off: nothing can wake the device or launch Android's Jellyfin app, even when another adapter
     * of a merged device (webOS, Tizen) offers keys and app links, so the open session plays as is.
     */
    @Test
    void aDeviceWhoseAndroidTvModuleIsOffPlaysTheOpenSessionDirectly() {
        given(devices.capabilities("shield")).willReturn(Set.of(Capability.APP_LINK, Capability.REMOTE_KEYS));

        executor.execute(new JellyfinRoute.Session("s1", "item-1", 600L, "Android TV"), shield);

        verify(sessions).playNow("s1", "item-1", 600L);
        verify(commands, never()).execute(anyString(), any());
    }

    @Test
    void aClosedSessionOrUnreachableServerIsAFailedAction() {
        willThrow(new JellyfinException(ContentSourceException.Kind.NOT_FOUND, "The Jellyfin app on that device has closed its session"))
                .given(sessions).playNow("s1", "item-1", 600L);
        DelegatedRoute route = new JellyfinRoute.Session("s1", "item-1", 600L, "Web");

        assertThatThrownBy(() -> executor.execute(route, browser))
                .isInstanceOf(ActionFailedException.class)
                .hasMessage("Jellyfin could not start playback on Browser (The Jellyfin app on that device has closed its session)")
                .hasCauseInstanceOf(JellyfinException.class);
    }

    @Test
    void wakesShieldThenLaunchesJellyfinBeforePlayingTheFreshSession() {
        AtomicReference<DeviceState> state = new AtomicReference<>(ready().withPower(false).withCurrentApp("launcher"));
        given(devices.state("shield")).willAnswer(_ -> state.get());
        doAnswer(_ -> { state.set(state.get().withPower(true)); return null; })
                .when(commands).execute(eq("shield"), isA(Action.PressKey.class));
        doAnswer(_ -> { state.set(state.get().withCurrentApp("org.jellyfin.androidtv")); return null; })
                .when(commands).execute("shield", LAUNCH);
        given(sessions.sessionFor(shield)).willReturn(Optional.empty(), Optional.of(session("fresh")));

        executor.execute(new JellyfinRoute.Session("stale", "item-1", 600L, "Android TV"), shield);

        var order = inOrder(commands, sessions);
        order.verify(commands).execute(eq("shield"), argThat(action -> action instanceof Action.PressKey key && key.key() == RemoteKey.WAKEUP));
        order.verify(commands).execute("shield", LAUNCH);
        order.verify(sessions).playNow("fresh", "item-1", 600L);
        verify(sessions, never()).playNow(eq("stale"), anyString(), anyLong());
    }

    @Test
    void anAwakeShieldWithJellyfinClosedOnlyNeedsAnAppLaunch() {
        AtomicReference<DeviceState> state = new AtomicReference<>(ready().withCurrentApp("launcher"));
        given(devices.state("shield")).willAnswer(_ -> state.get());
        doAnswer(_ -> { state.set(ready()); return null; }).when(commands).execute("shield", LAUNCH);
        given(sessions.sessionFor(shield)).willReturn(Optional.of(session("fresh")));

        executor.execute(new JellyfinRoute.App("item-1", 0), shield);

        verify(commands).execute("shield", LAUNCH);
        verify(commands, never()).execute(eq("shield"), isA(Action.PressKey.class));
        verify(sessions).playNow("fresh", "item-1", 0);
    }

    @Test
    void anAlreadyReadyAppPlaysWithoutWakeOrLaunch() {
        given(devices.state("shield")).willReturn(ready());
        given(sessions.sessionFor(shield)).willReturn(Optional.of(session("fresh")));

        executor.execute(new JellyfinRoute.Session("old-preview", "item-1", 600L, "Android TV"), shield);

        verify(commands, never()).execute(anyString(), any());
        verify(sessions).playNow("fresh", "item-1", 600L);
    }

    @Test
    void aSleepingShieldWithJellyfinStillOpenOnlyNeedsWake() {
        AtomicReference<DeviceState> state = new AtomicReference<>(ready().withPower(false));
        given(devices.state("shield")).willAnswer(_ -> state.get());
        doAnswer(_ -> { state.set(ready()); return null; })
                .when(commands).execute(eq("shield"), isA(Action.PressKey.class));
        given(sessions.sessionFor(shield)).willReturn(Optional.of(session("fresh")));

        executor.execute(new JellyfinRoute.App("item-1", 600L), shield);

        verify(commands, never()).execute(eq("shield"), isA(Action.OpenAppLink.class));
        verify(sessions).playNow("fresh", "item-1", 600L);
    }

    @Test
    void aReconnectingShieldCanBecomeReadyDuringStartup() {
        given(devices.state("shield")).willReturn(DeviceState.initial(), ready());
        given(sessions.sessionFor(shield)).willReturn(Optional.of(session("fresh")));

        executor.execute(new JellyfinRoute.App("item-1", 0), shield);

        verify(sessions).playNow("fresh", "item-1", 0);
        verify(commands, never()).execute(anyString(), any());
    }

    @Test
    void retriesAnUnconfirmedLaunchAfterReconnectBeforePlaying() {
        AtomicReference<DeviceState> state = new AtomicReference<>(ready().withCurrentApp("launcher"));
        given(devices.state("shield")).willAnswer(_ -> {
            DeviceState observed = state.get();
            if (!observed.connected()) {
                state.set(observed.withStatus(DeviceStatus.CONNECTED));
            }
            return observed;
        });
        doAnswer(_ -> {
            state.set(state.get().withStatus(DeviceStatus.DISCONNECTED));
            return null;
        }).doAnswer(_ -> { state.set(ready()); return null; }).when(commands).execute("shield", LAUNCH);
        given(sessions.sessionFor(shield)).willReturn(Optional.of(session("fresh")));

        executor.execute(new JellyfinRoute.App("item-1", 600L), shield);

        verify(commands, times(2)).execute("shield", LAUNCH);
        verify(sessions).playNow("fresh", "item-1", 600L);
    }

    @Test
    void retriesLaunchWhenTheConnectionDropsDuringTheWrite() {
        AtomicReference<DeviceState> state = new AtomicReference<>(ready().withCurrentApp("launcher"));
        given(devices.state("shield")).willAnswer(_ -> state.get());
        doThrow(new DeviceOfflineException("connection dropped"))
                .doAnswer(_ -> { state.set(ready()); return null; }).when(commands).execute("shield", LAUNCH);
        given(sessions.sessionFor(shield)).willReturn(Optional.of(session("fresh")));

        executor.execute(new JellyfinRoute.App("item-1", 0), shield);

        verify(sessions).playNow("fresh", "item-1", 0);
    }

    @Test
    void retriesAnUnconfirmedLaunchEvenWhenNoDisconnectWasObserved() {
        AtomicReference<DeviceState> state = new AtomicReference<>(ready().withCurrentApp("launcher"));
        given(devices.state("shield")).willAnswer(_ -> state.get());
        doNothing().doAnswer(_ -> { state.set(ready()); return null; }).when(commands).execute("shield", LAUNCH);
        given(sessions.sessionFor(shield)).willReturn(Optional.of(session("fresh")));
        var startup = new JellyfinRouteExecutor(sessions, devices, commands, Duration.ofSeconds(4),
                Duration.ofMillis(100), Duration.ofMillis(10));

        startup.execute(new JellyfinRoute.App("item-1", 0), shield);

        verify(commands, times(2)).execute("shield", LAUNCH);
        verify(sessions).playNow("fresh", "item-1", 0);
    }

    @Test
    void aLaunchThatNeverReachesJellyfinCannotUseAnOldSession() {
        given(devices.state("shield")).willReturn(ready().withCurrentApp("launcher"));
        DelegatedRoute route = new JellyfinRoute.Session("stale", "item-1", 0, "Android TV");

        assertThatThrownBy(() -> executor.execute(route, shield))
                .isInstanceOf(ActionFailedException.class).hasMessageContaining("installed");

        verify(commands).execute("shield", LAUNCH);
        verifyNoInteractions(sessions);
    }

    @Test
    void aMissingSessionTimesOutWithoutSendingPlayback() {
        given(devices.state("shield")).willReturn(ready());
        given(sessions.sessionFor(shield)).willReturn(Optional.empty());
        DelegatedRoute route = new JellyfinRoute.App("item-1", 0);

        assertThatThrownBy(() -> executor.execute(route, shield))
                .isInstanceOf(ActionFailedException.class).hasMessageContaining("Jellyfin").hasMessageContaining("sign in");

        verify(sessions, never()).playNow(anyString(), anyString(), anyLong());
    }

    @Test
    void aFailedWakeNeverLaunchesOrPlays() {
        given(devices.state("shield")).willReturn(ready().withPower(false));
        DelegatedRoute route = new JellyfinRoute.App("item-1", 0);

        assertThatThrownBy(() -> executor.execute(route, shield))
                .isInstanceOf(ActionFailedException.class).hasMessageContaining("wake");

        verify(commands, never()).execute(eq("shield"), isA(Action.OpenAppLink.class));
        verifyNoInteractions(sessions);
    }

    @Test
    void anOfflineDeviceDoesNotReceiveCommands() {
        given(devices.state("shield")).willReturn(DeviceState.initial());
        DelegatedRoute route = new JellyfinRoute.App("item-1", 0);

        assertThatThrownBy(() -> executor.execute(route, shield))
                .isInstanceOf(DeviceOfflineException.class).hasMessageContaining("connect");

        verify(commands, never()).execute(anyString(), any());
        verifyNoInteractions(sessions);
    }

    /** Android TV's reasons, word for word: the launch recipe of other devices must not change them. */
    @Test
    void androidTvsStartupFailuresSayExactlyThis() {
        DelegatedRoute route = new JellyfinRoute.App("item-1", 0);

        given(devices.state("shield")).willReturn(DeviceState.initial());
        assertThatThrownBy(() -> executor.execute(route, shield)).isInstanceOf(DeviceOfflineException.class)
                .hasMessage("Shield did not connect; check that the Shield is reachable and paired");

        given(devices.state("shield")).willReturn(DeviceState.unpaired());
        assertThatThrownBy(() -> executor.execute(route, shield)).isInstanceOf(DeviceOfflineException.class)
                .hasMessage("Shield must be paired again before Jellyfin can start");

        given(devices.state("shield")).willReturn(ready().withPower(false));
        assertThatThrownBy(() -> executor.execute(route, shield)).isInstanceOf(ActionFailedException.class)
                .hasMessage("Shield did not wake up in time");

        // Connected, then gone until the time ran out: Android TV names no lost connection, so its display, reported
        // off, says why.
        given(devices.state("shield")).willReturn(ready().withCurrentApp("launcher"), DeviceState.initial());
        assertThatThrownBy(() -> executor.execute(route, shield)).isInstanceOf(ActionFailedException.class)
                .hasMessage("Shield did not wake up in time");

        given(devices.state("shield")).willReturn(ready().withCurrentApp("launcher"));
        assertThatThrownBy(() -> executor.execute(route, shield)).isInstanceOf(ActionFailedException.class)
                .hasMessage(NOT_READY + " (waiting for Jellyfin foreground app)");

        // The loop or the lookup may be the one that runs out of time; the lookup names no stage.
        given(devices.state("shield")).willReturn(ready());
        given(sessions.sessionFor(shield)).willReturn(Optional.empty());
        assertThatThrownBy(() -> executor.execute(route, shield)).isInstanceOf(ActionFailedException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .isIn(NOT_READY, NOT_READY + " (waiting for controllable Jellyfin session)"));
    }

    @Test
    void aStalledSessionLookupCannotOutliveTheStartupDeadlineOrPlayLater() throws Exception {
        given(devices.state("shield")).willReturn(ready());
        CountDownLatch cancelled = new CountDownLatch(1);
        CountDownLatch releaseLookup = new CountDownLatch(1);
        given(sessions.sessionFor(shield)).willAnswer(_ -> {
            try {
                releaseLookup.await();
            } catch (InterruptedException _) {
                cancelled.countDown();
                Thread.currentThread().interrupt();
            }
            return Optional.of(session("late"));
        });
        var bounded = new JellyfinRouteExecutor(sessions, devices, commands, Duration.ofMillis(100),
                Duration.ofMillis(100), Duration.ofMillis(10));
        DelegatedRoute route = new JellyfinRoute.App("item-1", 0);

        try {
            assertTimeout(Duration.ofSeconds(1), () ->
                    assertThatThrownBy(() -> bounded.execute(route, shield))
                            .isInstanceOf(ActionFailedException.class).hasMessageContaining("ready"));

            assertThat(cancelled.await(1, TimeUnit.SECONDS)).isTrue();
            verify(sessions, never()).playNow(anyString(), anyString(), anyLong());
        } finally {
            releaseLookup.countDown();
        }
    }

    @Test
    void interruptionStopsStartupWithoutPlayback() {
        given(devices.state("shield")).willReturn(ready());
        given(sessions.sessionFor(shield)).willReturn(Optional.empty());
        DelegatedRoute route = new JellyfinRoute.App("item-1", 0);
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> executor.execute(route, shield))
                    .isInstanceOf(ActionFailedException.class).hasMessageContaining("interrupted");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verify(sessions, never()).playNow(anyString(), anyString(), anyLong());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void theStartupTimeoutMustBePositive() {
        for (Duration timeout : new Duration[] {Duration.ZERO, Duration.ofMillis(-1)}) {
            assertThatThrownBy(() -> new JellyfinRouteExecutor(sessions, devices, commands, timeout))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Jellyfin startup timeout must be positive");
        }
    }

    @Test
    void anotherSourcesRouteIsAFailedAction() {
        DelegatedRoute other = new DelegatedRoute() {
            @Override public String source() { return "Other"; }
            @Override public String key() { return "other"; }
            @Override public String describe() { return "Other route"; }
        };

        assertThatThrownBy(() -> executor.execute(other, browser))
                .isInstanceOf(ActionFailedException.class)
                .hasMessage("Jellyfin could not start playback on Browser (Not a Jellyfin route)");
        verifyNoInteractions(sessions, commands);
    }

    @Test
    void aSessionLookupTheServerRefusesIsAFailedAction() {
        given(devices.state("shield")).willReturn(ready());
        given(sessions.sessionFor(shield)).willThrow(new JellyfinException(ContentSourceException.Kind.UNAUTHORIZED,
                "Jellyfin rejected the API key"));
        DelegatedRoute route = new JellyfinRoute.App("item-1", 0);

        assertThatThrownBy(() -> executor.execute(route, shield))
                .isInstanceOf(ActionFailedException.class)
                .hasMessage("Jellyfin could not start playback on Shield (Jellyfin rejected the API key)");
        verify(sessions, never()).playNow(anyString(), anyString(), anyLong());
    }

    @Test
    void aSessionLookupThatFailsUnexpectedlySaysItCouldNotCheckTheApp() {
        given(devices.state("shield")).willReturn(ready());
        given(sessions.sessionFor(shield)).willAnswer(_ -> {
            throw new IOException("stream closed");
        });
        DelegatedRoute route = new JellyfinRoute.App("item-1", 0);

        assertThatThrownBy(() -> executor.execute(route, shield))
                .isInstanceOf(ActionFailedException.class)
                .hasMessage("Could not check the Jellyfin app on Shield");
        verify(sessions, never()).playNow(anyString(), anyString(), anyLong());
    }

    @Test
    void anInterruptWhileWaitingForTheDeviceStopsStartup() throws Exception {
        given(devices.state("shield")).willReturn(DeviceState.initial());
        var patient = new JellyfinRouteExecutor(sessions, devices, commands, Duration.ofSeconds(30),
                Duration.ofSeconds(1), Duration.ofSeconds(10));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread starting = Thread.ofPlatform().start(() -> {
            try {
                patient.execute(new JellyfinRoute.App("item-1", 0), shield);
            } catch (RuntimeException e) {
                failure.set(e);
            }
        });
        await().until(() -> starting.getState() == Thread.State.TIMED_WAITING);

        starting.interrupt();
        starting.join(5000);

        assertThat(failure.get()).isInstanceOf(ActionFailedException.class).hasMessage("Jellyfin startup was interrupted");
        verifyNoInteractions(sessions);
    }

    @Test
    void anInterruptWhileLookingForTheSessionStopsStartup() throws Exception {
        given(devices.state("shield")).willReturn(ready());
        CountDownLatch looking = new CountDownLatch(1);
        CountDownLatch releaseLookup = new CountDownLatch(1);
        given(sessions.sessionFor(shield)).willAnswer(_ -> {
            looking.countDown();
            releaseLookup.await(10, TimeUnit.SECONDS);
            return Optional.of(session("late"));
        });
        var patient = new JellyfinRouteExecutor(sessions, devices, commands, Duration.ofSeconds(30),
                Duration.ofSeconds(1), Duration.ofMillis(10));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread starting = Thread.ofPlatform().start(() -> {
            try {
                patient.execute(new JellyfinRoute.App("item-1", 0), shield);
            } catch (RuntimeException e) {
                failure.set(e);
            }
        });
        try {
            assertThat(looking.await(5, TimeUnit.SECONDS)).isTrue();
            await().until(() -> starting.getState() == Thread.State.TIMED_WAITING);

            starting.interrupt();
            starting.join(5000);

            assertThat(failure.get()).isInstanceOf(ActionFailedException.class)
                    .hasMessage("Jellyfin startup was interrupted");
            verify(sessions, never()).playNow(anyString(), anyString(), anyLong());
        } finally {
            releaseLookup.countDown();
        }
    }

    @Test
    // These production constants are the actual values; independently constructed durations are the expectations.
    @SuppressWarnings("java:S3415")
    void aMacsTimesAreTwelveSecondsAndTwoMoreForPlayNow() {
        assertThat(JellyfinRouteExecutor.WEB_STARTUP).isEqualTo(Duration.ofSeconds(12));
        assertThat(JellyfinRouteExecutor.WEB_PLAY_MARGIN).isEqualTo(Duration.ofSeconds(2));
    }

    @Test
    void aMacWithAnOpenSessionIsPlayedToAtOnce() {
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.of(session("open")));

        macExecutor.execute(ON_MAC, mac);

        verify(sessions).playNow(eq("open"), eq("item-1"), eq(600L), any(Duration.class));
        verifyNoInteractions(commands);
        verify(devices, never()).state(anyString());
    }

    @Test
    void aMacWithoutASessionIsOpenedThenPlayedTo() {
        AtomicReference<DeviceState> state = new AtomicReference<>(home());
        given(devices.state("mac")).willAnswer(_ -> state.get());
        doAnswer(_ -> { state.set(state.get().withCurrentApp("jellyfin")); return null; })
                .when(commands).execute("mac", OPEN_ON_MAC);
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.empty(), Optional.empty(), Optional.of(session("fresh")));

        macExecutor.execute(ON_MAC, mac);

        var order = inOrder(commands, sessions);
        order.verify(commands).execute("mac", OPEN_ON_MAC);
        order.verify(sessions).playNow(eq("fresh"), eq("item-1"), eq(600L), any(Duration.class));
        verify(commands, never()).execute(eq("mac"), isA(Action.PressKey.class));
        verify(commands, never()).execute(anyString(), eq(LAUNCH));
    }

    @Test
    void anotherJellyfinClientOnTheMacIsNotTakenForItsSession() {
        AtomicReference<DeviceState> state = new AtomicReference<>(home());
        given(devices.state("mac")).willAnswer(_ -> state.get());
        doAnswer(_ -> { state.set(state.get().withCurrentApp("jellyfin")); return null; })
                .when(commands).execute("mac", OPEN_ON_MAC);
        // Matched by the Mac's address or name, such as a browser tab on it, before the Mac linked its own session.
        given(sessions.sessionFor(mac)).willReturn(Optional.of(session("browser-tab")));
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.empty(), Optional.of(session("fresh")));

        macExecutor.execute(ON_MAC, mac);

        var order = inOrder(commands, sessions);
        order.verify(commands).execute("mac", OPEN_ON_MAC);
        order.verify(sessions).playNow(eq("fresh"), eq("item-1"), eq(600L), any(Duration.class));
        verify(sessions, never()).sessionFor(mac);
        verify(sessions, never()).playNow(eq("browser-tab"), anyString(), anyLong(), any(Duration.class));
    }

    @Test
    void aSleepingMacIsWokenBeforeTheLink() {
        AtomicReference<DeviceState> state = new AtomicReference<>(home().withPower(false));
        given(devices.state("mac")).willAnswer(_ -> state.get());
        doAnswer(_ -> { state.set(state.get().withPower(true)); return null; })
                .when(commands).execute(eq("mac"), isA(Action.PressKey.class));
        doAnswer(_ -> { state.set(state.get().withCurrentApp("jellyfin")); return null; })
                .when(commands).execute("mac", OPEN_ON_MAC);
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.empty(), Optional.empty(), Optional.of(session("fresh")));

        macExecutor.execute(ON_MAC, mac);

        var order = inOrder(commands, sessions);
        order.verify(commands).execute(eq("mac"),
                argThat(action -> action instanceof Action.PressKey key && key.key() == RemoteKey.WAKEUP));
        order.verify(commands).execute("mac", OPEN_ON_MAC);
        order.verify(sessions).playNow(eq("fresh"), eq("item-1"), eq(600L), any(Duration.class));
    }

    /** The link is what starts the Mac's sign-in, so a Jellyfin already in front still gets it, once. */
    @Test
    void theLinkGoesOnceEvenWhenJellyfinIsAlreadyInFront() {
        given(devices.state("mac")).willReturn(home().withCurrentApp("jellyfin"));
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.empty(), Optional.empty(), Optional.of(session("fresh")));

        macExecutor.execute(ON_MAC, mac);

        verify(commands, times(1)).execute("mac", OPEN_ON_MAC);
        var order = inOrder(commands, sessions);
        order.verify(commands).execute("mac", OPEN_ON_MAC);
        order.verify(sessions).playNow(eq("fresh"), eq("item-1"), eq(600L), any(Duration.class));
    }

    @Test
    void theLinkIsSentAgainWhileJellyfinIsNotInFront() {
        given(devices.state("mac")).willReturn(home());
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.empty());
        var retrying = new JellyfinRouteExecutor(sessions, devices, commands, Duration.ofMillis(500),
                Duration.ofMillis(50), Duration.ofMillis(10));

        assertThatThrownBy(() -> retrying.execute(ON_MAC, mac))
                .isInstanceOf(ActionFailedException.class)
                .hasMessage("Jellyfin did not open on Living Room Mac");

        verify(commands, atLeast(2)).execute("mac", OPEN_ON_MAC);
        verifyNoPlayNow();
    }

    /**
     * A session Jellyfin lists is not enough: until the Mac reports Jellyfin in front, it is not asked about one again,
     * as Android TV's {@code aLaunchThatNeverReachesJellyfinCannotUseAnOldSession} is not asked at all.
     */
    @Test
    void aSessionListedWhileJellyfinIsNotInFrontIsNotPlayedTo() {
        given(devices.state("mac")).willReturn(home());
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.empty(), Optional.of(session("fresh")));

        assertThatThrownBy(() -> executor.execute(ON_MAC, mac))
                .isInstanceOf(ActionFailedException.class)
                .hasMessage("Jellyfin did not open on Living Room Mac");

        verify(commands).execute("mac", OPEN_ON_MAC);
        verifyNoPlayNow();
        verify(sessions, times(1)).linkedSessionFor(mac);
    }

    @Test
    void aMacThatConnectsDuringTheWaitIsOpenedAndPlayedTo() {
        given(devices.state("mac")).willReturn(DeviceState.initial(), DeviceState.initial(), home(),
                home().withCurrentApp("jellyfin"));
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.empty(), Optional.of(session("fresh")));

        macExecutor.execute(ON_MAC, mac);

        var order = inOrder(commands, sessions);
        order.verify(commands).execute("mac", OPEN_ON_MAC);
        order.verify(sessions).playNow(eq("fresh"), eq("item-1"), eq(600L), any(Duration.class));
    }

    @Test
    void aMacWhoseConnectionDropsAsTheLinkIsSentIsSentItAgain() {
        AtomicReference<DeviceState> state = new AtomicReference<>(home());
        given(devices.state("mac")).willAnswer(_ -> state.get());
        doThrow(new DeviceOfflineException("connection dropped"))
                .doAnswer(_ -> { state.set(state.get().withCurrentApp("jellyfin")); return null; })
                .when(commands).execute("mac", OPEN_ON_MAC);
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.empty(), Optional.of(session("fresh")));

        macExecutor.execute(ON_MAC, mac);

        verify(commands, times(2)).execute("mac", OPEN_ON_MAC);
        verify(sessions).playNow(eq("fresh"), eq("item-1"), eq(600L), any(Duration.class));
    }

    /** A Mac's reasons, word for word, written for a Mac and short enough for the TV's 200 characters. */
    @Test
    void aMacsStartupFailuresSayExactlyThis() {
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.empty());

        given(devices.state("mac")).willReturn(DeviceState.initial());
        assertThatThrownBy(() -> executor.execute(ON_MAC, mac)).isInstanceOf(DeviceOfflineException.class)
                .hasMessage("Living Room Mac did not connect; check that it is switched on and paired")
                .satisfies(e -> assertThat(e.getMessage()).hasSizeLessThanOrEqualTo(200));

        given(devices.state("mac")).willReturn(DeviceState.unpaired());
        assertThatThrownBy(() -> executor.execute(ON_MAC, mac)).isInstanceOf(DeviceOfflineException.class)
                .hasMessage("Living Room Mac must be paired again before Jellyfin can start")
                .satisfies(e -> assertThat(e.getMessage()).hasSizeLessThanOrEqualTo(200));

        given(devices.state("mac")).willReturn(home().withPower(false));
        assertThatThrownBy(() -> executor.execute(ON_MAC, mac)).isInstanceOf(ActionFailedException.class)
                .hasMessage("Living Room Mac did not wake up in time")
                .satisfies(e -> assertThat(e.getMessage()).hasSizeLessThanOrEqualTo(200));

        given(devices.state("mac")).willReturn(home());
        assertThatThrownBy(() -> executor.execute(ON_MAC, mac)).isInstanceOf(ActionFailedException.class)
                .hasMessage("Jellyfin did not open on Living Room Mac")
                .satisfies(e -> assertThat(e.getMessage()).hasSizeLessThanOrEqualTo(200));

        // The loop or the lookup may be the one that runs out of time; both say the same.
        given(devices.state("mac")).willReturn(home().withCurrentApp("jellyfin"));
        assertThatThrownBy(() -> executor.execute(ON_MAC, mac)).isInstanceOf(ActionFailedException.class)
                .hasMessage(MAC_NOT_READY)
                .satisfies(e -> assertThat(e.getMessage()).hasSizeLessThanOrEqualTo(200));

        // Connected and sent the link, then gone until the time ran out, in the state a Mac reports when it is gone.
        given(devices.state("mac")).willReturn(home(),
                home().withStatus(DeviceStatus.DISCONNECTED).withPower(false).withCurrentApp(null));
        assertThatThrownBy(() -> executor.execute(ON_MAC, mac)).isInstanceOf(DeviceOfflineException.class)
                .hasMessage("Living Room Mac lost its connection to Home Control")
                .satisfies(e -> assertThat(e.getMessage()).hasSizeLessThanOrEqualTo(200));

        // Still reported connected, but no link could be sent until the time ran out: the stage says the same. One
        // attempt, which fails at once, then a pause to the time: a link still being sent at the time would end at the
        // stage before.
        var oneAttempt = new JellyfinRouteExecutor(sessions, devices, commands, Duration.ofMillis(500),
                Duration.ofSeconds(1), Duration.ofSeconds(1));
        given(devices.state("mac")).willReturn(home());
        doThrow(new DeviceOfflineException("connection dropped")).when(commands).execute("mac", OPEN_ON_MAC);
        assertThatThrownBy(() -> oneAttempt.execute(ON_MAC, mac)).isInstanceOf(ActionFailedException.class)
                .hasMessage("Living Room Mac lost its connection to Home Control")
                .satisfies(e -> assertThat(e.getMessage()).hasSizeLessThanOrEqualTo(200));

        verifyNoPlayNow();
    }

    @Test
    void aSessionAMacOpensAfterTheTimeIsNotPlayedTo() throws Exception {
        given(devices.state("mac")).willReturn(home().withCurrentApp("jellyfin"));
        CountDownLatch cancelled = new CountDownLatch(1);
        CountDownLatch releaseLookup = new CountDownLatch(1);
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.empty()).willAnswer(_ -> {
            try {
                releaseLookup.await();
            } catch (InterruptedException _) {
                cancelled.countDown();
                Thread.currentThread().interrupt();
            }
            return Optional.of(session("late"));
        });

        try {
            assertTimeout(Duration.ofSeconds(2), () ->
                    assertThatThrownBy(() -> executor.execute(ON_MAC, mac)).isInstanceOf(ActionFailedException.class));

            assertThat(cancelled.await(1, TimeUnit.SECONDS)).isTrue();
            verify(commands).execute("mac", OPEN_ON_MAC);
            verifyNoPlayNow();
        } finally {
            releaseLookup.countDown();
        }
    }

    /**
     * A link still being sent when the time runs out, held up by a stalled connection or by other messages to the Mac,
     * does not hold the answer: it is given up at the time, its thread interrupted, and the play fails at the stage it
     * was at.
     */
    @Test
    void aMacsLinkStillBeingSentWhenTheTimeRunsOutIsGivenUp() throws Exception {
        given(devices.state("mac")).willReturn(home());
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.empty());
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch givenUp = new CountDownLatch(1);
        AtomicReference<Thread> sender = new AtomicReference<>();
        doAnswer(_ -> awaitUntilGivenUp(sender, release, givenUp)).when(commands).execute("mac", OPEN_ON_MAC);

        try {
            assertTimeout(Duration.ofSeconds(2), () -> assertThatThrownBy(() -> executor.execute(ON_MAC, mac))
                    .isInstanceOf(ActionFailedException.class)
                    .hasMessage("Jellyfin did not open on Living Room Mac"));

            assertThat(givenUp.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(sender.get()).isNotEqualTo(Thread.currentThread());
            verify(commands).execute("mac", OPEN_ON_MAC);
            verifyNoPlayNow();
        } finally {
            release.countDown();
        }
    }

    @Test
    void aMacsWakeStillBeingSentWhenTheTimeRunsOutIsGivenUp() throws Exception {
        given(devices.state("mac")).willReturn(home().withPower(false));
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.empty());
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch givenUp = new CountDownLatch(1);
        AtomicReference<Thread> sender = new AtomicReference<>();
        doAnswer(_ -> awaitUntilGivenUp(sender, release, givenUp))
                .when(commands).execute(eq("mac"), isA(Action.PressKey.class));

        try {
            assertTimeout(Duration.ofSeconds(2), () -> assertThatThrownBy(() -> executor.execute(ON_MAC, mac))
                    .isInstanceOf(ActionFailedException.class)
                    .hasMessage("Living Room Mac did not wake up in time"));

            assertThat(givenUp.await(1, TimeUnit.SECONDS)).isTrue();
            verify(commands, never()).execute("mac", OPEN_ON_MAC);
            verifyNoPlayNow();
        } finally {
            release.countDown();
        }
    }

    /**
     * A Mac's link that takes a while to go out is waited for until the time, not for a shorter wait such as a pause
     * step or the time to the next link: once it is out, Jellyfin opens and is played to, and the link's thread was
     * never interrupted.
     */
    @Test
    void aMacsLinkThatTakesAWhileButGoesOutInTimeIsWaitedFor() {
        var quickRetry = new JellyfinRouteExecutor(sessions, devices, commands, Duration.ofSeconds(30),
                Duration.ofMillis(100), Duration.ofMillis(10));
        AtomicReference<DeviceState> state = new AtomicReference<>(home());
        given(devices.state("mac")).willAnswer(_ -> state.get());
        AtomicReference<Boolean> interrupted = new AtomicReference<>();
        doAnswer(_ -> {
            interrupted.set(slowSend());
            state.set(state.get().withCurrentApp("jellyfin"));
            return null;
        }).when(commands).execute("mac", OPEN_ON_MAC);
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.empty(), Optional.of(session("fresh")));

        quickRetry.execute(ON_MAC, mac);

        verify(commands).execute("mac", OPEN_ON_MAC);
        assertThat(interrupted.get()).isFalse();
        verify(sessions).playNow(eq("fresh"), eq("item-1"), eq(600L), any(Duration.class));
    }

    /**
     * Takes 300 ms: more than a pause step and the quick retry, less than the time. Says whether it was interrupted
     * meanwhile.
     */
    // A send that takes time is what the test is about.
    @SuppressWarnings("java:S2925")
    private static boolean slowSend() {
        try {
            Thread.sleep(300);
            return Thread.currentThread().isInterrupted();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return true;
        }
    }

    /** A Mac's command that goes out in time is waited for, its failures included, as on the caller's thread. */
    @Test
    void aMacsCommandThatTheMacRefusesEndsThePlay() {
        given(devices.state("mac")).willReturn(home());
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.empty());
        doThrow(new ActionFailedException("Living Room Mac refused to open a link: no"))
                .when(commands).execute("mac", OPEN_ON_MAC);

        assertThatThrownBy(() -> macExecutor.execute(ON_MAC, mac)).isInstanceOf(ActionFailedException.class)
                .hasMessage("Living Room Mac refused to open a link: no");
        verify(commands).execute("mac", OPEN_ON_MAC);
        verifyNoPlayNow();
    }

    /** Android TV's wake and launch are sent on the caller's thread and waited for, as before the Mac. */
    @Test
    void androidTvsCommandsAreSentOnTheCallersThread() {
        AtomicReference<DeviceState> state = new AtomicReference<>(ready().withPower(false).withCurrentApp("launcher"));
        given(devices.state("shield")).willAnswer(_ -> state.get());
        List<Thread> senders = new ArrayList<>();
        doAnswer(_ -> {
            senders.add(Thread.currentThread());
            state.set(state.get().withPower(true));
            return null;
        }).when(commands).execute(eq("shield"), isA(Action.PressKey.class));
        doAnswer(_ -> {
            senders.add(Thread.currentThread());
            state.set(ready());
            return null;
        }).when(commands).execute("shield", LAUNCH);
        given(sessions.sessionFor(shield)).willReturn(Optional.of(session("fresh")));

        executor.execute(new JellyfinRoute.App("item-1", 0), shield);

        assertThat(senders).containsExactly(Thread.currentThread(), Thread.currentThread());
        verify(sessions).playNow("fresh", "item-1", 0);
    }

    /** Holds a command until {@code release}; counts {@code givenUp} down when its thread is interrupted first. */
    private static Object awaitUntilGivenUp(AtomicReference<Thread> sender, CountDownLatch release,
                                            CountDownLatch givenUp) {
        sender.set(Thread.currentThread());
        try {
            release.await();
        } catch (InterruptedException _) {
            givenUp.countDown();
            Thread.currentThread().interrupt();
        }
        return null;
    }

    @Test
    void aFirstQuestionJellyfinRefusesSendsTheMacNothing() {
        given(sessions.linkedSessionFor(mac)).willThrow(new JellyfinException(ContentSourceException.Kind.UNREACHABLE,
                "Jellyfin is unreachable"));

        assertThatThrownBy(() -> executor.execute(ON_MAC, mac))
                .isInstanceOf(ActionFailedException.class)
                .hasMessage("Jellyfin could not start playback on Living Room Mac (Jellyfin is unreachable)");
        verifyNoInteractions(commands);
        verify(devices, never()).state(anyString());
        verifyNoPlayNow();
    }

    @Test
    void aFirstQuestionJellyfinLeavesUnansweredEndsAtTheTime() {
        CountDownLatch releaseLookup = new CountDownLatch(1);
        given(sessions.linkedSessionFor(mac)).willAnswer(_ -> {
            releaseLookup.await();
            return Optional.of(session("late"));
        });
        var bounded = new JellyfinRouteExecutor(sessions, devices, commands, Duration.ofMillis(100),
                Duration.ofMillis(100), Duration.ofMillis(10));

        try {
            assertTimeout(Duration.ofSeconds(1), () ->
                    assertThatThrownBy(() -> bounded.execute(ON_MAC, mac))
                            .isInstanceOf(ActionFailedException.class).hasMessage("Jellyfin did not answer in time"));

            verifyNoInteractions(commands);
            verifyNoPlayNow();
        } finally {
            releaseLookup.countDown();
        }
    }

    /** Also with a session open: an answer that comes with the interrupt is not played to. */
    @Test
    void anInterruptStopsAMacsStartupWithoutPlayback() {
        given(devices.state("mac")).willReturn(home());
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.empty());
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> executor.execute(ON_MAC, mac))
                    .isInstanceOf(ActionFailedException.class).hasMessageContaining("interrupted");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();

            given(sessions.linkedSessionFor(mac)).willReturn(Optional.of(session("open")));
            assertThatThrownBy(() -> executor.execute(ON_MAC, mac))
                    .isInstanceOf(ActionFailedException.class).hasMessageContaining("interrupted");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verifyNoPlayNow();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void playNowForAMacGetsWhatIsLeftOfItsTimeAndTwoSecondsMore() {
        macSessionFoundAfterATenthOfASecond();
        ArgumentCaptor<Duration> within = ArgumentCaptor.forClass(Duration.class);

        executor.execute(ON_MAC, mac);

        verify(sessions).playNow(eq("open"), eq("item-1"), eq(600L), within.capture());
        assertThat(within.getValue()).isGreaterThan(Duration.ofSeconds(2)).isLessThanOrEqualTo(Duration.ofMillis(2400));
    }

    @Test
    void aMacsTimeIsTwelveSecondsWhenTheStartupTimeoutIsLonger() {
        macSessionFoundAfterATenthOfASecond();
        var patient = new JellyfinRouteExecutor(sessions, devices, commands, Duration.ofSeconds(30),
                Duration.ofSeconds(1), Duration.ofMillis(10));
        ArgumentCaptor<Duration> within = ArgumentCaptor.forClass(Duration.class);

        patient.execute(ON_MAC, mac);

        verify(sessions).playNow(eq("open"), eq("item-1"), eq(600L), within.capture());
        assertThat(within.getValue()).isGreaterThan(Duration.ofSeconds(13))
                .isLessThanOrEqualTo(Duration.ofMillis(13_900));
    }

    /** The Mac's session is open, and Jellyfin takes 100 ms to say so: less than the whole time is left after it. */
    // The lookup's own time is what PlayNow's time is measured against, so it must take some.
    @SuppressWarnings("java:S2925")
    private void macSessionFoundAfterATenthOfASecond() {
        given(sessions.linkedSessionFor(mac)).willAnswer(_ -> {
            Thread.sleep(100);
            return Optional.of(session("open"));
        });
    }

    @Test
    void anAndroidTvIsNeverSentTheMacsLink() {
        AtomicReference<DeviceState> state = new AtomicReference<>(ready().withPower(false).withCurrentApp("launcher"));
        given(devices.state("shield")).willAnswer(_ -> state.get());
        doAnswer(_ -> { state.set(state.get().withPower(true)); return null; })
                .when(commands).execute(eq("shield"), isA(Action.PressKey.class));
        doAnswer(_ -> { state.set(state.get().withCurrentApp("org.jellyfin.androidtv")); return null; })
                .when(commands).execute("shield", LAUNCH);
        given(sessions.sessionFor(shield)).willReturn(Optional.empty(), Optional.of(session("fresh")));

        executor.execute(new JellyfinRoute.Session("stale", "item-1", 600L, "Android TV"), shield);

        verify(commands, never()).execute(anyString(), eq(OPEN_ON_MAC));
        verify(sessions).playNow("fresh", "item-1", 600L);
        verify(sessions, never()).playNow(anyString(), anyString(), anyLong(), any(Duration.class));
    }

    /**
     * One line at the start names the time that applies: a Mac's own, at most 12 s, on every play, in words of its own;
     * Android TV's startup timeout, as it always did.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void theFirstLineNamesTheTimeThatApplies(CapturedOutput output) {
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.of(session("open")));
        given(devices.state("shield")).willReturn(ready());
        given(sessions.sessionFor(shield)).willReturn(Optional.of(session("fresh")));
        var patient = new JellyfinRouteExecutor(sessions, devices, commands, Duration.ofSeconds(30),
                Duration.ofSeconds(1), Duration.ofMillis(10));
        // What the test reads is logged, whatever level an earlier test in this JVM left behind.
        Logger logger = (Logger) LoggerFactory.getLogger(JellyfinRouteExecutor.class);
        Level level = logger.getLevel();
        logger.setLevel(Level.INFO);
        try {
            patient.execute(ON_MAC, mac);
            patient.execute(new JellyfinRoute.App("item-1", 0), shield);
        } finally {
            logger.setLevel(level);
        }

        assertThat(output.getAll().lines()
                .filter(line -> line.contains("Jellyfin on mac ") || line.contains("Jellyfin on shield ")))
                .satisfiesExactly(
                        line -> assertThat(line).endsWith(
                                "Playing in Jellyfin on mac (opening it if needed; at most 12s for its session)"),
                        line -> assertThat(line).endsWith("Preparing Jellyfin on shield (startup timeout 30s)"));
        assertThat(output.getAll().lines().filter(line -> line.contains(" on mac")))
                .noneMatch(line -> line.contains("30s"));
    }

    /**
     * A lost connection leaves the link unconfirmed, as it does any command sent before it, so a Mac whose Jellyfin is
     * in front gets it again once it is back.
     */
    @Test
    void aMacThatLosesItsConnectionAfterTheLinkIsSentItAgain() {
        DeviceState inFront = home().withCurrentApp("jellyfin");
        AtomicReference<DeviceState> state = new AtomicReference<>(inFront);
        given(devices.state("mac")).willAnswer(_ -> {
            DeviceState observed = state.get();
            if (!observed.connected()) {
                state.set(inFront);
            }
            return observed;
        });
        doAnswer(_ -> { state.set(inFront.withStatus(DeviceStatus.DISCONNECTED)); return null; })
                .doNothing()
                .when(commands).execute("mac", OPEN_ON_MAC);
        given(sessions.linkedSessionFor(mac)).willReturn(Optional.empty(), Optional.of(session("fresh")));

        macExecutor.execute(ON_MAC, mac);

        var order = inOrder(commands, sessions);
        order.verify(commands, times(2)).execute("mac", OPEN_ON_MAC);
        order.verify(sessions).playNow(eq("fresh"), eq("item-1"), eq(600L), any(Duration.class));
        verify(commands, times(2)).execute("mac", OPEN_ON_MAC);
    }
}
