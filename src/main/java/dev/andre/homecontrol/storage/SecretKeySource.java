package dev.andre.homecontrol.storage;

import dev.andre.homecontrol.crypto.Argon2id;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

/**
 * The AES-256 key of {@code secrets.json}. With {@code HOME_CONTROL_SECRET} set the key is
 * Argon2id(secret, salt); otherwise 32 random bytes in {@code secret.key}, created on the first
 * write so a device-only deployment never gets the file.
 */
public final class SecretKeySource {

    public static final String SOURCE_PASSPHRASE = "HOME_CONTROL_SECRET";
    public static final String SOURCE_KEY_FILE = "secret.key";
    static final int KEY_BYTES = 32;
    static final int SALT_BYTES = 16;
    /** The least a passphrase should have; see {@link SecretStore}. */
    static final int SHORTEST_PASSPHRASE = 16;
    /**
     * More than the login hash costs: a login guesses at the app's pace, while whoever has a copy of the file guesses
     * at their own. It is paid once per start.
     */
    static final int KDF_MEMORY_KIB = 65536;
    static final int KDF_ITERATIONS = 3;
    static final int KDF_PARALLELISM = 1;
    /**
     * What the container needs for that beside the app. Measured in the image: the process grew to about 300 MiB when
     * the first password was stored, a limit of 288 MiB just held it, and in 256 MiB the kernel killed it.
     */
    static final int CONTAINER_MIB = 384;
    private static final String RESTORE_KEY = "; restore that file from a backup. Without it ";

    /** What {@code secrets.json} records about its key. Salt and costs are set for the passphrase source only. */
    public record KeyHeader(String source, byte[] salt, int memoryKiB, int iterations, int parallelism) {
        @Override
        public boolean equals(Object other) {
            return other instanceof KeyHeader(var otherSource, var otherSalt, var otherMemoryKiB, var otherIterations,
                    var otherParallelism)
                    && Objects.equals(source, otherSource) && Arrays.equals(salt, otherSalt)
                    && memoryKiB == otherMemoryKiB && iterations == otherIterations && parallelism == otherParallelism;
        }

        @Override
        public int hashCode() {
            return Objects.hash(source, Arrays.hashCode(salt), memoryKiB, iterations, parallelism);
        }

        /** Whether guessing the passphrase costs less than under a header made today. */
        boolean weak() {
            return SOURCE_PASSPHRASE.equals(source) && (memoryKiB < KDF_MEMORY_KIB || iterations < KDF_ITERATIONS);
        }

        /** Only the salt's length: a printed header need not carry its bytes. */
        @Override
        public String toString() {
            return "KeyHeader[source=" + source + ", salt=" + (salt == null ? "none" : salt.length + " bytes")
                    + ", memoryKiB=" + memoryKiB + ", iterations=" + iterations + ", parallelism=" + parallelism + "]";
        }
    }

    record Keyed(KeyHeader header, SecretKey key) {
    }

    /** What the process may use: Java's heap, and everything together, which is the container's limit where it has one. */
    record Memory(long heapMiB, long totalMiB) {

        private static final long MIB = 1024L * 1024;

        // com.sun.management is a supported API, exported by jdk.management; java.lang.management has no memory size.
        @SuppressWarnings("java:S1191")
        static Memory available() {
            long total = ManagementFactory.getPlatformMXBean(com.sun.management.OperatingSystemMXBean.class)
                    .getTotalMemorySize();
            return new Memory(Runtime.getRuntime().maxMemory() / MIB, total / MIB);
        }
    }

    private final String passphrase;
    private final Path keyFile;
    private final SecureRandom random;
    private final Memory memory;
    private KeyHeader derivedFor;
    private SecretKey derivedKey;

    public SecretKeySource(String passphrase, Path keyFile, SecureRandom random) {
        this(passphrase, keyFile, random, Memory.available());
    }

    SecretKeySource(String passphrase, Path keyFile, SecureRandom random, Memory memory) {
        this.passphrase = passphrase;
        this.keyFile = keyFile;
        this.random = random;
        this.memory = memory;
    }

    public boolean usesPassphrase() {
        return passphrase != null && !passphrase.isBlank();
    }

    boolean hasShortPassphrase() {
        return usesPassphrase() && passphrase.length() < SHORTEST_PASSPHRASE;
    }

    synchronized SecretKey keyFor(KeyHeader header) {
        return switch (header.source()) {
            case SOURCE_PASSPHRASE -> {
                if (!usesPassphrase()) {
                    throw new StorageException("secrets.json is encrypted with HOME_CONTROL_SECRET, which is not set;"
                            + " set it to the value it had when the secrets were saved", null);
                }
                yield derive(header);
            }
            case SOURCE_KEY_FILE -> {
                if (!Files.exists(keyFile)) {
                    throw new StorageException("secrets.json is encrypted with " + keyFile + ", which is missing"
                            + RESTORE_KEY + startOver("secrets.json"), null);
                }
                yield readKeyFile(RESTORE_KEY + startOver("secret.key and secrets.json"));
            }
            default -> throw new StorageException("secrets.json names an unknown key source" + SecretStore.RESTORE, null);
        };
    }

    /**
     * What it costs when there is no backup, and how to go on without {@code files}. The Android TV keystore has to go
     * with them only if its password was one of the lost secrets: under a configured one it still opens, and the
     * pairings in it are good. The login comes first because without one the app lets everybody in.
     */
    static String startOver(String files) {
        return "every stored secret is lost, the login password and the TVs' pairing keys included. To start over, delete "
                + files + ", and keystore.p12 too unless you set its password yourself"
                + " (HOME_CONTROL_ANDROIDTV_KEYSTORE_PASSWORD). Then set the login password again, pair the TVs, reconnect"
                + " your content sources and create your workflows again";
    }

    /** The key for the next file: under {@code current}'s header where the passphrase made it, otherwise under a new one. */
    synchronized Keyed forWriting(KeyHeader current) {
        if (usesPassphrase()) {
            KeyHeader header = current != null && SOURCE_PASSPHRASE.equals(current.source())
                    ? current : newPassphraseHeader();
            return new Keyed(header, derive(header));
        }
        // The next file holds every secret anew, so here a key that cannot be read costs nothing.
        SecretKey key = Files.exists(keyFile) ? readKeyFile("; delete it, and a new one is made") : createKeyFile();
        return new Keyed(new KeyHeader(SOURCE_KEY_FILE, null, 0, 0, 0), key);
    }

    private KeyHeader newPassphraseHeader() {
        byte[] salt = new byte[SALT_BYTES];
        random.nextBytes(salt);
        return new KeyHeader(SOURCE_PASSPHRASE, salt, KDF_MEMORY_KIB, KDF_ITERATIONS, KDF_PARALLELISM);
    }

    private SecretKey derive(KeyHeader header) {
        if (derivedFor != null && Arrays.equals(derivedFor.salt(), header.salt())
                && derivedFor.memoryKiB() == header.memoryKiB() && derivedFor.iterations() == header.iterations()
                && derivedFor.parallelism() == header.parallelism()) {
            return derivedKey;
        }
        requireMemoryFor(header);
        byte[] secret = passphrase.getBytes(StandardCharsets.UTF_8);
        byte[] key = Argon2id.derive(secret, header.salt(),
                header.memoryKiB(), header.iterations(), header.parallelism(), KEY_BYTES);
        Arrays.fill(secret, (byte) 0);
        derivedFor = header;
        derivedKey = new SecretKeySpec(key, "AES");
        Arrays.fill(key, (byte) 0);
        return derivedKey;
    }

    /**
     * Argon2 holds all its memory at once, and Java keeps much of it afterwards. In a container without that room the
     * kernel kills the app, and in a heap without it the JVM exits (Dockerfile); the restart policy then starts it only
     * to end the same way. So it is refused first, with the way out. A header from before today's costs opens in less,
     * as it always did.
     */
    private void requireMemoryFor(KeyHeader header) {
        if (memory.totalMiB() < CONTAINER_MIB && !header.weak()) {
            throw StorageException.refused("HOME_CONTROL_SECRET needs a container with at least " + CONTAINER_MIB
                    + " MiB of memory, and this one has " + memory.totalMiB() + " MiB: raise its memory limit");
        }
        long neededMiB = header.memoryKiB() * 7L / (4 * 1024);
        if (memory.heapMiB() < neededMiB) {
            throw StorageException.refused("HOME_CONTROL_SECRET needs a Java heap of at least " + neededMiB
                    + " MiB, and this one has " + memory.heapMiB() + " MiB: set JDK_JAVA_OPTIONS=-Xmx"
                    + header.memoryKiB() / 512 + "m or more");
        }
    }

    /** {@code remedy} ends the message about a damaged file: what to do depends on what the key is needed for. */
    private SecretKey readKeyFile(String remedy) {
        String damaged = keyFile + " does not hold " + KEY_BYTES + " base64-encoded bytes" + remedy;
        byte[] key;
        try {
            key = Base64.getDecoder().decode(Files.readString(keyFile, StandardCharsets.US_ASCII).strip());
        } catch (IOException | IllegalArgumentException _) {
            // no cause: a decoding error could quote the file's content
            throw new StorageException(damaged, null);
        }
        try {
            if (key.length != KEY_BYTES) {
                throw new StorageException(damaged, null);
            }
            return new SecretKeySpec(key, "AES");
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private SecretKey createKeyFile() {
        byte[] key = new byte[KEY_BYTES];
        random.nextBytes(key);
        try {
            AtomicFiles.write(keyFile, (Base64.getEncoder().encodeToString(key) + "\n").getBytes(StandardCharsets.US_ASCII), false);
            return new SecretKeySpec(key, "AES");
        } catch (IOException e) {
            throw StorageException.cannotWrite("Could not create " + keyFile, e);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }
}
