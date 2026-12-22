package dev.andre.homecontrol.storage;

import java.nio.file.Path;

/** The data directory holds something that the user this process runs as may not read and write. */
public final class UnusableDataDirectoryException extends RuntimeException {

    private final transient Path directory;
    private final transient Path unusable;
    private final String owner;
    private final boolean root;

    public UnusableDataDirectoryException(Path directory, Path unusable, ProcessUser user) {
        super("The data directory " + directory + " cannot be used: this process, running as " + user.describe()
                + ", may not read and write " + unusable);
        this.directory = directory;
        this.unusable = unusable;
        this.owner = user.owner();
        this.root = user.uid() == 0;
    }

    public Path directory() {
        return directory;
    }

    public Path unusable() {
        return unusable;
    }

    /** What to do about it, for whoever starts the app. */
    public String remedy() {
        if (root) {
            return "Root may use the files of other users only with the capability DAC_OVERRIDE, which the Compose "
                    + "and CasaOS files take away. Hand the directory over to root, on the host:\n\n"
                    + chown()
                    + "Or start the container as the user the directory belongs to, for example with --user 1000:1000 "
                    + "(in a Compose file: user: \"1000:1000\").";
        }
        return "The container image runs as user 1000, not as root as older versions did. "
                + "Hand a directory that an older version wrote over to the user this process runs as, on the host:\n\n"
                + chown()
                + "To keep running as root instead, start the container with --user 0:0 "
                + "(in a Compose file: user: \"0:0\").";
    }

    private String chown() {
        return "    chown -R " + owner + " <the directory mounted at " + directory + ">\n\n";
    }
}
