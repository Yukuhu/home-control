package dev.andre.homecontrol.storage;

import dev.andre.homecontrol.testsupport.RefusedWrites;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class SecretKeySourceTest {

    private static final String PASSPHRASE = "correct horse battery staple";

    @TempDir
    Path dir;

    private SecretKeySource source(String passphrase) {
        return new SecretKeySource(passphrase, dir.resolve("secret.key"), new SecureRandom());
    }

    @Test
    void aKeyFileIsCreatedOnlyWhenWritingAndReusedAfterwards() throws Exception {
        assertThat(source(null).usesPassphrase()).isFalse();
        assertThat(source("").usesPassphrase()).isFalse();
        assertThat(source("   ").usesPassphrase()).isFalse();
        assertThat(Files.exists(dir.resolve("secret.key"))).isFalse();

        SecretKeySource keys = source(null);
        SecretKeySource.Keyed first = keys.forWriting(null);
        SecretKeySource.Keyed second = keys.forWriting(null);

        assertThat(second.key()).isEqualTo(first.key());
        assertThat(first.header().source()).isEqualTo(SecretKeySource.SOURCE_KEY_FILE);
        try (var files = Files.list(dir)) {
            assertThat(files.map(p -> p.getFileName().toString())).containsExactly("secret.key");
        }
        assertThat(source(null).keyFor(first.header())).isEqualTo(first.key());
    }

    @Test
    void aPassphraseKeepsItsSaltAcrossWrites() {
        SecretKeySource keys = source(PASSPHRASE);

        SecretKeySource.Keyed first = keys.forWriting(null);
        SecretKeySource.Keyed second = keys.forWriting(first.header());

        assertThat(first.header().source()).isEqualTo(SecretKeySource.SOURCE_PASSPHRASE);
        assertThat(second.header().salt()).isEqualTo(first.header().salt());
        assertThat(second.key()).isEqualTo(first.key());

        SecretKeySource.KeyHeader keyFileHeader = new SecretKeySource.KeyHeader(SecretKeySource.SOURCE_KEY_FILE, null, 0, 0, 0);
        SecretKeySource.Keyed migrated = keys.forWriting(keyFileHeader);
        assertThat(migrated.header().source()).isEqualTo(SecretKeySource.SOURCE_PASSPHRASE);
        assertThat(migrated.header().salt()).hasSize(16);
        assertThat(Files.exists(dir.resolve("secret.key"))).isFalse();
    }

    /** Whoever holds a copy of the file can guess for as long as they like, unlike at the login. */
    @Test
    void aNewPassphraseHeaderMakesEveryGuessCost64MiBAndThreePasses() {
        SecretKeySource.KeyHeader header = source(PASSPHRASE).forWriting(null).header();

        assertThat(header.memoryKiB()).isEqualTo(65536);
        assertThat(header.iterations()).isEqualTo(3);
    }

    @ParameterizedTest
    @CsvSource({"19456, 2, true", "65536, 2, true", "19456, 3, true", "65536, 3, false", "262144, 4, false"})
    void aPassphraseHeaderIsWeakWhenEitherOfItsCostsIsBelowTodays(int memoryKiB, int iterations, boolean weak) {
        assertThat(passphraseHeader(memoryKiB, iterations).weak()).isEqualTo(weak);
    }

    @Test
    void aKeyFileHoldsARandomKeyNobodyCanGuess() {
        assertThat(source(null).forWriting(null).header().weak()).isFalse();
    }

    /** The kernel would kill the app, at every start again: a reason is worth more than that. */
    @Test
    void aContainerTooSmallForTheKeyDerivationIsAReasonNotAKill() {
        // What Java gives itself in a container limited to 256 MB: the heap alone looks large enough.
        SecretKeySource small = sourceWith(new SecretKeySource.Memory(121, 256));
        var today = passphraseHeader(65536, 3);
        var weaker = passphraseHeader(19456, 2);

        String reason = "HOME_CONTROL_SECRET needs a container with at least 384 MiB of memory, and this one has"
                + " 256 MiB: raise its memory limit";
        assertThatThrownBy(() -> small.forWriting(null)).isInstanceOf(StorageException.class).hasMessage(reason);
        assertThatThrownBy(() -> small.keyFor(today)).isInstanceOf(StorageException.class).hasMessage(reason);
        assertThat(small.keyFor(weaker)).as("an older file opens in less, as it always did").isNotNull();
    }

    @Test
    void aContainerOf384MibHoldsTheKeyDerivationWithTheHeapJavaGivesIt() {
        assertThat(sourceWith(new SecretKeySource.Memory(121, 384)).forWriting(null).header().weak()).isFalse();
    }

    /** Java would run out of memory and exit (Dockerfile). In a large container only an option makes it so small. */
    @Test
    void aHeapTooSmallForTheKeyDerivationIsAReasonNotAnExit() {
        SecretKeySource small = sourceWith(new SecretKeySource.Memory(64, 1024));
        var weaker = passphraseHeader(19456, 2);

        assertThatThrownBy(() -> small.forWriting(null))
                .isInstanceOf(StorageException.class)
                .hasMessage("HOME_CONTROL_SECRET needs a Java heap of at least 112 MiB, and this one has 64 MiB:"
                        + " set JDK_JAVA_OPTIONS=-Xmx128m or more");
        assertThat(small.keyFor(weaker)).as("an existing file asks for less").isNotNull();
    }

    /** Sports and Workflows name no files, so what they show of a refusal is its advice alone. */
    @ParameterizedTest
    @CsvSource({"121, 256", "64, 1024"})
    void aPageThatNamesNoFilesSaysWhatToDoAboutTooLittleMemoryToo(long heapMiB, long totalMiB) {
        SecretKeySource small = sourceWith(new SecretKeySource.Memory(heapMiB, totalMiB));

        StorageException refusal = catchThrowableOfType(StorageException.class, () -> small.forWriting(null));

        assertThat(refusal.withAdvice("Could not save the workflow"))
                .isEqualTo("Could not save the workflow. " + refusal.getMessage());
    }

    @Test
    void readsTheMemoryThisProcessHas() {
        var memory = SecretKeySource.Memory.available();

        assertThat(memory.heapMiB()).isEqualTo(Runtime.getRuntime().maxMemory() / (1024 * 1024));
        assertThat(memory.totalMiB()).isGreaterThan(memory.heapMiB());
    }

    private SecretKeySource sourceWith(SecretKeySource.Memory memory) {
        return new SecretKeySource(PASSPHRASE, dir.resolve("secret.key"), new SecureRandom(), memory);
    }

    private static SecretKeySource.KeyHeader passphraseHeader(int memoryKiB, int iterations) {
        return new SecretKeySource.KeyHeader(SecretKeySource.SOURCE_PASSPHRASE, new byte[16], memoryKiB, iterations, 1);
    }

    /** Empty, too short, and not Base64: what the last one holds could be a password, so it is not quoted. */
    @ParameterizedTest
    @ValueSource(strings = {"", "AAAAAAAAAAAAAAAAAAAAAA==\n", "pasted-by-mistake: hunter2 %%%\n"})
    void aDamagedKeyFileSaysWhatToDoAndNotWhatItHolds(String content) throws Exception {
        Path file = Files.writeString(dir.resolve("secret.key"), content);
        var keySource = source(null);
        var header = new SecretKeySource.KeyHeader(SecretKeySource.SOURCE_KEY_FILE, null, 0, 0, 0);

        assertThatThrownBy(() -> keySource.keyFor(header)).as("secrets.json needs this key")
                .isInstanceOf(StorageException.class)
                .hasMessage(file + " does not hold 32 base64-encoded bytes; restore that file from a backup. Without it"
                        + " every stored secret is lost, the login password and the TVs' pairing keys included. To start"
                        + " over, delete secret.key and secrets.json, and keystore.p12 too unless you set its password"
                        + " yourself (HOME_CONTROL_ANDROIDTV_KEYSTORE_PASSWORD). Then set the login password again, pair"
                        + " the TVs, reconnect your content sources and create your workflows again")
                .hasNoCause();
        assertThatThrownBy(() -> keySource.forWriting(null)).as("everything is encrypted anew")
                .isInstanceOf(StorageException.class)
                .hasMessage(file + " does not hold 32 base64-encoded bytes; delete it, and a new one is made")
                .hasNoCause();
    }

    @Test
    void anUnknownKeySourceIsNamed() {
        var header = new SecretKeySource.KeyHeader("vault", null, 0, 0, 0);

        var keySource = source(PASSPHRASE);
        assertThatThrownBy(() -> keySource.keyFor(header))
                .isInstanceOf(StorageException.class)
                .hasMessageStartingWith("secrets.json names an unknown key source; restore it from a backup");
    }

    @Test
    void aKeyFileThatCannotBeCreatedPointsAtTheDataDirectory() throws Exception {
        Files.writeString(dir.resolve("not-a-directory"), "x");
        var unwritable = new SecretKeySource(null, dir.resolve("not-a-directory/secret.key"), new SecureRandom());

        assertThatThrownBy(() -> unwritable.forWriting(null))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("Could not create")
                .hasMessageContaining("check that /data is bind-mounted and writable");
    }

    @Test
    void aKeyFileThatMayNotBeCreatedSaysWhy() {
        Path file = RefusedWrites.directory().resolve("secret.key");
        var refused = new SecretKeySource(null, file, new SecureRandom());

        assertThatThrownBy(() -> refused.forWriting(null))
                .isInstanceOf(StorageException.class)
                .satisfies(RefusedWrites.saysWhy("Could not create " + file));
    }
}
