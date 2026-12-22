package dev.andre.homecontrol.storage;

import dev.andre.homecontrol.HomeControlApplication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

@ExtendWith(OutputCaptureExtension.class)
class DataDirectoryLockTest {

    @TempDir
    Path dir;

    private List<String> files() throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(file -> file.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void theApplicationDoesNotStartOnADirectoryAnotherProcessUses(CapturedOutput output) throws Exception {
        SpringApplicationBuilder application = new SpringApplicationBuilder(HomeControlApplication.class);
        String[] arguments = {"--server.port=0", "--home-control.data-dir=" + dir};
        try (OtherHomeControl other = OtherHomeControl.on(dir)) {
            assertThat(other.answer()).isEqualTo(OtherHomeControl.LOCKED);
            List<String> before = files();

            assertThatThrownBy(() -> application.run(arguments)).hasRootCauseInstanceOf(DataDirectoryInUseException.class);

            assertThat(output.getAll()).contains("APPLICATION FAILED TO START")
                    .contains("Another Home Control (host " + DataDirectoryOwner.current().host() + ", process "
                            + other.pid() + ") is using the data directory " + dir + ".")
                    .contains("Stop the other one first")
                    .doesNotContain("\tat ");
            assertThat(files()).as("the refused start wrote nothing").isEqualTo(before);
        }

        // The other one was killed, which released its lock and left its name behind.
        try (ConfigurableApplicationContext started = new SpringApplicationBuilder(HomeControlApplication.class)
                .run(arguments)) {
            assertThat(started.isRunning()).isTrue();
            assertThat(DataDirectoryOwner.read(dir.resolve(".lock-owner"))).contains(DataDirectoryOwner.current());
            try (OtherHomeControl late = OtherHomeControl.on(dir)) {
                assertThat(late.answer()).startsWith("Another Home Control (host ");
            }
        }
        assertThat(files()).contains(".lock").doesNotContain(".lock-owner");
    }

    @Test
    void contextsOfOneProcessShareTheDirectoryUntilTheLastOneCloses() throws Exception {
        DataDirectory first = new DataDirectory(dir);
        DataDirectory second = new DataDirectory(dir.resolve("..").resolve(dir.getFileName()));
        first.lock();
        second.lock();
        first.unlock();
        first.unlock();

        try (OtherHomeControl other = OtherHomeControl.on(dir)) {
            assertThat(other.answer()).isEqualTo("Another Home Control (" + DataDirectoryOwner.current().describe()
                    + ") is using the data directory " + dir);
        }

        second.unlock();

        try (OtherHomeControl other = OtherHomeControl.on(dir)) {
            assertThat(other.answer()).isEqualTo(OtherHomeControl.LOCKED);
        }
    }

    @Test
    void theLockFileIsEmptyAndBothFilesAreOwnerOnly() throws Exception {
        assumeThat(dir.getFileSystem().supportedFileAttributeViews()).contains("posix");
        DataDirectory data = new DataDirectory(dir.resolve("new"));
        data.lock();
        try {
            assertThat(data.resolve(DataDirectory.LOCK_FILE)).isEmptyFile();
            for (String file : List.of(DataDirectory.LOCK_FILE, DataDirectory.LOCK_OWNER)) {
                assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(data.resolve(file))))
                        .as(file).isEqualTo("rw-------");
            }
        } finally {
            data.unlock();
        }
    }

    @Test
    void aFileSystemWithoutLocksIsUsedWithAWarning(CapturedOutput output) {
        DataDirectory data = new DataDirectory(dir);

        data.lock(channel -> {
            throw new IOException("No locks available");
        });

        assertThat(output.getAll()).contains("WARN").contains("Could not lock the data directory " + dir
                + " (java.io.IOException: No locks available)");
        assertThatCode(data::unlock).doesNotThrowAnyException();
    }

    @Test
    void anOwnerThatCannotBeNotedKeepsTheDirectoryLocked(CapturedOutput output) throws Exception {
        // A directory in its place cannot be replaced by a file, whoever runs the test.
        Files.createDirectories(dir.resolve(DataDirectory.LOCK_OWNER).resolve("not-empty"));
        DataDirectory data = new DataDirectory(dir);

        data.lock();

        assertThat(output.getAll()).contains("Could not note in " + dir.toRealPath() + " that this process uses it");
        try (OtherHomeControl other = OtherHomeControl.on(dir)) {
            assertThat(other.answer()).isEqualTo("Another Home Control is using the data directory " + dir);
        }

        data.unlock();

        assertThat(output.getAll()).contains("Could not clean up the lock on " + dir.toRealPath());
        try (OtherHomeControl other = OtherHomeControl.on(dir)) {
            assertThat(other.answer()).as("released all the same").isEqualTo(OtherHomeControl.LOCKED);
        }
    }

    /** A crash left its name behind and the disk is full: nobody can stop that process, so it must not be named. */
    @Test
    void aHolderWithoutRoomForItsNameDoesNotLeaveACrashedOnesName() throws Exception {
        new DataDirectoryOwner("dead-host", 17).write(dir.resolve(DataDirectory.LOCK_OWNER));
        try (OtherHomeControl other = OtherHomeControl.withoutRoomOn(dir)) {
            assertThat(other.answer()).isEqualTo(OtherHomeControl.LOCKED);
            DataDirectory data = new DataDirectory(dir);

            assertThatThrownBy(data::lock).isInstanceOf(DataDirectoryInUseException.class)
                    .hasMessage("Another Home Control is using the data directory " + dir);
        }
        assertThat(files()).containsExactly(DataDirectory.LOCK_FILE);
    }

    @Test
    void theOwnerIsReadBackAndADamagedNoteNamesNobody() throws Exception {
        Path note = dir.resolve("note");
        assertThat(DataDirectoryOwner.read(note)).isEmpty();

        new DataDirectoryOwner("nas", 17).write(note);
        assertThat(DataDirectoryOwner.read(note)).contains(new DataDirectoryOwner("nas", 17));

        for (String damaged : List.of("{\"host\":", "null", "{}", "{\"host\":\" \",\"pid\":17}")) {
            Files.writeString(note, damaged);
            assertThat(DataDirectoryOwner.read(note)).as(damaged).isEmpty();
        }
    }

    @Test
    void theHostNameIsTheSystemsOwnOrUnknown() throws Exception {
        Path file = Files.writeString(dir.resolve("hostname"), "nas\n");

        assertThat(DataDirectoryOwner.hostName(file)).isEqualTo("nas");
        assertThat(DataDirectoryOwner.hostName(dir.resolve("missing"))).isEqualTo("unknown");
    }

    @Test
    void theRemedyNamesBothWaysOut() {
        var failure = new DataDirectoryInUseException(Path.of("/data"), new DataDirectoryOwner("nas", 1));

        var analysis = new DataDirectoryInUseFailureAnalyzer()
                .analyze(new IllegalStateException("the context did not start", failure));

        assertThat(analysis.getDescription())
                .isEqualTo("Another Home Control (host nas, process 1) is using the data directory /data.");
        assertThat(analysis.getAction()).contains("Stop the other one first")
                .contains("give each a data directory of its own").contains("mounted at /data");
        assertThat(analysis.getCause()).isSameAs(failure);
    }
}
