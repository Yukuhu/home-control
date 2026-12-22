package dev.andre.homecontrol.storage;

import java.nio.file.AccessDeniedException;
import java.util.List;
import java.util.Optional;

/** A file under /data that cannot be read or written. The message is for the household: what failed, and what to do. */
public final class StorageException extends RuntimeException {

    /** How Linux says that there is no room, or none left for this user. */
    private static final List<String> FULL = List.of("No space left on device", "Disk quota exceeded");
    private static final String READ_ONLY = "Read-only file system";
    static final String MOUNTED_READ_ONLY = "/data is mounted read-only; mount it writable again, and check the host's"
            + " disk if nobody made it read-only";

    /** What to do about it, as {@link #withAdvice} appends it; empty when only the message says it. */
    private final String advice;

    public StorageException(String message) {
        super(message);
        this.advice = "";
    }

    public StorageException(String message, Throwable cause) {
        this(message, "", cause);
    }

    private StorageException(String message, String advice, Throwable cause) {
        super(message, cause);
        this.advice = advice;
    }

    /**
     * {@code sentence}, such as "Could not save the workflow", with the advice for a write that failed or was refused:
     * for a page that shows no file names. Without one, as when a file could not be read, it is the sentence alone.
     */
    public String withAdvice(String sentence) {
        return sentence + advice;
    }

    /**
     * For every write under /data that failed. {@code what} names it, such as "Could not write the pins to
     * /data/pinned.json", and the message goes on with what the cause calls for: free space, another owner or a
     * writable mount. When it says none of these, the mount is the first thing to check.
     */
    public static StorageException cannotWrite(String what, Exception cause) {
        return cannotWrite(what, cause, "check that /data is bind-mounted and writable");
    }

    /** As {@link #cannotWrite(String, Exception)}, for a write that usually fails for a reason of its own. */
    public static StorageException cannotWrite(String what, Exception cause, String otherwise) {
        String advice = remedy(cause).map(remedy -> ": " + remedy).orElse("; " + otherwise);
        return new StorageException(what + advice, advice, cause);
    }

    /**
     * For what is refused before anything is written. {@code reason} says why and what to do about it, and names no
     * file, so {@link #withAdvice} gives it whole.
     */
    static StorageException refused(String reason) {
        return new StorageException(reason, ". " + reason, null);
    }

    /** Whether a refused write was refused by a read-only mount, whoever owns the file. */
    static boolean saysReadOnly(Throwable refused) {
        return String.valueOf(refused.getMessage()).contains(READ_ONLY);
    }

    private static Optional<String> remedy(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            String reason = String.valueOf(cause.getMessage());
            if (FULL.stream().anyMatch(reason::contains)) {
                return Optional.of("/data is full; free space on the host");
            }
            if (saysReadOnly(cause)) {
                return Optional.of(MOUNTED_READ_ONLY);
            }
            if (cause instanceof AccessDeniedException) {
                ProcessUser user = ProcessUser.current();
                return Optional.of("Home Control runs as " + user.describe() + " and may not write there; on the host,"
                        + " run " + user.chown() + " on the directory mounted at /data");
            }
        }
        return Optional.empty();
    }
}
