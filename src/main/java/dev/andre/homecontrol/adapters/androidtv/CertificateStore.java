package dev.andre.homecontrol.adapters.androidtv;

import dev.andre.homecontrol.adapters.androidtv.protocol.ClientCertificate;
import dev.andre.homecontrol.storage.AtomicFiles;
import dev.andre.homecontrol.storage.StorageException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * PKCS12-backed storage for pairing credentials, one entry per device alias. The password is asked for once, the
 * first time the keystore is opened or written, so an install that never pairs an Android TV needs none.
 */
public class CertificateStore {

    private static final Logger log = LoggerFactory.getLogger(CertificateStore.class);

    private static final String KEYSTORE_TYPE = "PKCS12";
    private static final String CHECK_PASSWORD = "check the keystore password and file permissions";

    private final Path file;
    private final Supplier<char[]> passwordSource;
    private char[] password;

    public CertificateStore(Path file, char[] password) {
        this(file, () -> password);
    }

    public CertificateStore(Path file, Supplier<char[]> password) {
        this.file = file;
        this.passwordSource = password;
    }

    /**
     * Callers hold this store's monitor. Asked for before a {@code try} that calls every failure the keystore's: a
     * password that cannot be resolved fails with its own message, such as too little memory for secrets.json.
     */
    private char[] password() {
        if (password == null) {
            password = passwordSource.get();
        }
        return password;
    }

    public synchronized void verifyReadable() {
        if (Files.notExists(file)) {
            return;
        }
        password();
        try {
            openOrEmpty();
        } catch (Exception e) {
            throw new StorageException("Could not read keystore " + file + "; " + CHECK_PASSWORD, e);
        }
        restrictToOwner();
    }

    /**
     * Versions before AtomicFiles wrote the keystore readable by everyone. Its keys are encrypted under the password,
     * but the file is the owner's alone now. A file this process may not change (owned by someone else) stays as it is,
     * with a warning, rather than stopping Android TV.
     */
    private void restrictToOwner() {
        try {
            if (!Files.getFileStore(file).supportsFileAttributeView(PosixFileAttributeView.class)) {
                return;
            }
            Set<PosixFilePermission> ownerOnly =
                    EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
            if (!ownerOnly.containsAll(Files.getPosixFilePermissions(file))) {
                Files.setPosixFilePermissions(file, ownerOnly);
            }
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            log.warn("Could not make keystore {} readable by its owner only ({})", file, e.getClass().getSimpleName());
        }
    }

    public synchronized Optional<ClientCertificate> load(String alias) {
        if (Files.notExists(file)) {
            return Optional.empty();
        }
        password();
        try {
            KeyStore keyStore = openOrEmpty();
            if (!keyStore.containsAlias(alias)) {
                return Optional.empty();
            }
            PrivateKey privateKey = (PrivateKey) keyStore.getKey(alias, password());
            Certificate certificate = keyStore.getCertificate(alias);
            KeyPair keyPair = new KeyPair(certificate.getPublicKey(), privateKey);
            return Optional.of(new ClientCertificate(keyPair, (X509Certificate) certificate));
        } catch (Exception e) {
            throw new StorageException("Could not read keystore " + file + "; " + CHECK_PASSWORD, e);
        }
    }

    public synchronized void save(String alias, ClientCertificate credential) {
        password();
        try {
            KeyStore keyStore = openOrEmpty();
            keyStore.setKeyEntry(alias, credential.keyPair().getPrivate(), password(),
                    new Certificate[]{credential.certificate()});
            write(keyStore);
        } catch (Exception e) {
            throw StorageException.cannotWrite("Could not write keystore " + file, e, "check file permissions");
        }
    }

    public synchronized void delete(String alias) {
        if (Files.notExists(file)) {
            return;
        }
        password();
        try {
            KeyStore keyStore = openOrEmpty();
            if (!keyStore.containsAlias(alias)) {
                return;
            }
            keyStore.deleteEntry(alias);
            write(keyStore);
        } catch (Exception e) {
            throw StorageException.cannotWrite("Could not delete credential " + alias + " from keystore " + file, e,
                    CHECK_PASSWORD);
        }
    }

    /**
     * Removes every entry whose alias is not in {@code kept}, compared without case as PKCS12 aliases are, and returns
     * the aliases it removed. A keystore that does not exist stays so, and asks for no password.
     */
    public synchronized List<String> retainOnly(Set<String> kept) {
        if (Files.notExists(file)) {
            return List.of();
        }
        password();
        Set<String> keep = kept.stream().map(alias -> alias.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        try {
            KeyStore keyStore = openOrEmpty();
            List<String> removed = new ArrayList<>();
            for (String alias : Collections.list(keyStore.aliases())) {
                if (!keep.contains(alias.toLowerCase(Locale.ROOT))) {
                    keyStore.deleteEntry(alias);
                    removed.add(alias);
                }
            }
            if (!removed.isEmpty()) {
                write(keyStore);
            }
            return removed;
        } catch (Exception e) {
            throw StorageException.cannotWrite("Could not remove unused credentials from keystore " + file, e,
                    CHECK_PASSWORD);
        }
    }

    /** Through {@link AtomicFiles}: the keystore holds the client keys, so it is owner-only and never half written. */
    private void write(KeyStore keyStore) throws GeneralSecurityException, IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        keyStore.store(out, password());
        AtomicFiles.write(file, out.toByteArray(), true);
    }

    /** True when the keystore file opens with {@code password}. */
    static boolean opens(Path file, char[] password) {
        try (InputStream in = Files.newInputStream(file)) {
            KeyStore.getInstance(KEYSTORE_TYPE).load(in, password);
            return true;
        } catch (IOException | GeneralSecurityException _) {
            return false;
        }
    }

    /**
     * Re-saves the keystore, and each of its keys, under {@code next} through {@link AtomicFiles}; false when it does
     * not open with {@code current}.
     */
    static boolean reprotect(Path file, char[] current, char[] next) {
        KeyStore keyStore;
        try (InputStream in = Files.newInputStream(file)) {
            keyStore = KeyStore.getInstance(KEYSTORE_TYPE);
            keyStore.load(in, current);
        } catch (IOException | GeneralSecurityException _) {
            return false;
        }
        try {
            for (String alias : Collections.list(keyStore.aliases())) {
                if (keyStore.isKeyEntry(alias)) {
                    Key key = keyStore.getKey(alias, current);
                    keyStore.setKeyEntry(alias, key, next, keyStore.getCertificateChain(alias));
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            keyStore.store(out, next);
            AtomicFiles.write(file, out.toByteArray(), true);
            return true;
        } catch (IOException | GeneralSecurityException e) {
            throw StorageException.cannotWrite("Could not re-protect keystore " + file, e, "check file permissions");
        }
    }

    private KeyStore openOrEmpty() throws GeneralSecurityException, IOException {
        KeyStore keyStore = KeyStore.getInstance(KEYSTORE_TYPE);
        if (Files.exists(file)) {
            try (InputStream in = Files.newInputStream(file)) {
                keyStore.load(in, password());
            }
        } else {
            keyStore.load(null, null);
        }
        return keyStore;
    }
}
