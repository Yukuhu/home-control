package dev.andre.homecontrol.storage;

import dev.andre.homecontrol.config.Json;
import dev.andre.homecontrol.core.DeviceSecrets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * API keys, tokens, device credentials and the login hash, encrypted with AES-256-GCM in {@code secrets.json}
 * (spec §8, §9). Two kinds of secrets: names starting with {@code device.} are device secrets, which never need the
 * login; every other name is an account credential. Invariant: account credentials exist only while a login exists.
 * The login is set and removed on purpose; it never disappears with the last secret. No message or log line carries
 * a secret, the hash or the key.
 */
public class SecretStore implements DeviceSecrets {

    private static final String LOGIN = "login";
    private static final String VERSION_KEY = "version";

    private static final Logger log = LoggerFactory.getLogger(SecretStore.class);

    static final String FORMAT = "home-control-secrets";
    static final int VERSION = 1;
    static final String CIPHER = "AES-256-GCM";
    private static final byte[] AAD = "home-control/secrets/v1".getBytes(StandardCharsets.US_ASCII);
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9.-]{0,63}");
    private static final int MAX_VALUE_CHARS = 16_384;
    private static final int MAX_KDF_MEMORY_KIB = 262_144;
    /** What to do about a damaged file; it goes with its key, so the backup's key is restored too. */
    static final String RESTORE = "; restore it from a backup, and secret.key with it if the backup has one. Without a"
            + " backup " + SecretKeySource.startOver("secrets.json");

    private static final JsonMapper MAPPER = Json.MAPPER;
    private final Path file;
    private final SecretKeySource keys;
    private final SecureRandom random;
    private SecretKeySource.KeyHeader header;
    private LoginCredential credential;
    private Map<String, String> secrets = Map.of();

    public SecretStore(Path file, SecretKeySource keys, SecureRandom random) {
        this.file = file;
        this.keys = keys;
        this.random = random;
        if (keys.hasShortPassphrase()) {
            log.warn("HOME_CONTROL_SECRET is shorter than {} characters: whoever gets hold of a copy of {} could guess it."
                    + " The security guide says how to choose one that cannot be guessed. Do not just change it: what is"
                    + " stored opens only with the value it was saved with", SecretKeySource.SHORTEST_PASSPHRASE, file);
        }
        load();
        if (header != null && keys.usesPassphrase() && SecretKeySource.SOURCE_KEY_FILE.equals(header.source())) {
            write(credential, secrets);
            log.info("Re-encrypted {} with HOME_CONTROL_SECRET; secret.key is no longer needed", file);
        } else if (header != null && header.weak()) {
            strengthen();
        }
    }

    /** Only a bonus on a start that has read everything it needs, so a write that fails does not end that start. */
    private void strengthen() {
        try {
            write(credential, secrets, keys.forWriting(null));
            log.info("Re-encrypted {} with a stronger key derivation: each guess at HOME_CONTROL_SECRET now costs {} MiB"
                    + " and {} passes", file, header.memoryKiB() / 1024, header.iterations());
        } catch (StorageException e) {
            log.warn("Kept {} with its older, weaker key derivation; the next start tries again. {}", file, e.getMessage());
        }
    }

    public synchronized Optional<String> secret(String name) {
        return Optional.ofNullable(secrets.get(name));
    }

    public synchronized boolean hasSecrets() {
        return !secrets.isEmpty();
    }

    public synchronized Set<String> names() {
        return Set.copyOf(secrets.keySet());
    }

    public synchronized Optional<LoginCredential> login() {
        return Optional.ofNullable(credential);
    }

    /** Adds or replaces secrets. An account credential needs a login. */
    public synchronized void putSecrets(Map<String, String> values) {
        validate(values);
        if (credential == null && values.keySet().stream().anyMatch(SecretStore::isAccountCredential)) {
            throw new IllegalStateException("Set a login password before storing account credentials");
        }
        Map<String, String> next = new HashMap<>(secrets);
        next.putAll(values);
        write(credential, next);
    }

    /** Stores the first account credentials and the login that protects them in one atomic write. */
    public synchronized void putFirstSecrets(Map<String, String> values, LoginCredential newLogin) {
        validate(values);
        if (newLogin == null) {
            throw new IllegalArgumentException("A login is required");
        }
        if (credential != null) {
            throw new IllegalStateException("A login already exists; log in to add more");
        }
        Map<String, String> next = new HashMap<>(secrets);
        next.putAll(values);
        write(newLogin, next);
    }

    /** Never removes the login: that is {@link #removeLogin}'s job alone. */
    public synchronized void removeSecrets(Collection<String> names) {
        Map<String, String> next = new HashMap<>(secrets);
        names.forEach(next::remove);
        if (next.size() == secrets.size()) {
            return;
        }
        write(credential, next);
    }

    public synchronized void setLogin(LoginCredential newLogin) {
        if (newLogin == null) {
            throw new IllegalArgumentException("A login is required");
        }
        if (credential != null) {
            throw new IllegalStateException("A login already exists");
        }
        write(newLogin, secrets);
    }

    /** Refused while account credentials exist: nothing may be stored unprotected. */
    public synchronized void removeLogin() {
        if (hasAccountCredentials()) {
            throw new IllegalStateException("Account credentials need the login");
        }
        if (credential != null) {
            write(null, secrets);
        }
    }

    /**
     * The way back from a forgotten login password: removes the login and every account credential in one write,
     * keeping the device secrets, so no TV has to be paired again. True when there was anything to remove.
     */
    public synchronized boolean forgetLogin() {
        if (credential == null && !hasAccountCredentials()) {
            return false;
        }
        Map<String, String> next = new HashMap<>(secrets);
        next.keySet().removeIf(SecretStore::isAccountCredential);
        write(null, next);
        return true;
    }

    public synchronized boolean hasAccountCredentials() {
        return secrets.keySet().stream().anyMatch(SecretStore::isAccountCredential);
    }

    /** The names of the stored account credentials, sorted. */
    public synchronized Set<String> accountCredentialNames() {
        return Collections.unmodifiableSortedSet(secrets.keySet().stream().filter(SecretStore::isAccountCredential)
                .collect(TreeSet::new, TreeSet::add, TreeSet::addAll));
    }

    @Override
    public synchronized Optional<String> deviceSecret(String name) {
        return secret(requireDeviceName(name));
    }

    @Override
    public synchronized void putDeviceSecret(String name, String value) {
        putSecrets(Map.of(requireDeviceName(name), value));
    }

    @Override
    public synchronized void removeDeviceSecrets(Collection<String> names) {
        names.forEach(SecretStore::requireDeviceName);
        removeSecrets(names);
    }

    @Override
    public synchronized Set<String> deviceSecretNames() {
        return secrets.keySet().stream().filter(name -> !isAccountCredential(name))
                .collect(Collectors.toUnmodifiableSet());
    }

    private static boolean isAccountCredential(String name) {
        return !name.startsWith(DeviceSecrets.PREFIX);
    }

    private static String requireDeviceName(String name) {
        if (name == null || !name.startsWith(DeviceSecrets.PREFIX)) {
            throw new IllegalArgumentException("Not a device secret name");
        }
        return name;
    }

    public synchronized void replaceLogin(LoginCredential newLogin) {
        if (credential == null || newLogin == null) {
            throw new IllegalStateException("There is no login to replace");
        }
        write(newLogin, secrets);
    }

    private static void validate(Map<String, String> values) {
        if (values == null || values.isEmpty()) {
            throw new IllegalArgumentException("No secrets given");
        }
        values.forEach((name, value) -> {
            if (name == null || !NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("Invalid secret name");
            }
            if (value == null || value.isEmpty() || value.length() > MAX_VALUE_CHARS) {
                throw new IllegalArgumentException("Invalid value for secret " + name);
            }
        });
    }

    private void load() {
        if (!Files.exists(file)) {
            return;
        }
        SecretKeySource.KeyHeader parsed;
        byte[] nonce;
        byte[] ciphertext;
        try {
            JsonNode root = MAPPER.readTree(Files.readAllBytes(file));
            requireFormat(root);
            parsed = parseHeader(root.path("key"));
            nonce = Base64.getDecoder().decode(root.path("nonce").asString(""));
            ciphertext = Base64.getDecoder().decode(root.path("ciphertext").asString(""));
        } catch (IOException | JacksonException | IllegalArgumentException e) {
            throw damaged("is not a readable Home Control secrets file", e);
        }
        if (nonce.length != NONCE_BYTES) {
            throw damaged("has an invalid nonce", null);
        }
        byte[] plaintext = decrypt(keys.keyFor(parsed), nonce, ciphertext, parsed);
        try {
            JsonNode document = MAPPER.readTree(plaintext);
            JsonNode loginNode = document.path(LOGIN);
            LoginCredential loaded = loginNode.isObject()
                    ? new LoginCredential(loginNode.path("passwordHash").asString(""), loginNode.path(VERSION_KEY).asString(""))
                    : null;
            Map<String, String> values = new LinkedHashMap<>();
            document.path("secrets").properties().forEach(entry -> values.put(entry.getKey(), entry.getValue().asString("")));
            header = parsed;
            credential = loaded;
            secrets = Map.copyOf(values);
        } catch (JacksonException _) {
            // no cause: a parser message could quote the decrypted content
            throw damaged("was decrypted but its content is not valid", null);
        } finally {
            Arrays.fill(plaintext, (byte) 0);
        }
    }

    private void requireFormat(JsonNode root) {
        if (root.isMissingNode()) {
            throw damaged("is empty", null);
        }
        boolean secretsFile = FORMAT.equals(root.path("format").asString(""));
        int version = root.path(VERSION_KEY).asInt(0);
        if (secretsFile && version > VERSION) {
            // Whole, so nothing here may tell anyone to delete it.
            throw new StorageException(file + " was written by a newer Home Control (version " + version
                    + "); upgrade Home Control or restore a backup");
        }
        if (!secretsFile || version != VERSION || !CIPHER.equals(root.path("cipher").asString(""))) {
            throw damaged("is not a version " + VERSION + " Home Control secrets file", null);
        }
    }

    private StorageException damaged(String how, Exception cause) {
        return new StorageException(file + " " + how + RESTORE, cause);
    }

    private SecretKeySource.KeyHeader parseHeader(JsonNode key) {
        String source = key.path("source").asString("");
        if (!SecretKeySource.SOURCE_PASSPHRASE.equals(source)) {
            return new SecretKeySource.KeyHeader(source, null, 0, 0, 0);
        }
        int memory = key.path("memoryKiB").asInt(0);
        int iterations = key.path("iterations").asInt(0);
        int parallelism = key.path("parallelism").asInt(0);
        byte[] salt = Base64.getDecoder().decode(key.path("salt").asString(""));
        if (!"argon2id".equals(key.path("kdf").asString("")) || memory < 8 * Math.max(1, parallelism)
                || memory > MAX_KDF_MEMORY_KIB || iterations < 1 || iterations > 10
                || parallelism < 1 || parallelism > 8 || salt.length < 16) {
            throw damaged("has invalid key derivation parameters", null);
        }
        return new SecretKeySource.KeyHeader(source, salt, memory, iterations, parallelism);
    }

    private byte[] decrypt(SecretKey key, byte[] nonce, byte[] ciphertext, SecretKeySource.KeyHeader parsed) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(AAD);
            return cipher.doFinal(ciphertext);
        } catch (AEADBadTagException e) {
            throw new StorageException(SecretKeySource.SOURCE_PASSPHRASE.equals(parsed.source())
                    ? file + " could not be decrypted: HOME_CONTROL_SECRET is not the value the secrets were saved with;"
                            + " set it to that value again"
                    : file + " could not be decrypted with secret.key: the key file belongs to a different secrets.json;"
                            + " restore both from the same backup", e);
        } catch (GeneralSecurityException e) {
            throw new StorageException("Could not decrypt " + file, e);
        }
    }

    private void write(LoginCredential nextLogin, Map<String, String> nextSecrets) {
        write(nextLogin, nextSecrets, keys.forWriting(header));
    }

    private void write(LoginCredential nextLogin, Map<String, String> nextSecrets, SecretKeySource.Keyed keyed) {
        ObjectNode document = MAPPER.createObjectNode();
        if (nextLogin == null) {
            document.putNull(LOGIN);
        } else {
            ObjectNode loginNode = document.putObject(LOGIN);
            loginNode.put("passwordHash", nextLogin.passwordHash());
            loginNode.put(VERSION_KEY, nextLogin.version());
        }
        ObjectNode secretsNode = document.putObject("secrets");
        new TreeMap<>(nextSecrets).forEach(secretsNode::put);
        byte[] plaintext = MAPPER.writeValueAsBytes(document);

        byte[] nonce = new byte[NONCE_BYTES];
        byte[] ciphertext;
        try {
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, keyed.key(), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(AAD);
            ciphertext = cipher.doFinal(plaintext);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM is not available in this JVM", e);
        } finally {
            Arrays.fill(plaintext, (byte) 0);
        }

        ObjectNode root = MAPPER.createObjectNode();
        root.put("format", FORMAT);
        root.put(VERSION_KEY, VERSION);
        ObjectNode key = root.putObject("key");
        SecretKeySource.KeyHeader h = keyed.header();
        key.put("source", h.source());
        if (SecretKeySource.SOURCE_PASSPHRASE.equals(h.source())) {
            key.put("kdf", "argon2id");
            key.put("memoryKiB", h.memoryKiB());
            key.put("iterations", h.iterations());
            key.put("parallelism", h.parallelism());
            key.put("salt", Base64.getEncoder().encodeToString(h.salt()));
        }
        root.put("cipher", CIPHER);
        root.put("nonce", Base64.getEncoder().encodeToString(nonce));
        root.put("ciphertext", Base64.getEncoder().encodeToString(ciphertext));

        try {
            AtomicFiles.write(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(root), true);
        } catch (IOException e) {
            throw StorageException.cannotWrite("Could not write " + file, e);
        }
        header = h;
        credential = nextLogin;
        secrets = Map.copyOf(nextSecrets);
    }
}
