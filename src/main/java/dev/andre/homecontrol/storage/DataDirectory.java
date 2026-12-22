package dev.andre.homecontrol.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.stream.Stream;

/** The one place that knows the application's files under {@code /data}. */
// This filesystem service retains identity semantics; a record would introduce value equality and expose its path in toString.
@SuppressWarnings("java:S6206")
public final class DataDirectory {

    private static final Logger log = LoggerFactory.getLogger(DataDirectory.class);

    public static final String KEYSTORE = "keystore.p12";
    public static final String DEVICES = "devices.json";
    public static final String SECRETS = "secrets.json";
    public static final String SECRET_KEY = "secret.key";
    public static final String SOURCES = "sources.json";
    public static final String SPORTS = "sports.json";
    public static final String PINNED = "pinned.json";
    public static final String YOUTUBE_QUOTA = "youtube-quota.json";
    /** Hashes of the tokens that keep browsers logged in across restarts; losing it only logs them out. */
    public static final String LOGINS = "logins.json";
    /** Present while {@code home-control.security.reset-login} is set and has run once. */
    public static final String LOGIN_RESET = "login-reset.done";
    /** A directory: the installed themes and their catalog. */
    public static final String THEMES = "themes";
    /** Always empty: the running Home Control holds a lock on it ({@link #lock()}). */
    static final String LOCK_FILE = ".lock";
    /** Which Home Control holds the lock, for the message of a second one. */
    static final String LOCK_OWNER = ".lock-owner";

    private final Path path;
    private DataDirectoryLock lock;

    public DataDirectory(Path path) {
        this.path = path;
    }

    public Path path() {
        return path;
    }

    /** A file in this directory, named by one of this class's constants. */
    public Path resolve(String name) {
        return path.resolve(name);
    }

    public void verifyWritable() {
        try {
            Files.createDirectories(path);
            Path probe = Files.createTempFile(path, ".write-check-", ".tmp");
            Files.delete(probe);
        } catch (IOException e) {
            throw StorageException.cannotWrite("Data directory is not writable: " + path, e);
        }
    }

    /**
     * Fails if the directory holds anything this process may not read and write. The image ran
     * as root once and does not any more, so a directory an older version wrote belongs to root.
     * Without this check the first sign of that is a key file that "must hold 32 bytes".
     * A directory that does not exist yet is usable: {@link #lock()} creates it, or the first file stored.
     */
    public void verifyUsable() {
        if (Files.notExists(path)) {
            return;
        }
        firstUnusable().ifPresent(unusable -> {
            throw new UnusableDataDirectoryException(path, unusable, ProcessUser.current(), readOnly(unusable));
        });
    }

    /**
     * Keeps a second Home Control off this directory until {@link #unlock()}: fails with a
     * {@link DataDirectoryInUseException} if one already uses it. Best effort: a file system that does not support
     * locks, as some network shares, must not keep the app from starting.
     */
    public void lock() {
        lock(FileChannel::tryLock);
    }

    void lock(DataDirectoryLock.Locking locking) {
        try {
            lock = DataDirectoryLock.acquire(path, locking);
        } catch (IOException e) {
            log.warn("Could not lock the data directory {} ({}). Make sure that no second Home Control uses it: the"
                    + " two would overwrite each other's changes", path, e.toString());
        }
    }

    public void unlock() {
        if (lock != null) {
            lock.close();
            lock = null;
        }
    }

    private Optional<Path> firstUnusable() {
        if (!Files.isDirectory(path)) {
            return Optional.of(path);
        }
        try (Stream<Path> entries = Files.walk(path)) {
            return entries.filter(entry -> !usable(entry)).findFirst();
        } catch (IOException | UncheckedIOException _) {
            // A directory that cannot be listed is reported as a whole.
            return Optional.of(path);
        }
    }

    /** Whether the mount refuses the write. The file store misses a nested mount of the same disk, the refusal not. */
    private static boolean readOnly(Path entry) {
        try {
            entry.getFileSystem().provider().checkAccess(entry, AccessMode.WRITE);
            return false;
        } catch (IOException e) {
            return StorageException.saysReadOnly(e) || onReadOnlyMount(entry);
        }
    }

    /** For an entry of another user the refusal names only the owner, although a write would then fail on the mount. */
    private static boolean onReadOnlyMount(Path entry) {
        try {
            return Files.getFileStore(entry).isReadOnly();
        } catch (IOException _) {
            return false;
        }
    }

    private static boolean usable(Path entry) {
        boolean listable = !Files.isDirectory(entry) || Files.isExecutable(entry);
        return Files.isReadable(entry) && Files.isWritable(entry) && listable;
    }
}
