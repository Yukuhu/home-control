package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.ActionFailedException;
import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceCommands;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.RemoteKey;
import dev.andre.homecontrol.core.playback.DelegatedRoute;
import dev.andre.homecontrol.core.playback.RouteExecutor;
import dev.andre.homecontrol.sources.jellyfin.JellyfinStartup.Stage;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class JellyfinRouteExecutor implements RouteExecutor {

    private static final Logger log = LoggerFactory.getLogger(JellyfinRouteExecutor.class);
    /** How long a sent wake or launch gets before it is sent again. */
    static final Duration RETRY = Duration.ofSeconds(2);
    /** The longest single pause while waiting for the Jellyfin session. */
    static final Duration PAUSE_STEP = Duration.ofMillis(250);
    /**
     * The most a device that opens Jellyfin's web client itself (a Mac) gets to have a session. The Mac waits 15 s for
     * the answer to a play, so this is no setting: the startup timeout only shortens it.
     */
    static final Duration WEB_STARTUP = Duration.ofSeconds(12);
    /** What a web client's {@code PlayNow} gets beyond what is left of {@link #WEB_STARTUP}. */
    static final Duration WEB_PLAY_MARGIN = Duration.ofSeconds(2);
    private static final String NO_ANSWER = "Jellyfin did not answer in time";
    private final JellyfinSessions sessions;
    private final DeviceQueries devices;
    private final DeviceCommands commands;
    private final Duration startupTimeout;
    /** {@link #WEB_STARTUP}, or the startup timeout if that is shorter. */
    private final Duration webStartup;
    private final long retryNanos;
    private final Duration pauseStep;

    public JellyfinRouteExecutor(JellyfinSessions sessions, DeviceQueries devices, DeviceCommands commands,
                                 Duration startupTimeout) {
        this(sessions, devices, commands, startupTimeout, RETRY, PAUSE_STEP);
    }

    JellyfinRouteExecutor(JellyfinSessions sessions, DeviceQueries devices, DeviceCommands commands,
                          Duration startupTimeout, Duration retry, Duration pauseStep) {
        if (startupTimeout.isNegative() || startupTimeout.isZero()) {
            throw new IllegalArgumentException("Jellyfin startup timeout must be positive");
        }
        this.sessions = sessions;
        this.devices = devices;
        this.commands = commands;
        this.startupTimeout = startupTimeout;
        this.webStartup = startupTimeout.compareTo(WEB_STARTUP) < 0 ? startupTimeout : WEB_STARTUP;
        this.retryNanos = retry.toNanos();
        this.pauseStep = pauseStep;
    }

    @Override
    public Set<String> keys() {
        return Set.of("jellyfin-session", "jellyfin-app");
    }

    @Override
    public void execute(DelegatedRoute route, Device device) {
        try {
            switch (route) {
                case JellyfinRoute.App(var itemId, var startPositionTicks) ->
                        sessions.playNow(prepareAndroidTv(device), itemId, startPositionTicks);
                case JellyfinRoute.Session(var sessionId, var itemId, var startPositionTicks, _) -> {
                    String id = hasAndroidTvRemote(device) ? prepareAndroidTv(device) : sessionId;
                    sessions.playNow(id, itemId, startPositionTicks);
                }
                case JellyfinRoute.Web(var itemId, var startPositionTicks) ->
                        playOnWeb(device, itemId, startPositionTicks);
                default -> throw new IllegalArgumentException("Not a Jellyfin route");
            }
        } catch (JellyfinException | IllegalArgumentException e) {
            throw new ActionFailedException("Jellyfin could not start playback on " + device.name()
                    + " (" + e.getMessage() + ")", e);
        }
    }

    /**
     * Whether the device can wake and launch Jellyfin now: it runs Android apps. A switched-off Android TV module
     * declares nothing, and another adapter's keys and app links (webOS, Tizen) cannot launch Android's app.
     */
    private boolean hasAndroidTvRemote(Device device) {
        return devices.capabilities(device.id()).contains(Capability.ANDROID_APPS);
    }

    /** Brings Android TV's Jellyfin app up within the startup timeout and returns the id of its session. */
    private String prepareAndroidTv(Device device) {
        log.info("Preparing Jellyfin on {} (startup timeout {}s)", device.id(), startupTimeout.toSeconds());
        return prepare(device, JellyfinStartup.ANDROID_TV, System.nanoTime() + startupTimeout.toNanos());
    }

    /**
     * Plays on a device that opens Jellyfin's web client itself (a Mac), all within {@link #webStartup} and
     * {@link #WEB_PLAY_MARGIN}: to its open session at once, and only without one after bringing Jellyfin up. A first
     * question Jellyfin refuses ends the play before the device is sent anything.
     */
    private void playOnWeb(Device device, String itemId, long startPositionTicks) {
        long deadline = System.nanoTime() + webStartup.toNanos();
        log.info("Playing in Jellyfin on {} (opening it if needed; at most {}s for its session)", device.id(),
                webStartup.toSeconds());
        Optional<JellyfinSession> open = findSession(device, JellyfinStartup.MAC, deadline, NO_ANSWER);
        // As after every lookup: an answer that comes with an interrupt or at the time is not played to.
        checkInterrupted();
        if (System.nanoTime() >= deadline) throw new ActionFailedException(NO_ANSWER);
        String session = open.isPresent() ? open.get().id() : prepare(device, JellyfinStartup.MAC, deadline);
        long left = deadline + WEB_PLAY_MARGIN.toNanos() - System.nanoTime();
        sessions.playNow(session, itemId, startPositionTicks, Duration.ofNanos(Math.max(left, 1)));
    }

    /**
     * Brings Jellyfin up on the device as {@code startup} says, by {@code deadline} (in {@link System#nanoTime()}
     * terms), and returns the id of its session.
     */
    private String prepare(Device device, JellyfinStartup startup, long deadline) {
        StartupProgress progress = new StartupProgress();
        while (true) {
            checkInterrupted();
            DeviceState state = devices.state(device.id());
            logStateChange(device, state, progress);
            if (state.status() == DeviceStatus.UNPAIRED) {
                throw new DeviceOfflineException(device.name() + " must be paired again before Jellyfin can start");
            }
            if (System.nanoTime() >= deadline) {
                throw startupTimeout(device, startup, state, progress);
            }
            Optional<String> sessionId = advanceStartup(device, startup, state, deadline, progress);
            if (sessionId.isPresent()) return sessionId.get();
            pause(deadline);
        }
    }

    private static final class StartupProgress {
        private long nextCommand;
        private boolean connectedOnce;
        /**
         * Whether the link was sent since the connection was last lost, for
         * {@link JellyfinStartup#opensAtLeastOnce()}.
         */
        private boolean linkSent;
        private Stage stage = Stage.REMOTE_CONNECTION;
        private DeviceState previous;
    }

    private static void logStateChange(Device device, DeviceState state, StartupProgress progress) {
        DeviceState previous = progress.previous;
        if (previous == null || previous.status() != state.status()
                || previous.powerOn() != state.powerOn()
                || !Objects.equals(previous.currentApp(), state.currentApp())) {
            log.info("Jellyfin startup on {}: status={}, power={}, app={}",
                    device.id(), state.status(), state.powerOn(), state.currentApp());
            progress.previous = state;
        }
    }

    private static RuntimeException startupTimeout(Device device, JellyfinStartup startup, DeviceState state,
                                                   StartupProgress progress) {
        log.warn("Jellyfin startup timed out on {} while waiting for {} (status={}, power={}, app={})",
                device.id(), progress.stage.label(), state.status(), state.powerOn(), state.currentApp());
        if (!progress.connectedOnce) {
            return new DeviceOfflineException(startup.neverConnected(device));
        }
        Optional<String> lost = state.connected() ? Optional.empty() : startup.lostConnection(device);
        if (lost.isPresent()) return new DeviceOfflineException(lost.get());
        if (!state.powerOn()) return new ActionFailedException(device.name() + " did not wake up in time");
        return new ActionFailedException(startup.timedOut(device, progress.stage));
    }

    private Optional<String> advanceStartup(Device device, JellyfinStartup startup, DeviceState state, long deadline,
                                            StartupProgress progress) {
        if (!state.connected()) {
            resetConnection(progress);
            return Optional.empty();
        }
        progress.connectedOnce = true;
        try {
            if (!state.powerOn()) {
                wake(device, startup, deadline, progress);
            } else if (!startup.app().equals(state.currentApp())
                    || (startup.opensAtLeastOnce() && !progress.linkSent)) {
                launchApp(device, startup, deadline, progress);
            } else {
                return readySession(device, startup, deadline, progress);
            }
        } catch (DeviceOfflineException _) {
            // Only wake/launch are retried. PlayNow remains outside this loop and is sent once.
            log.info("Remote connection unavailable during Jellyfin startup on {}; retrying", device.id());
            resetConnection(progress);
        }
        return Optional.empty();
    }

    private static void resetConnection(StartupProgress progress) {
        // A successful socket write is not a launch acknowledgement. Retry after reconnect.
        progress.stage = Stage.REMOTE_CONNECTION;
        progress.nextCommand = 0;
        progress.linkSent = false;
    }

    private void wake(Device device, JellyfinStartup startup, long deadline, StartupProgress progress) {
        progress.stage = Stage.WAKE;
        if (System.nanoTime() >= progress.nextCommand) {
            log.info("Sending WAKEUP for Jellyfin on {}", device.id());
            send(device, startup, new Action.PressKey(RemoteKey.WAKEUP), deadline);
            progress.nextCommand = System.nanoTime() + retryNanos;
        }
    }

    private void launchApp(Device device, JellyfinStartup startup, long deadline, StartupProgress progress) {
        // A wake confirmation permits the first launch immediately.
        if (progress.stage == Stage.WAKE) progress.nextCommand = 0;
        progress.stage = Stage.FOREGROUND;
        if (System.nanoTime() >= progress.nextCommand) {
            log.info("Sending Jellyfin app launch on {} via {}", device.id(), startup.link());
            send(device, startup, new Action.OpenAppLink(startup.link()), deadline);
            progress.linkSent = true;
            progress.nextCommand = System.nanoTime() + retryNanos;
        }
    }

    /**
     * Sends a wake or a launch: on the caller's thread, or, where {@code startup} {@linkplain
     * JellyfinStartup#cutsCommandsOffAtTheTime() cuts commands off at the time}, on a thread of its own that is given
     * up at {@code deadline}. A command given up returns here as if sent, and the loop then finds the time up.
     */
    private void send(Device device, JellyfinStartup startup, Action action, long deadline) {
        if (!startup.cutsCommandsOffAtTheTime()) {
            commands.execute(device.id(), action);
            return;
        }
        try {
            within(deadline, "jellyfin-command", Executors.callable(() -> commands.execute(device.id(), action)),
                    "Could not send Jellyfin's start to " + device.name());
        } catch (TimeoutException _) {
            // Its thread is interrupted, and an adapter that has not yet handed the command to the device drops it.
            log.info("Gave up a command to {} that was still being sent when the time ran out", device.id());
        }
    }

    private Optional<String> readySession(Device device, JellyfinStartup startup, long deadline,
                                          StartupProgress progress) {
        progress.stage = Stage.SESSION;
        Optional<JellyfinSession> session = findSession(device, startup, deadline, startup.notReady(device));
        checkInterrupted();
        if (System.nanoTime() >= deadline) throw new ActionFailedException(startup.notReady(device));
        if (session.isPresent()) {
            log.info("Jellyfin is ready on {}; sending playback to the refreshed session", device.id());
        }
        return session.map(JellyfinSession::id);
    }

    /**
     * The device's session as {@code startup} counts it. A stalled HTTP body or DNS lookup must not hold the Play
     * request past its startup budget.
     */
    private Optional<JellyfinSession> findSession(Device device, JellyfinStartup startup, long deadline,
                                                  String timeoutMessage) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new ActionFailedException(timeoutMessage);
        }
        try {
            // The worker only queries readiness; even a late result can never send PlayNow.
            Callable<Optional<JellyfinSession>> lookup = startup.countsOnlyItsLinkedSession()
                    ? () -> sessions.linkedSessionFor(device)
                    : () -> sessions.sessionFor(device);
            return within(deadline, "jellyfin-session-probe", lookup,
                    "Could not check the Jellyfin app on " + device.name());
        } catch (TimeoutException _) {
            throw new ActionFailedException(timeoutMessage);
        }
    }

    /**
     * Runs {@code call} on a virtual thread of its own and waits for it until {@code deadline} (in
     * {@link System#nanoTime()} terms), then throws {@link TimeoutException}. Unless it has finished by then, it is
     * cancelled and its thread interrupted, and whatever it returns later is never used. A {@link RuntimeException}
     * from the call is rethrown as it is; anything else it throws is logged at WARN and becomes an
     * {@link ActionFailedException} with {@code failure}; an interrupt of the waiting thread ends the startup, the
     * interrupt kept.
     */
    private static <T> T within(long deadline, String thread, Callable<T> call, String failure)
            throws TimeoutException {
        FutureTask<T> task = new FutureTask<>(call);
        Thread.ofVirtual().name(thread).start(task);
        try {
            return task.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new ActionFailedException("Jellyfin startup was interrupted");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            // The reason carries no cause; the log keeps it.
            log.warn("{}", failure, e.getCause());
            throw new ActionFailedException(failure);
        } finally {
            task.cancel(true);
        }
    }

    private void pause(long deadline) {
        try {
            long remaining = deadline - System.nanoTime();
            if (remaining > 0) {
                Thread.sleep(Duration.ofNanos(Math.min(remaining, pauseStep.toNanos())));
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new ActionFailedException("Jellyfin startup was interrupted");
        }
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new ActionFailedException("Jellyfin startup was interrupted");
        }
    }
}
