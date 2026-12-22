package dev.andre.homecontrol.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assumptions.assumeThat;

/** What a household reads when something under /data cannot be written: what went wrong, not always "check the mount". */
class StorageExceptionTest {

    private static final String WHAT = "Could not write the notes to /data/notes.json";

    private static String message(Exception cause) {
        StorageException failure = StorageException.cannotWrite(WHAT, cause);
        assertThat(failure).hasCause(cause);
        return failure.getMessage();
    }

    @ParameterizedTest
    @ValueSource(strings = {"No space left on device", "Disk quota exceeded"})
    void aFullDiskIsCalledFull(String reason) {
        String expected = WHAT + ": /data is full; free space on the host";

        assertThat(message(new FileSystemException("/data/.notes.json-1.tmp", null, reason))).isEqualTo(expected);
        assertThat(message(new IOException(reason))).as("as a channel's write reports it").isEqualTo(expected);
    }

    /** The words this test's system uses, not the ones the test expects: Linux's /dev/full is always full. */
    @Test
    void aRealFullDeviceIsCalledFull() throws IOException {
        Path full = Path.of("/dev/full");
        assumeThat(full).exists();
        try (FileChannel channel = FileChannel.open(full, StandardOpenOption.WRITE)) {
            ByteBuffer note = ByteBuffer.wrap(new byte[] {1});

            IOException failure = catchThrowableOfType(IOException.class, () -> channel.write(note));

            assertThat(message(failure)).endsWith("/data is full; free space on the host");
        }
    }

    @Test
    void aDirectoryOfAnotherUserIsHandedOverToTheOneTheAppRunsAs() {
        ProcessUser user = ProcessUser.current();

        assertThat(message(new AccessDeniedException("/data/.notes.json-1.tmp"))).isEqualTo(WHAT
                + ": Home Control runs as " + user.describe() + " and may not write there; on the host, run chown -R "
                + user.uid() + ":" + user.gid() + " on the directory mounted at /data");
    }

    @Test
    void aReadOnlyFileSystemIsNamed() {
        assertThat(message(new FileSystemException("/data/.notes.json-1.tmp", null, "Read-only file system")))
                .isEqualTo(WHAT + ": /data is mounted read-only; mount it writable again, and check the host's disk"
                        + " if nobody made it read-only");
    }

    @Test
    void anyOtherFailureKeepsTheGeneralAdvice() {
        assertThat(message(new IOException("Input/output error")))
                .isEqualTo(WHAT + "; check that /data is bind-mounted and writable");
        assertThat(message(new IOException()))
                .isEqualTo(WHAT + "; check that /data is bind-mounted and writable");
    }

    @Test
    void aWriteWithUsualReasonsOfItsOwnGivesItsOwnAdvice() {
        String what = "Could not write keystore /data/keystore.p12";

        assertThat(StorageException.cannotWrite(what, new IOException("odd"), "check file permissions"))
                .hasMessage(what + "; check file permissions");
        assertThat(StorageException.cannotWrite(what, new IOException("No space left on device"), "check file permissions"))
                .hasMessage(what + ": /data is full; free space on the host");
    }

    @Test
    void aReasonFurtherDownIsFoundToo() {
        var wrapped = new StorageException("Could not write the theme catalog", new IOException("No space left on device"));

        assertThat(message(wrapped)).endsWith("/data is full; free space on the host");
    }

    /** For the pages that name neither the file nor its directory, but whose household needs the same advice. */
    @Test
    void theAdviceGoesWithAnotherSentenceToo() {
        String saving = "Could not save sports settings";

        assertThat(StorageException.cannotWrite(WHAT, new IOException("No space left on device")).withAdvice(saving))
                .isEqualTo(saving + ": /data is full; free space on the host");
        assertThat(StorageException.cannotWrite(WHAT, new IOException("odd")).withAdvice(saving))
                .isEqualTo(saving + "; check that /data is bind-mounted and writable");
        assertThat(new StorageException("Could not read /data/sports.json; fix or delete it").withAdvice(saving))
                .as("no write failed").isEqualTo(saving);
    }
}
