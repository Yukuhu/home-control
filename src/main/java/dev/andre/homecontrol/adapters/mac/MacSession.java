package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.adapters.mac.protocol.Hello;
import dev.andre.homecontrol.adapters.mac.protocol.MacConnection;
import dev.andre.homecontrol.adapters.mac.protocol.MacJellyfinClient;
import dev.andre.homecontrol.adapters.mac.protocol.MacNowPlaying;
import dev.andre.homecontrol.adapters.mac.protocol.MacPairingException;
import dev.andre.homecontrol.adapters.mac.protocol.MacProtocolException;
import dev.andre.homecontrol.adapters.mac.protocol.MacQuickConnect;
import dev.andre.homecontrol.adapters.mac.protocol.MacRequest;
import dev.andre.homecontrol.adapters.mac.protocol.MacState;
import dev.andre.homecontrol.adapters.mac.protocol.Welcome;
import dev.andre.homecontrol.adapters.net.PinnedTls;
import dev.andre.homecontrol.adapters.support.Backoff;
import dev.andre.homecontrol.adapters.support.ConnectionSlot;
import dev.andre.homecontrol.adapters.support.DeviceCalls;
import dev.andre.homecontrol.adapters.support.Reconnector;
import dev.andre.homecontrol.adapters.support.SessionLoop;
import dev.andre.homecontrol.adapters.support.StatePublisher;
import dev.andre.homecontrol.adapters.support.UnreachableLog;
import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceHandle;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DeviceSecrets;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.NowPlaying;
import dev.andre.homecontrol.core.PlaybackState;
import dev.andre.homecontrol.core.UnsupportedActionException;
import dev.andre.homecontrol.core.content.HomeFeed;
import dev.andre.homecontrol.core.content.JellyfinAccess;
import dev.andre.homecontrol.core.playback.DevicePlayback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * One Mac Media Center. Connects with the stored client key to the certificate pinned at pairing, mirrors current
 * app, power and now playing from the Mac's {@code state} messages, and reconnects with backoff until closed — unless
 * the Mac no longer knows the key or presents another certificate: then it is UNPAIRED and only pairing again helps.
 *
 * <p>Threading: connect, loss and the liveness ping run on the session's loop; commands run on the caller's thread
 * against the current connection and never wait for a reconnect; state messages only update the state. Neither the
 * client key nor a link ever reaches a log or an exception message.
 */
public class MacSession implements DeviceHandle {

    private static final Logger log = LoggerFactory.getLogger(MacSession.class);
    /** As {@link PinnedTls} requires: SHA-256 as 64 uppercase hex characters. */
    private static final Pattern PIN = Pattern.compile("[0-9A-F]{64}");

    private final Device device;
    /** Why the device cannot be reached, said once at INFO after it was connected. */
    private final UnreachableLog unreachable;
    private final MacProperties properties;
    private final String hcVersion;
    private final DeviceRegistry registry;
    private final DeviceSecrets secrets;
    private final MacTimings timings;
    private final Runnable onClose;
    private final StatePublisher publisher;
    private final SessionLoop loop;
    private final Reconnector reconnector;
    private final ConnectionSlot<MacConnection> connection;

    /** Each {@link HttpClient} owns a selector thread: one per session, replaced only when the stored pin changes. */
    private final Object clientLock = new Object();
    private HttpClient http; // guarded by clientLock
    private String httpPin; // guarded by clientLock
    private boolean closed; // guarded by clientLock

    /** A refusal was logged at WARN since the last successful connect. Only {@link #connect} uses it, on the loop. */
    private boolean refusalWarned;

    /** Home Control's rows and playback (ADR 0010) and Jellyfin (ADR 0011) for the Mac, looked up per connection. */
    private final MacContent content;
    private final Clock clock;
    /** The Mac's Jellyfin limits, for the session's life: a new connection brings no new allowance (ADR 0011). */
    private final MacJellyfin.Limits jellyfinLimits;
    /** Makes the thread of each of the port's approval calls, for every connection's {@link MacJellyfin}. */
    private final ThreadFactory approvalCalls;
    /**
     * The rows, requests and Jellyfin of the current connection, when the Mac listed their features; closed with it.
     */
    private final AtomicReference<Extras> extras = new AtomicReference<>();

    /** What runs beside the current connection; any of the three may be null. */
    private record Extras(MacConnection connection, MacFeed feed, MacRequests requests, MacJellyfin jellyfin)
            implements AutoCloseable {
        @Override
        public void close() {
            if (feed != null) {
                feed.close();
            }
            if (requests != null) {
                requests.close();
            }
            if (jellyfin != null) {
                jellyfin.close();
            }
        }
    }

    // Package-private, built only by the adapter: eight distinct collaborators, nothing to group.
    @SuppressWarnings("java:S107")
    MacSession(Device device, MacProperties properties, MacTimings timings, String hcVersion, DeviceRegistry registry,
               DeviceSecrets secrets, Consumer<DeviceState> onChange, Runnable onClose) {
        this(device, properties, timings, hcVersion, registry, secrets, MacContent.NONE, onChange, onClose);
    }

    // Package-private, built only by the adapter: nine distinct collaborators, nothing to group.
    @SuppressWarnings("java:S107")
    MacSession(Device device, MacProperties properties, MacTimings timings, String hcVersion, DeviceRegistry registry,
               DeviceSecrets secrets, MacContent content, Consumer<DeviceState> onChange, Runnable onClose) {
        this(device, properties, timings, hcVersion, registry, secrets, content, Clock.systemUTC(),
                MacJellyfin.callThreads(device.id()), onChange, onClose);
    }

    // Package-private; tests move the clock of the Mac's limits and hold back the start of an approval's call. Eleven
    // distinct collaborators, nothing to group.
    @SuppressWarnings("java:S107")
    MacSession(Device device, MacProperties properties, MacTimings timings, String hcVersion, DeviceRegistry registry,
               DeviceSecrets secrets, MacContent content, Clock clock, ThreadFactory approvalCalls,
               Consumer<DeviceState> onChange, Runnable onClose) {
        this.device = device;
        this.unreachable = new UnreachableLog(log, device);
        this.properties = properties;
        this.timings = timings;
        this.hcVersion = hcVersion;
        this.registry = registry;
        this.secrets = secrets;
        this.content = content;
        this.clock = clock;
        this.jellyfinLimits = new MacJellyfin.Limits(clock);
        this.approvalCalls = approvalCalls;
        this.onClose = onClose;
        this.publisher = new StatePublisher(device.id(), DeviceState.initial(), onChange);
        this.loop = new SessionLoop("mac-" + device.id());
        this.reconnector = new Reconnector(loop, new Backoff(timings.reconnectInitialDelay(),
                timings.reconnectMaxDelay()), this::connect);
        this.connection = new ConnectionSlot<>("mac-" + device.id());
    }

    void start() {
        reconnector.start();
        loop.every(this::checkLiveness, timings.livenessInterval());
    }

    /**
     * The JDK WebSocket does not ping, and a dropped connection's end of stream can go unnoticed, so a Mac that lost
     * power or hangs would stay CONNECTED forever. A ping every {@link MacTimings#livenessInterval()} settles it: no
     * pong within the request timeout, or any other failure, means the connection is gone. Runs on the loop, so it
     * never races {@link #connect} or {@link #lost}.
     */
    private void checkLiveness() {
        connection.current().ifPresent(current -> {
            try {
                current.ping();
            } catch (IOException e) {
                lost(current, e.getMessage());
            }
        });
    }

    String host() {
        return device.host();
    }

    @Override
    public DeviceState state() {
        return publisher.current();
    }

    @Override
    public void execute(Action action) {
        switch (action) {
            case Action.PressKey(var key, var press) -> {
                MacConnection current = requireConnected();
                DeviceCalls.run(device.name(), "press " + key.label(),
                        () -> current.key(MacKeys.wireName(key), MacKeys.wirePress(press)));
            }
            case Action.OpenAppLink(var uri, _) -> {
                MacConnection current = requireConnected();
                // "open a link", never the link: its query may carry credentials.
                DeviceCalls.run(device.name(), "open a link", () -> current.openLink(uri.toString()));
            }
            default -> throw new UnsupportedActionException(device.name() + " cannot " + action.purpose());
        }
    }

    /** Runs on the loop, through the {@link Reconnector}. */
    private Reconnector.Outcome connect() {
        MacSettings settings = MacSettings.of(current(), secrets);
        String missing = missingPairing(settings);
        if (missing != null) {
            log.warn("{} cannot connect without {}; pair it again on the setup page", device.name(), missing);
            publisher.publish(DeviceState.unpaired());
            return Reconnector.Outcome.STOP;
        }
        HttpClient client = pinnedClient(settings.certificateFingerprint());
        if (client == null) {
            return Reconnector.Outcome.STOP; // closed
        }
        publisher.update(state -> state.withStatus(DeviceStatus.CONNECTING));
        AtomicReference<MacConnection> attempt = new AtomicReference<>();
        MacConnection opened = null;
        try {
            opened = MacConnection.open(client, device.host(), properties.options(), listener(attempt));
            attempt.set(opened);
            HomeFeed feed = content.feed().get();
            DevicePlayback playback = content.playback().get();
            JellyfinAccess jellyfin = content.jellyfin().get();
            // The welcome's order. Jellyfin is listed signed in or not: a sign-in later reaches the Mac as a change.
            List<String> features = new ArrayList<>(List.of(Hello.FEATURE_CONTROL));
            if (jellyfin != null) {
                features.add(Hello.FEATURE_JELLYFIN);
            }
            if (feed != null) {
                features.add(Hello.FEATURE_FEED);
                if (playback != null) {
                    features.add(Hello.FEATURE_REQUESTS);
                }
            }
            Welcome welcome = opened.hello(new Hello(hcVersion, List.copyOf(features), device.name(),
                    settings.clientKey()));
            if (!connection.set(opened)) {
                return Reconnector.Outcome.STOP; // closed while saying hello; the slot closed the connection
            }
            startExtras(opened, welcome, feed, playback, jellyfin);
            // Power, app and now playing come only from state messages; the first may already have been applied.
            publisher.update(state -> state.withStatus(DeviceStatus.CONNECTED));
            refusalWarned = false;
            unreachable.connected();
            return Reconnector.Outcome.CONNECTED;
        } catch (MacPairingException e) {
            // UNPAIRED (hello) or CERTIFICATE_CHANGED (open): connecting again cannot help.
            closeQuietly(opened);
            log.warn("{} cannot be controlled: {}; pair it again on the setup page", device.name(), e.getMessage());
            publisher.publish(DeviceState.unpaired());
            return Reconnector.Outcome.STOP;
        } catch (MacProtocolException e) {
            // The Mac answered and refused, or broke the protocol: retried, but said once per streak, not silently.
            // The message holds no key or link.
            closeQuietly(opened);
            if (refusalWarned) {
                log.debug("Could not connect to {}: {}", device.name(), e.getMessage());
            } else {
                log.warn("{} answered but refused the connection: {}; still retrying", device.name(), e.getMessage());
                refusalWarned = true;
            }
            publisher.update(MacSession::disconnected);
            return Reconnector.Outcome.RETRY;
        } catch (IOException e) {
            closeQuietly(opened);
            unreachable.failed(e);
            publisher.update(MacSession::disconnected);
            return Reconnector.Outcome.RETRY;
        }
    }

    /** What keeps the stored pairing from being used, or null when it is complete. */
    private static String missingPairing(MacSettings settings) {
        if (settings.clientKey() == null || settings.clientKey().isBlank()) {
            return "a client key"; // hello() refuses a blank key
        }
        if (settings.certificateFingerprint() == null) {
            return "a certificate fingerprint";
        }
        if (!PIN.matcher(settings.certificateFingerprint()).matches()) {
            return "a well-formed certificate fingerprint";
        }
        return null;
    }

    /**
     * The session's client for {@code pin}: built on the first connect, rebuilt only when the stored pin changed, never
     * per attempt; null once the session is closed.
     */
    private HttpClient pinnedClient(String pin) {
        synchronized (clientLock) {
            if (closed) {
                return null;
            }
            if (!pin.equals(httpPin)) {
                shutDown(http);
                http = PinnedTls.pinnedClient(pin, properties.connectTimeout());
                httpPin = pin;
            }
            return http;
        }
    }

    /**
     * Runs on the loop, once the connection is current: the rows, the requests and Jellyfin, each only when both sides
     * listed its feature (protocol v1). Replaces what ran beside an earlier connection.
     */
    private void startExtras(MacConnection opened, Welcome welcome, HomeFeed feed, DevicePlayback playback,
                             JellyfinAccess jellyfin) {
        MacFeed rows = feed != null && welcome.features().contains(Hello.FEATURE_FEED)
                ? new MacFeed(device.id(), device.name(), feed, playback, opened) : null;
        MacJellyfin jellyfinHere = jellyfin != null && welcome.features().contains(Hello.FEATURE_JELLYFIN)
                ? new MacJellyfin(device.id(), device.name(), jellyfin, opened, jellyfinLimits,
                        timings.approvalTime(), approvalCalls) : null;
        MacRequests requests = feed != null && playback != null && welcome.features().contains(Hello.FEATURE_REQUESTS)
                ? new MacRequests(device.id(), device.name(), feed, playback, opened, clock) : null;
        Extras previous = extras.getAndSet(new Extras(opened, rows, requests, jellyfinHere));
        if (previous != null) {
            previous.close();
        }
        if (jellyfinHere != null) {
            jellyfinHere.start();
        }
        if (rows != null) {
            rows.start();
        }
    }

    /** What runs beside {@code which}, or null when it is not the current connection's. */
    private Extras extrasOf(MacConnection which) {
        Extras current = extras.get();
        return current != null && current.connection() == which ? current : null;
    }

    /** Ends what ran beside {@code which}, if it still does. */
    private void stopExtras(MacConnection which) {
        Extras current = extras.get();
        if (current != null && current.connection() == which && extras.compareAndSet(current, null)) {
            current.close();
        }
    }

    private MacConnection.Listener listener(AtomicReference<MacConnection> attempt) {
        return new MacConnection.Listener() {
            @Override
            public void onState(MacState state) {
                publisher.update(current -> mirrored(current, state));
            }

            /** Handed to the requests of this connection, which answer on threads of their own. */
            @Override
            public void onRequest(MacRequest request) {
                Extras current = extrasOf(attempt.get());
                if (current != null && current.requests() != null) {
                    current.requests().take(request);
                }
            }

            /** Handed to this connection's Jellyfin, which answers on threads of its own; the code is never logged. */
            @Override
            public void onQuickConnect(MacQuickConnect request) {
                Extras current = extrasOf(attempt.get());
                if (current != null && current.jellyfin() != null) {
                    current.jellyfin().take(request);
                }
            }

            /** Handed to this connection's Jellyfin, which links on threads of its own. */
            @Override
            public void onJellyfinClient(MacJellyfinClient client) {
                Extras current = extrasOf(attempt.get());
                if (current != null && current.jellyfin() != null) {
                    current.jellyfin().take(client);
                }
            }

            @Override
            public void onClosed(String reason) {
                loop.execute(() -> lost(attempt.get(), reason));
            }
        };
    }

    /** Only while connecting or connected: a state a lost connection had in flight must not undo {@link #lost}. */
    private static DeviceState mirrored(DeviceState current, MacState state) {
        if (current.status() != DeviceStatus.CONNECTING && current.status() != DeviceStatus.CONNECTED) {
            return current;
        }
        MacNowPlaying playing = state.nowPlaying();
        return current.withCurrentApp(state.currentApp())
                .withPower(state.powerOn())
                .withNowPlaying(playing == null ? null : new NowPlaying(playing.title(),
                        playbackState(playing.state()), playing.positionSeconds(), playing.durationSeconds()));
    }

    /** A state a newer Mac may add, or none, reads as idle. */
    static PlaybackState playbackState(String wire) {
        return switch (wire) {
            case "playing" -> PlaybackState.PLAYING;
            case "paused" -> PlaybackState.PAUSED;
            case "buffering" -> PlaybackState.BUFFERING;
            case null, default -> PlaybackState.IDLE;
        };
    }

    private static DeviceState disconnected(DeviceState state) {
        return state.withStatus(DeviceStatus.DISCONNECTED).withPower(false).withCurrentApp(null).withNowPlaying(null);
    }

    /**
     * Runs on the loop. Ignores a connection that never became current (it closed while connecting, and the failed
     * hello retries), one already replaced, and any after {@link #close()}.
     */
    private void lost(MacConnection which, String reason) {
        if (which == null || !connection.takeIf(which)) {
            return;
        }
        stopExtras(which);
        log.info("Lost the connection to {} ({}); reconnecting", device.name(), reason);
        publisher.update(MacSession::disconnected);
        reconnector.lost();
    }

    private MacConnection requireConnected() {
        Optional<MacConnection> current = connection.current();
        if (current.isPresent()) {
            return current.get();
        }
        if (publisher.current().status() == DeviceStatus.UNPAIRED) {
            throw new DeviceOfflineException(device.name() + " must be paired again before it can be controlled");
        }
        throw DeviceCalls.notConnected(device.name());
    }

    /** The registry's copy: a new pairing may have replaced the key or the pin since this handle was created. */
    private Device current() {
        return registry.findById(device.id()).orElse(device);
    }

    private static void closeQuietly(MacConnection opened) {
        if (opened != null) {
            opened.close();
        }
    }

    /**
     * {@link HttpClient#shutdown()}, not {@link HttpClient#close()}: close() waits until every WebSocket has finished
     * its close handshake, and must not hold up the caller. The client's thread ends once they have.
     */
    private static void shutDown(HttpClient client) {
        if (client != null) {
            client.shutdown();
        }
    }

    @Override
    public void close() {
        Extras running = extras.getAndSet(null);
        if (running != null) {
            running.close();
        }
        publisher.close();
        loop.close();
        connection.close();
        synchronized (clientLock) {
            closed = true;
            shutDown(http);
            http = null;
        }
        onClose.run();
    }
}
