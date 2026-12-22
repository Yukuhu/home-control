package dev.andre.homecontrol.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * An exclusive lock on a data directory's empty {@code .lock} file. Every store reads its file once and then writes
 * what it has in memory, so two processes on one directory would overwrite each other's changes. The system releases
 * the lock when the process ends, however it ends, so a crash leaves nothing to clean up.
 *
 * <p>One JVM shares one lock per directory, which the last holder releases: several application contexts of a test run
 * may use the same directory. It also has to open the file only once, for closing any channel on a file releases every
 * lock its process holds on it on Linux.
 */
final class DataDirectoryLock implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DataDirectoryLock.class);
    private static final Set<OpenOption> OPEN = Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    /** What this JVM holds, by the directory's real path; also the monitor of every holder count. */
    private static final Map<Path, DataDirectoryLock> HELD = new HashMap<>();

    /** {@link FileChannel#tryLock()}, or a test's file system that refuses locks. */
    @FunctionalInterface
    interface Locking {
        FileLock tryLock(FileChannel channel) throws IOException;
    }

    private final Path directory;
    private final FileLock lock;
    private int holders;

    private DataDirectoryLock(Path directory, FileLock lock) {
        this.directory = directory;
        this.lock = lock;
    }

    /**
     * Fails with a {@link DataDirectoryInUseException} while another process holds the directory, and with an
     * {@link IOException} where the file system cannot tell.
     */
    static DataDirectoryLock acquire(Path directory, Locking locking) throws IOException {
        Files.createDirectories(directory);
        Path real = directory.toRealPath();
        synchronized (HELD) {
            DataDirectoryLock held = HELD.get(real);
            if (held == null) {
                held = new DataDirectoryLock(real, lock(directory, locking));
                HELD.put(real, held);
                held.nameOwner();
            }
            held.holders++;
            return held;
        }
    }

    private static FileLock lock(Path directory, Locking locking) throws IOException {
        FileChannel channel = open(directory.resolve(DataDirectory.LOCK_FILE));
        FileLock lock = null;
        try {
            lock = locking.tryLock(channel);
        } finally {
            if (lock == null) {
                channel.close();
            }
        }
        if (lock == null) {
            throw new DataDirectoryInUseException(directory,
                    DataDirectoryOwner.read(directory.resolve(DataDirectory.LOCK_OWNER)).orElse(null));
        }
        return lock;
    }

    /** Not through {@link AtomicFiles}: the lock is on the file itself, so it must stay the same file. */
    private static FileChannel open(Path file) throws IOException {
        List<FileAttribute<?>> ownerOnly = file.getFileSystem().supportedFileAttributeViews().contains("posix")
                ? List.of(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) : List.of();
        return FileChannel.open(file, OPEN, ownerOnly.toArray(new FileAttribute<?>[0]));
    }

    /**
     * Without it a second start is refused all the same, only without a name. A name that a crash left behind goes
     * first, which needs no room on the disk: it must not stand for this process when its own cannot be written.
     */
    private void nameOwner() {
        Path note = directory.resolve(DataDirectory.LOCK_OWNER);
        try {
            Files.deleteIfExists(note);
            DataDirectoryOwner.current().write(note);
        } catch (IOException e) {
            log.warn("Could not note in {} that this process uses it: {}", directory, e.toString());
        }
    }

    @Override
    public void close() {
        synchronized (HELD) {
            holders--;
            if (holders > 0) {
                return;
            }
            HELD.remove(directory);
            try (var _ = lock.acquiredBy()) {
                Files.deleteIfExists(directory.resolve(DataDirectory.LOCK_OWNER));
            } catch (IOException e) {
                log.warn("Could not clean up the lock on {}: {}", directory, e.toString());
            }
        }
    }
}
