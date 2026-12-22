package dev.andre.homecontrol.adapters.bluetooth.player;

import tools.jackson.databind.JsonNode;

import dev.andre.homecontrol.adapters.net.DeviceText;
import dev.andre.homecontrol.core.ActionFailedException;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/** One speaker's player: at most one mpv process, started per play, the URL sent over IPC. */
public final class MpvPlayer implements AutoCloseable {

    private static final String SET_PROPERTY = "set_property";
    private static final String GET_PROPERTY = "get_property";
    private static final String VOLUME_PROPERTY = "volume";
    private static final String STOPPED = "stopped before the stream started";
    /**
     * mpv sends end-file, with why a load failed, just before it quits, and its exit can be noticed before that event
     * is read. A reason that arrives this soon after the exit is reported instead of a bare "mpv exited".
     */
    private static final Duration EXIT_GRACE = Duration.ofMillis(250);

    /** One mpv from its start to its end; {@link #end} may come from any thread, also while the play still waits for it. */
    private final class Running {

        private final MpvProcess process;
        private final CompletableFuture<Void> loaded = new CompletableFuture<>();
        private final AtomicInteger consecutiveStatusFailures = new AtomicInteger();
        // Assigned once, when mpv has opened its socket; the client is thread-safe, volatile only publishes it.
        @SuppressWarnings("java:S3077")
        private volatile MpvIpc ipc;
        /** Ended by someone who wanted silence, not because it failed. */
        private volatile boolean stopped;
        /**
         * Set, under this object's monitor, before mpv is told to quit or its connection is closed. Volatile, because
         * {@link #end} keeps the monitor until the process is gone.
         */
        private volatile boolean ended;

        Running(MpvProcess process) {
            this.process = process;
        }

        /** Takes the player's place as soon as mpv answers; an mpv that was ended meanwhile keeps no connection. */
        synchronized void connected(MpvIpc connection) throws IOException {
            if (ended) {
                connection.close();
                throw new IOException(STOPPED);
            }
            ipc = connection;
        }

        boolean alive() {
            MpvIpc connection = ipc;
            return connection != null && process.alive() && connection.open();
        }

        void stop() {
            stopped = true;
            end();
        }

        /**
         * Returns once the process is gone, also when another thread ends it: two mpv's must never share the socket's
         * path, because the older one removes the file as it quits.
         */
        synchronized void end() {
            if (ended) {
                return;
            }
            ended = true;
            MpvIpc connection = ipc;
            if (connection != null) {
                // One that is still loading has nothing to finish, and may be too busy to answer.
                if (loaded.isDone()) {
                    quit(connection);
                }
                connection.close();
            }
            process.terminate(Duration.ofSeconds(2));
            try {
                Files.deleteIfExists(socket);
            } catch (IOException _) {
                // The process and IPC channel are already closed; a stale socket is removed on next start.
            }
        }

        private void quit(MpvIpc connection) {
            try {
                connection.command(commandTimeout, "quit");
            } catch (IOException | MpvException _) {
                // already gone, or it closed the socket while quitting
            }
        }
    }

    private final MpvLauncher launcher;
    private final Path socket;
    private final Duration startTimeout;
    private final Duration loadTimeout;
    private final Duration commandTimeout;
    /** Guards which mpv is the latest, the stops and {@code closed}; never held while waiting for mpv. */
    private final Object latestLock = new Object();
    /** Held while a volume or mute is sent, so that the last one asked for is the last one mpv gets. */
    private final Object levelsLock = new Object();
    // The latest mpv, ended or not. Written only under latestLock; lock-free readers use a single snapshot of it.
    @SuppressWarnings("java:S3077")
    private volatile Running running;
    /** Under {@code latestLock}: a play asked for before the latest stop starts no mpv. */
    private long stops;
    /** Under {@code latestLock}: once its session has closed, no play starts another mpv. */
    private boolean closed;
    /** What was last asked for, written under {@code levelsLock}: an mpv takes it over once it runs. */
    private volatile int volume;
    private volatile boolean muted;

    public MpvPlayer(MpvLauncher launcher, Path socket, Duration startTimeout, Duration loadTimeout,
                     Duration commandTimeout, int volume) {
        this.launcher = launcher;
        this.socket = socket;
        this.startTimeout = startTimeout;
        this.loadTimeout = loadTimeout;
        this.commandTimeout = commandTimeout;
        this.volume = volume;
    }

    /**
     * The IPC socket carries mpv's own control protocol, including the {@code loadfile} URL (which can hold
     * a Jellyfin ApiKey): it must never land in a directory another user could read or write. Creating with
     * {@code rwx------} attributes only sets the mode when the directory does not already exist, so a
     * pre-existing directory left behind with looser permissions or a different owner is checked here and
     * rejected rather than silently reused.
     */
    private static void ensureRuntimeDirIsPrivate(Path dir) throws IOException {
        PosixFileAttributeView view = Files.getFileAttributeView(dir, PosixFileAttributeView.class);
        if (view == null) {
            throw new ActionFailedException("the mpv IPC runtime directory " + dir
                    + " is not on a POSIX filesystem; refusing to start mpv there");
        }
        PosixFileAttributes attributes = view.readAttributes();
        boolean ownedByUs = attributes.owner().getName().equals(System.getProperty("user.name"));
        boolean isPrivate = attributes.permissions().equals(PosixFilePermissions.fromString("rwx------"));
        if (!ownedByUs || !isPrivate) {
            throw new ActionFailedException("the mpv IPC runtime directory " + dir
                    + " is not private to this process (owner " + attributes.owner().getName() + ", permissions "
                    + PosixFilePermissions.toString(attributes.permissions())
                    + "); refusing to start mpv there, since its IPC socket could leak the stream ApiKey");
        }
    }

    /** Unix socket paths are limited to 108 bytes; device ids are free text. */
    public static Path socketFor(Path runtimeDir, String deviceId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(deviceId.getBytes(StandardCharsets.UTF_8));
            return runtimeDir.resolve("mpv-" + HexFormat.of().formatHex(digest).substring(0, 12) + ".sock");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Stands for a play from the moment it is asked for: a {@link #stop} after that moment ends the play, whatever it
     * is waiting for, and one before it does not.
     */
    public long ticket() {
        synchronized (latestLock) {
            return stops;
        }
    }

    /** Fails if {@code ticket}'s play was stopped, so that a caller with a slow step left need not take it. */
    public void requireNotStopped(long ticket) throws IOException {
        synchronized (latestLock) {
            if (closed) {
                throw new IOException("the player is closed");
            }
            if (ticket != stops) {
                throw new IOException(STOPPED);
            }
        }
    }

    /**
     * Returns once the stream has loaded. Plays take turns under this player's monitor; nothing else may take it, so
     * that a stop, a volume or a mute never waits for a stream that is slow to load.
     */
    public synchronized void play(long ticket, URI url, String audioDevice) throws IOException, MpvException {
        requireNotStopped(ticket);
        Running previous = running;
        if (previous != null) {
            previous.end();
        }
        Path runtimeDir = socket.getParent();
        Files.createDirectories(runtimeDir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        ensureRuntimeDirIsPrivate(runtimeDir);
        int startVolume = volume;
        Running starting = launch(ticket, audioDevice, startVolume);
        try {
            connect(starting);
            applyLevels(starting, startVolume);
            starting.ipc.command(commandTimeout, "loadfile", url.toString(), "replace");
            starting.loaded.get(loadTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException _) {
            giveUp(starting);
            throw new IOException("the stream did not start within " + loadTimeout.toSeconds() + " s");
        } catch (ExecutionException e) {
            giveUp(starting);
            if (e.getCause() instanceof MpvException refused) {
                throw refused;
            }
            throw withErrors(e.getCause() instanceof IOException io ? io : new IOException(e.getCause()), starting.process);
        } catch (IOException | MpvException e) {
            giveUp(starting);
            throw e;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            giveUp(starting);
            throw new InterruptedIOException("interrupted while starting playback");
        }
    }

    /** From here on a stop finds the process, so none is missed between the check and the start. */
    private Running launch(long ticket, String audioDevice, int startVolume) throws IOException {
        List<String> arguments = MpvCommandLine.arguments(socket, audioDevice, startVolume);
        synchronized (latestLock) {
            requireNotStopped(ticket);
            Files.deleteIfExists(socket);
            Running started = new Running(launcher.start(arguments));
            running = started;
            return started;
        }
    }

    private void connect(Running starting) throws IOException {
        MpvProcess process = starting.process;
        CompletableFuture<Void> loaded = starting.loaded;
        try {
            starting.connected(MpvIpc.connect(socket, startTimeout, process::alive, loadListener(loaded)));
        } catch (IOException e) {
            starting.end();
            throw withErrors(e, process);
        }
        process.onExit().thenRun(() -> CompletableFuture.delayedExecutor(EXIT_GRACE.toMillis(), TimeUnit.MILLISECONDS)
                .execute(() -> loaded.completeExceptionally(new IOException("mpv exited"))));
    }

    /** The volume may have changed since the command line was written; a mute has no place in it. */
    private void applyLevels(Running starting, int startVolume) throws IOException, MpvException {
        synchronized (levelsLock) {
            if (volume != startVolume) {
                starting.ipc.command(commandTimeout, SET_PROPERTY, VOLUME_PROPERTY, volume);
            }
            if (muted) {
                starting.ipc.command(commandTimeout, SET_PROPERTY, "mute", true);
            }
        }
    }

    /** Ends an mpv whose play failed. When someone stopped it, that is the reason, whatever the failure looked like. */
    private static void giveUp(Running starting) throws IOException {
        starting.end();
        if (starting.stopped) {
            throw new IOException(STOPPED);
        }
    }

    /** Completes {@code loaded} once mpv has loaded the file, or with why it could not. */
    private static MpvIpc.EventListener loadListener(CompletableFuture<Void> loaded) {
        return new MpvIpc.EventListener() {
            @Override
            public void onEvent(JsonNode event) {
                switch (event.path("event").asString("")) {
                    case "file-loaded" -> loaded.complete(null);
                    // A playlist (M3U, PLS) ends with "redirect" once mpv has read it; its first entry loads next.
                    case "end-file" -> {
                        String reason = event.path("reason").asString("stopped");
                        if (!reason.equals("redirect")) {
                            loaded.completeExceptionally(MpvException.loadFailed(event.path("file_error").asString(reason)));
                        }
                    }
                    default -> {
                        // Other mpv events do not affect the pending file load.
                    }
                }
            }

            @Override
            public void onClosed() {
                loaded.completeExceptionally(new IOException("mpv closed its control socket"));
            }
        };
    }

    public boolean active() {
        Running latest = running;
        return latest != null && latest.alive();
    }

    public void pause(boolean paused) throws IOException, MpvException {
        Running latest = running;
        if (latest == null || !latest.alive()) {
            throw new IOException("nothing is playing");
        }
        latest.ipc.command(commandTimeout, SET_PROPERTY, "pause", paused);
    }

    /** At once for an mpv that runs, loading or playing, and for every later one. */
    public void volume(int percent) throws IOException, MpvException {
        synchronized (levelsLock) {
            volume = Math.clamp(percent, 0, 100);
            send(VOLUME_PROPERTY, volume);
        }
    }

    /** At once for an mpv that runs, loading or playing, and for every later one. */
    public void mute(boolean mute) throws IOException, MpvException {
        synchronized (levelsLock) {
            muted = mute;
            send("mute", mute);
        }
    }

    /** An mpv that has not opened its socket yet is not told: its play applies what was asked for once it has. */
    private void send(String property, Object value) throws IOException, MpvException {
        Running latest = running;
        if (latest == null || !latest.alive()) {
            return;
        }
        try {
            latest.ipc.command(commandTimeout, SET_PROPERTY, property, value);
        } catch (IOException e) {
            // Nothing is left to change in one that was ended or is gone, and the next one starts with the new value.
            if (!latest.ended && latest.alive()) {
                throw e;
            }
        }
    }

    /** The volume last asked for: what plays, or what the next stream starts with. */
    public int volume() {
        return volume;
    }

    public boolean muted() {
        return muted;
    }

    /**
     * Empty when nothing is loaded; a dead player is cleaned up, except that a play looks after its mpv itself until
     * the stream has loaded. It takes no lock for its several IPC round trips, so a play may start another mpv
     * meanwhile: a failure here ends only the one that was asked.
     */
    public Optional<PlayerStatus> status() {
        Running asked = running;
        if (asked == null || asked.ipc == null || !asked.loaded.isDone()) {
            return Optional.empty();
        }
        if (!asked.alive()) {
            asked.end();
            return Optional.empty();
        }
        try {
            if (flag(asked, "idle-active")) {
                asked.consecutiveStatusFailures.set(0);
                return Optional.empty();
            }
            PlayerStatus status = new PlayerStatus(flag(asked, "pause"), flag(asked, "paused-for-cache"),
                    number(asked, "time-pos").orElse(0.0),
                    number(asked, "duration").filter(duration -> duration > 0).orElse(null),
                    metadataTitle(asked),
                    (int) Math.round(number(asked, VOLUME_PROPERTY).orElse(0.0)),
                    flag(asked, "mute"));
            asked.consecutiveStatusFailures.set(0);
            return Optional.of(status);
        } catch (IOException _) {
            // A single failed poll can be a transient IPC hiccup under concurrent access; only tear the
            // player down once a second poll in a row also fails.
            if (asked.consecutiveStatusFailures.incrementAndGet() >= 2) {
                asked.end();
            }
            return Optional.empty();
        }
    }

    /** Ends what plays or loads, and every play asked for before now, wherever it has got to. */
    public void stop() {
        Running latest;
        synchronized (latestLock) {
            stops++;
            latest = running;
        }
        if (latest != null) {
            latest.stop();
        }
    }

    /** Ends what plays or loads now; a play that has started no mpv yet goes on. */
    public void stopCurrent() {
        Running latest = running;
        if (latest != null) {
            latest.stop();
        }
    }

    /** Stops playback for good: a play that reaches the player afterwards, still running for the closed session, fails. */
    @Override
    public void close() {
        synchronized (latestLock) {
            closed = true;
        }
        stop();
    }

    private boolean flag(Running asked, String property) throws IOException {
        try {
            return asked.ipc.command(commandTimeout, GET_PROPERTY, property).asBoolean(false);
        } catch (MpvException _) {
            return false;
        }
    }

    private Optional<Double> number(Running asked, String property) throws IOException {
        try {
            JsonNode value = asked.ipc.command(commandTimeout, GET_PROPERTY, property);
            return value.isNumber() ? Optional.of(value.asDouble(0)) : Optional.empty();
        } catch (MpvException _) {
            return Optional.empty();
        }
    }

    private String metadataTitle(Running asked) throws IOException {
        try {
            JsonNode metadata = asked.ipc.command(commandTimeout, GET_PROPERTY, "metadata");
            String icy = null;
            for (Map.Entry<String, JsonNode> entry : metadata.properties()) {
                String value = entry.getValue().asString("").strip();
                if (value.isEmpty()) {
                    continue;
                }
                if (entry.getKey().equalsIgnoreCase("title")) {
                    return value;
                }
                if (entry.getKey().equalsIgnoreCase("icy-title")) {
                    icy = value;
                }
            }
            return icy;
        } catch (MpvException _) {
            return null;
        }
    }

    private static IOException withErrors(IOException e, MpvProcess process) {
        String errors = process.recentErrors();
        return errors == null || errors.isBlank() ? e
                : new IOException(DeviceText.redact(e.getMessage()) + " (mpv: " + errors + ")", e);
    }
}
