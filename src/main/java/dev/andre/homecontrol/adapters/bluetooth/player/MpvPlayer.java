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
    /**
     * mpv sends end-file, with why a load failed, just before it quits, and its exit can be noticed before that event
     * is read. A reason that arrives this soon after the exit is reported instead of a bare "mpv exited".
     */
    private static final Duration EXIT_GRACE = Duration.ofMillis(250);

    private record Running(MpvProcess process, MpvIpc ipc, AtomicInteger consecutiveStatusFailures) {
        Running(MpvProcess process, MpvIpc ipc) {
            this(process, ipc, new AtomicInteger());
        }

        boolean alive() {
            return process.alive() && ipc.open();
        }
    }

    private final MpvLauncher launcher;
    private final Path socket;
    private final Duration startTimeout;
    private final Duration loadTimeout;
    private final Duration commandTimeout;
    // Written only under this player's monitor (play, stop); lock-free readers use a single snapshot of it.
    @SuppressWarnings("java:S3077")
    private volatile Running running;
    /** Under this player's monitor: once its session has closed, no play starts another mpv. */
    private boolean closed;

    public MpvPlayer(MpvLauncher launcher, Path socket, Duration startTimeout, Duration loadTimeout, Duration commandTimeout) {
        this.launcher = launcher;
        this.socket = socket;
        this.startTimeout = startTimeout;
        this.loadTimeout = loadTimeout;
        this.commandTimeout = commandTimeout;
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

    public synchronized void play(URI url, String audioDevice, int volume, boolean muted) throws IOException, MpvException {
        if (closed) {
            throw new IOException("the player is closed");
        }
        stop();
        Path runtimeDir = socket.getParent();
        Files.createDirectories(runtimeDir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        ensureRuntimeDirIsPrivate(runtimeDir);
        Files.deleteIfExists(socket);
        MpvProcess process = launcher.start(MpvCommandLine.arguments(socket, audioDevice, volume));
        CompletableFuture<Void> loaded = new CompletableFuture<>();
        MpvIpc ipc;
        try {
            ipc = MpvIpc.connect(socket, startTimeout, process::alive, loadListener(loaded));
        } catch (IOException e) {
            process.terminate(Duration.ofSeconds(1));
            throw withErrors(e, process);
        }
        running = new Running(process, ipc);
        process.onExit().thenRun(() -> CompletableFuture.delayedExecutor(EXIT_GRACE.toMillis(), TimeUnit.MILLISECONDS)
                .execute(() -> loaded.completeExceptionally(new IOException("mpv exited"))));
        try {
            if (muted) {
                ipc.command(commandTimeout, SET_PROPERTY, "mute", true);
            }
            ipc.command(commandTimeout, "loadfile", url.toString(), "replace");
            loaded.get(loadTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException _) {
            stop();
            throw new IOException("the stream did not start within " + loadTimeout.toSeconds() + " s");
        } catch (ExecutionException e) {
            stop();
            if (e.getCause() instanceof MpvException refused) {
                throw refused;
            }
            throw withErrors(e.getCause() instanceof IOException io ? io : new IOException(e.getCause()), process);
        } catch (IOException | MpvException e) {
            stop();
            throw e;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            stop();
            throw new InterruptedIOException("interrupted while starting playback");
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
        Running current = running;
        return current != null && current.alive();
    }

    public void pause(boolean paused) throws IOException, MpvException {
        require().ipc().command(commandTimeout, SET_PROPERTY, "pause", paused);
    }

    public void volume(int percent) throws IOException, MpvException {
        require().ipc().command(commandTimeout, SET_PROPERTY, "volume", Math.clamp(percent, 0, 100));
    }

    public void mute(boolean muted) throws IOException, MpvException {
        require().ipc().command(commandTimeout, SET_PROPERTY, "mute", muted);
    }

    /**
     * Empty when nothing is loaded; a dead player is cleaned up. Deliberately not {@code synchronized}
     * (several IPC round trips): a concurrent {@link #play(URI, String, int, boolean)} may replace
     * {@code running} while this reads a stale snapshot, so any failure here stops that snapshot only
     * if it is still current — never the new player a concurrent play might already have installed.
     */
    public Optional<PlayerStatus> status() {
        Running current = running;
        if (current == null) {
            return Optional.empty();
        }
        if (!current.alive()) {
            stopIfCurrent(current);
            return Optional.empty();
        }
        try {
            if (flag(current, "idle-active")) {
                current.consecutiveStatusFailures().set(0);
                return Optional.empty();
            }
            PlayerStatus status = new PlayerStatus(flag(current, "pause"), flag(current, "paused-for-cache"),
                    number(current, "time-pos").orElse(0.0),
                    number(current, "duration").filter(duration -> duration > 0).orElse(null),
                    metadataTitle(current),
                    (int) Math.round(number(current, "volume").orElse(0.0)),
                    flag(current, "mute"));
            current.consecutiveStatusFailures().set(0);
            return Optional.of(status);
        } catch (IOException _) {
            // A single failed poll can be a transient IPC hiccup under concurrent access; only tear the
            // player down once a second poll in a row also fails.
            if (current.consecutiveStatusFailures().incrementAndGet() < 2) {
                return Optional.empty();
            }
            stopIfCurrent(current);
            return Optional.empty();
        }
    }

    /** Stops {@code expected} only if it is still the running player: never tears down a newer one. */
    private synchronized void stopIfCurrent(Running expected) {
        if (running == expected) {
            stop();
        }
    }

    public synchronized void stop() {
        Running current = running;
        running = null;
        if (current == null) {
            return;
        }
        try {
            current.ipc().command(commandTimeout, "quit");
        } catch (IOException | MpvException _) {
            // already gone, or it closed the socket while quitting
        }
        current.ipc().close();
        current.process().terminate(Duration.ofSeconds(2));
        try {
            Files.deleteIfExists(socket);
        } catch (IOException _) {
            // The process and IPC channel are already closed; a stale socket is removed on next start.
        }
    }

    /** Stops playback for good: a play that reaches the player afterwards, still running for the closed session, fails. */
    @Override
    public synchronized void close() {
        closed = true;
        stop();
    }

    private Running require() throws IOException {
        Running current = running;
        if (current == null || !current.alive()) {
            throw new IOException("nothing is playing");
        }
        return current;
    }

    private boolean flag(Running current, String property) throws IOException {
        try {
            return current.ipc().command(commandTimeout, GET_PROPERTY, property).asBoolean(false);
        } catch (MpvException _) {
            return false;
        }
    }

    private Optional<Double> number(Running current, String property) throws IOException {
        try {
            JsonNode value = current.ipc().command(commandTimeout, GET_PROPERTY, property);
            return value.isNumber() ? Optional.of(value.asDouble(0)) : Optional.empty();
        } catch (MpvException _) {
            return Optional.empty();
        }
    }

    private String metadataTitle(Running current) throws IOException {
        try {
            JsonNode metadata = current.ipc().command(commandTimeout, GET_PROPERTY, "metadata");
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
