package dev.andre.homecontrol.storage;

import dev.andre.homecontrol.testsupport.RefusedWrites;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

class DataDirectoryTest {

    @TempDir
    Path dir;

    @Test
    void createsAndVerifiesAWritableDirectoryWithoutLeavingAProbe() throws Exception {
        Path data = dir.resolve("data");

        new DataDirectory(data).verifyWritable();

        assertThat(data).isDirectory();
        try (var files = Files.list(data)) {
            assertThat(files).isEmpty();
        }
    }

    @Test
    void namesTheBlockedPathWhenTheDirectoryCannotBeCreated() throws Exception {
        Path blocked = dir.resolve("not-a-directory");
        Files.writeString(blocked, "occupied");

        var dataDirectory = new DataDirectory(blocked);
        assertThatThrownBy(dataDirectory::verifyWritable)
                .isInstanceOf(StorageException.class)
                .hasMessageContaining(blocked.toString())
                .hasMessageContaining("bind-mounted")
                .hasCauseInstanceOf(Exception.class);
    }

    @Test
    void aDirectoryThatMayNotBeWrittenSaysWhy() {
        Path refused = RefusedWrites.directory();

        assertThatThrownBy(new DataDirectory(refused)::verifyWritable)
                .isInstanceOf(StorageException.class)
                .satisfies(RefusedWrites.saysWhy("Data directory is not writable: " + refused));
    }

    @Test
    void aDirectoryThatDoesNotExistYetIsUsableAndIsNotCreated() {
        Path data = dir.resolve("data");

        assertThatCode(new DataDirectory(data)::verifyUsable).doesNotThrowAnyException();

        assertThat(data).doesNotExist();
    }

    @Test
    void aDirectoryWhoseFilesThisProcessMayReadAndWriteIsUsable() throws Exception {
        Files.writeString(dir.resolve("devices.json"), "[]");
        Files.writeString(Files.createDirectory(dir.resolve("nested")).resolve("secret.key"), "key");

        assertThatCode(new DataDirectory(dir)::verifyUsable).doesNotThrowAnyException();
    }

    @Test
    void aFileOfAnotherOwnerIsNamedWithTheWayToHandItOver() throws Exception {
        assumeFalse(runsAsRoot(), "root may read and write every file");
        Path key = Files.writeString(dir.resolve("secret.key"), "key");
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("---------"));
        // A file this process created belongs to the user and group it runs as.
        Object uid = Files.getAttribute(key, "unix:uid");
        Object gid = Files.getAttribute(key, "unix:gid");

        assertThatThrownBy(new DataDirectory(dir)::verifyUsable)
                .isInstanceOfSatisfying(UnusableDataDirectoryException.class, failure -> {
                    assertThat(failure.directory()).isEqualTo(dir);
                    assertThat(failure.unusable()).isEqualTo(key);
                    assertThat(failure).hasMessageContaining(dir.toString()).hasMessageContaining(key.toString());
                    // Whole ids: a gid of 1000 must not pass for 100.
                    assertThat(failure.getMessage()).containsPattern("uid " + uid + ", gid " + gid + "\\b");
                    assertThat(failure.remedy()).contains("chown -R " + uid + ":" + gid + " <the directory mounted at " + dir)
                            .contains("--user 0:0");
                });
    }

    @Test
    void theIdsComeFromAFileTheProcessOwnsOrElseFromTheSystem() throws Exception {
        Path owned = Files.writeString(dir.resolve("owned"), "");

        assertThat(ProcessUser.of(owned)).isEqualTo(new ProcessUser(System.getProperty("user.name"),
                ((Number) Files.getAttribute(owned, "unix:uid")).longValue(),
                ((Number) Files.getAttribute(owned, "unix:gid")).longValue()));
        assertThat(ProcessUser.of(dir.resolve("missing")).uid())
                .isEqualTo(((Number) Files.getAttribute(owned, "unix:uid")).longValue());
    }

    @Test
    void aUserWithoutANameIsNamedByItsIdsAndTheRemedyHandsTheDirectoryToThem() {
        for (String unnamed : new String[] {null, "?"}) {
            var failure = new UnusableDataDirectoryException(Path.of("/data"), Path.of("/data/secret.key"),
                    new ProcessUser(unnamed, 1001, 1002), false);

            assertThat(failure).hasMessage("The data directory /data cannot be used: this process, running as "
                    + "uid 1001, gid 1002, may not read and write /data/secret.key");
            assertThat(failure.remedy()).contains("chown -R 1001:1002 <the directory mounted at /data>");
        }
    }

    @Test
    void rootThatMayNotUseTheDirectoryIsNotToldToRunAsRoot() {
        // The Compose and CasaOS files drop the capability that lets root use every file.
        var failure = new UnusableDataDirectoryException(Path.of("/data"), Path.of("/data"),
                new ProcessUser("root", 0, 0), false);

        assertThat(failure.remedy()).contains("DAC_OVERRIDE")
                .contains("chown -R 0:0 <the directory mounted at /data>")
                .contains("--user 1000:1000")
                .doesNotContain("--user 0:0");
    }

    @Test
    void aReadOnlyMountIsNotBlamedOnTheOwner() {
        var failure = new UnusableDataDirectoryException(Path.of("/data"), Path.of("/data"),
                new ProcessUser("root", 0, 0), true);

        assertThat(failure.remedy()).startsWith("/data is mounted read-only; mount it writable again")
                .doesNotContain("chown", "DAC_OVERRIDE");
    }

    /** /sys: a container mounts it read-only, and elsewhere it belongs to root. */
    @Test
    void aStartNamesTheReasonTheSystemGivesForRefusingTheDirectory() {
        Path refused = RefusedWrites.directory();
        assumeFalse(Files.isWritable(refused), "root may write to a /sys that is not mounted read-only");

        assertThatThrownBy(new DataDirectory(refused)::verifyUsable)
                .isInstanceOfSatisfying(UnusableDataDirectoryException.class, failure -> {
                    boolean readOnly = failure.remedy().contains("/data is mounted read-only");
                    assertThat(failure.remedy().contains("chown -R ")).isNotEqualTo(readOnly);
                    assertThat(StorageException.saysReadOnly(catchThrowable(() ->
                            Files.createTempFile(refused, "write", null)))).isEqualTo(readOnly);
                });
    }

    @Test
    void aFailedStartSaysWhatIsWrongAndWhatToDoInsteadOfAStackTrace() {
        var failure = new UnusableDataDirectoryException(Path.of("/data"), Path.of("/data/secret.key"),
                new ProcessUser("ubuntu", 1000, 1000), false);

        var analysis = new UnusableDataDirectoryFailureAnalyzer()
                .analyze(new IllegalStateException("the context did not start", failure));

        assertThat(analysis.getDescription()).isEqualTo("The data directory /data cannot be used: "
                + "this process, running as ubuntu (uid 1000, gid 1000), may not read and write /data/secret.key.");
        assertThat(analysis.getAction()).isEqualTo(failure.remedy());
        assertThat(analysis.getCause()).isSameAs(failure);
    }

    @Test
    void aFileThatCanBeReadButNotWrittenIsNotUsable() throws Exception {
        assumeFalse(runsAsRoot(), "root may read and write every file");
        Path devices = Files.writeString(dir.resolve("devices.json"), "[]");
        Files.setPosixFilePermissions(devices, PosixFilePermissions.fromString("r--r--r--"));

        assertThatThrownBy(new DataDirectory(dir)::verifyUsable).hasMessageContaining(devices.toString());
    }

    @Test
    void aDirectoryThatCannotBeWrittenToIsNotUsable() throws Exception {
        assumeFalse(runsAsRoot(), "root may read and write every file");
        Path data = Files.createDirectory(dir.resolve("data"));
        Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assertThatThrownBy(new DataDirectory(data)::verifyUsable)
                    .isInstanceOf(UnusableDataDirectoryException.class)
                    .hasMessageContaining(data.toString());
        } finally {
            Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @Test
    void aPathThatIsNotADirectoryIsNotUsable() throws Exception {
        Path blocked = Files.writeString(dir.resolve("not-a-directory"), "occupied");

        assertThatThrownBy(new DataDirectory(blocked)::verifyUsable)
                .isInstanceOf(UnusableDataDirectoryException.class)
                .hasMessageContaining(blocked.toString());
    }

    @Test
    void resolvesItsFilesInsideItself() {
        DataDirectory data = new DataDirectory(dir);

        assertThat(data.path()).isEqualTo(dir);
        assertThat(data.resolve(DataDirectory.SECRETS)).isEqualTo(dir.resolve("secrets.json"));
        assertThat(List.of(DataDirectory.KEYSTORE, DataDirectory.DEVICES, DataDirectory.SECRETS,
                DataDirectory.SECRET_KEY, DataDirectory.SOURCES, DataDirectory.SPORTS, DataDirectory.PINNED,
                DataDirectory.YOUTUBE_QUOTA, DataDirectory.LOGINS)).containsExactly("keystore.p12", "devices.json",
                "secrets.json", "secret.key", "sources.json", "sports.json", "pinned.json", "youtube-quota.json",
                "logins.json");
    }

    private static boolean runsAsRoot() {
        return "root".equals(System.getProperty("user.name"));
    }
}
