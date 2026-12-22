package dev.andre.homecontrol.testsupport;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assumptions.assumeThat;

/**
 * Directories the system itself refuses to write in, and what a household must then read: a store whose failed write
 * only says "check the mount" does not ask {@code StorageException.cannotWrite} for the reason.
 */
public final class RefusedWrites {

    private RefusedWrites() {
    }

    /** Nobody can create a file in /sys: a container mounts it read-only, and elsewhere it takes none. */
    public static Path directory() {
        Path sys = Path.of("/sys");
        assumeThat(sys).isDirectory();
        return sys;
    }

    /**
     * What {@code write} throws while {@code directory} belongs to another user, who lets this one read its files. Root
     * may write everywhere, so a test run as root skips the rest.
     */
    public static Throwable whileReadOnly(Path directory, ThrowingCallable write) throws Exception {
        assumeThat(System.getProperty("user.name")).as("root may write everywhere").isNotEqualTo("root");
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            return catchThrowable(write);
        } finally {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    /** {@code what} could not be done, and why: of the reasons, the two that these directories give. */
    public static Consumer<Throwable> saysWhy(String what) {
        return failure -> {
            assertThat(failure).hasMessageStartingWith(what + ": ");
            assertThat(failure.getMessage()).containsAnyOf("/data is mounted read-only", "chown -R ");
        };
    }
}
