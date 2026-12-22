package dev.andre.homecontrol.storage;

import dev.andre.homecontrol.config.Json;
import tools.jackson.core.JacksonException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * The process that holds a data directory's lock. It writes itself to {@code .lock-owner}, beside the lock, so that a
 * second Home Control can say which one it found. In a container the host is the container's id, unless it uses the
 * host's network or sets a name.
 */
record DataDirectoryOwner(String host, long pid) {

    /** What the system calls this machine or container, without asking the network's name service. */
    private static final Path HOST_NAME = Path.of("/proc/sys/kernel/hostname");

    static DataDirectoryOwner current() {
        return new DataDirectoryOwner(hostName(HOST_NAME), ProcessHandle.current().pid());
    }

    static String hostName(Path file) {
        try {
            return Files.readString(file).strip();
        } catch (IOException _) {
            return "unknown";
        }
    }

    /** Empty when the holder has not written it yet, or could not, and when what is there names no host. */
    static Optional<DataDirectoryOwner> read(Path file) {
        try {
            return Optional.ofNullable(Json.MAPPER.readValue(Files.readAllBytes(file), DataDirectoryOwner.class))
                    .filter(owner -> owner.host() != null && !owner.host().isBlank());
        } catch (IOException | JacksonException _) {
            return Optional.empty();
        }
    }

    void write(Path file) throws IOException {
        AtomicFiles.write(file, Json.MAPPER.writeValueAsBytes(this), true);
    }

    String describe() {
        return "host " + host + ", process " + pid;
    }
}
