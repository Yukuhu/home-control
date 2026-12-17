package dev.andre.homecontrol.testsupport;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Server-side TLS for fakes: a self-signed certificate no client trusts by default. Each common name gets one key and
 * certificate per test JVM, because an RSA key takes long enough to generate to show up in a suite's time.
 */
public final class TestTls {

    private static final Map<Key, Identity> KEYS = new ConcurrentHashMap<>();

    /** When a certificate is valid, around the moment it is made. */
    public enum Validity {
        /** From a day ago to a day ahead. */
        CURRENT(Duration.ofDays(-1), Duration.ofDays(1)),
        /** From two days ago to yesterday. */
        EXPIRED(Duration.ofDays(-2), Duration.ofDays(-1)),
        /** From tomorrow to the day after. */
        NOT_YET_VALID(Duration.ofDays(1), Duration.ofDays(2));

        private final Duration from;
        private final Duration until;

        Validity(Duration from, Duration until) {
            this.from = from;
            this.until = until;
        }
    }

    private TestTls() {
    }

    /** A context whose server presents {@code CN=<commonName>}, valid from a day ago to a day ahead. */
    public static SSLContext serverContext(String commonName) {
        return serverContext(commonName, Validity.CURRENT);
    }

    /** As {@link #serverContext(String)}, with a certificate of that validity. */
    public static SSLContext serverContext(String commonName, Validity validity) {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(identity(commonName, validity).keyManagers(), null, new SecureRandom());
            return context;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not build a TLS context for " + commonName, e);
        }
    }

    /** The certificate {@link #serverContext(String)} presents for that common name. */
    public static X509Certificate certificate(String commonName) {
        return certificate(commonName, Validity.CURRENT);
    }

    /** The certificate {@link #serverContext(String, Validity)} presents. */
    public static X509Certificate certificate(String commonName, Validity validity) {
        return identity(commonName, validity).certificate();
    }

    private static Identity identity(String commonName, Validity validity) {
        return KEYS.computeIfAbsent(new Key(commonName, validity), TestTls::selfSigned);
    }

    private record Key(String commonName, Validity validity) {
    }

    private record Identity(KeyManager[] keyManagers, X509Certificate certificate) {
    }

    private static Identity selfSigned(Key key) {
        String commonName = key.commonName();
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048, new SecureRandom());
            KeyPair keys = generator.generateKeyPair();
            X500Name subject = new X500Name("CN=" + commonName);
            Instant now = Instant.now();
            X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(
                    new JcaX509v3CertificateBuilder(subject, new BigInteger(64, new SecureRandom()),
                            Date.from(now.plus(key.validity().from)), Date.from(now.plus(key.validity().until)),
                            subject, keys.getPublic())
                            .build(new JcaContentSignerBuilder("SHA256withRSA").build(keys.getPrivate())));
            char[] password = "test".toCharArray();
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            store.setKeyEntry("server", keys.getPrivate(), password, new Certificate[]{certificate});
            KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(store, password);
            return new Identity(factory.getKeyManagers(), certificate);
        } catch (GeneralSecurityException | OperatorCreationException | IOException e) {
            throw new IllegalStateException("Could not build a certificate for " + commonName, e);
        }
    }
}
