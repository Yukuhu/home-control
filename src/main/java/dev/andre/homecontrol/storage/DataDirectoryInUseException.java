package dev.andre.homecontrol.storage;

import java.nio.file.Path;

/** Another process holds the data directory's lock. */
public final class DataDirectoryInUseException extends RuntimeException {

    private final transient Path directory;

    /** {@code owner} is null when the other process left no name. */
    DataDirectoryInUseException(Path directory, DataDirectoryOwner owner) {
        super("Another Home Control" + (owner == null ? "" : " (" + owner.describe() + ")")
                + " is using the data directory " + directory);
        this.directory = directory;
    }

    /** What to do about it, for whoever starts the app. */
    public String remedy() {
        return "Two of them on one directory would overwrite each other's devices, pairings and settings, so this "
                + "one did not start. Stop the other one first; if it runs in a container, \"docker ps\" on its host "
                + "lists it. To run both, give each a data directory of its own (in a Compose file, the directory "
                + "mounted at " + directory + ").";
    }
}
