package dev.andre.homecontrol.adapters.net;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.net.http.HttpClient;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Certificate pinning for peers with a self-signed certificate reached by IP address: the leaf's SHA-256
 * fingerprint is the only thing trusted. Neither the host name nor the validity dates are checked, and no default
 * trust is consulted. Being an {@link X509ExtendedTrustManager} is what makes JSSE skip endpoint identification.
 */
public final class PinnedTls {

    private static final Pattern PIN = Pattern.compile("[0-9A-F]{64}");

    private PinnedTls() {
    }

    /** SHA-256 of the certificate's DER encoding as 64 uppercase hex characters. */
    public static String fingerprintOf(X509Certificate certificate) {
        try {
            return HexFormat.of().withUpperCase().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not fingerprint the certificate", e);
        }
    }

    /** A client that completes a TLS handshake only with a peer whose leaf certificate has this fingerprint. */
    public static HttpClient pinnedClient(String expectedFingerprint, Duration connectTimeout) {
        if (expectedFingerprint == null || !PIN.matcher(expectedFingerprint).matches()) {
            throw new IllegalArgumentException("A pin is 64 uppercase hexadecimal characters");
        }
        return client(new Pinned(expectedFingerprint), connectTimeout);
    }

    /** A client that trusts any certificate and remembers the leaf's fingerprint: trust on first use. */
    public static CapturingClient capturingClient(Duration connectTimeout) {
        Capturing trust = new Capturing();
        return new CapturingClient(client(trust, connectTimeout), trust.seen);
    }

    /** True when the failure, or anything it was caused by, is a pinned client refusing a certificate. */
    public static boolean isCertificateMismatch(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof PinMismatch) {
                return true;
            }
        }
        return false;
    }

    private static HttpClient client(TrustManager trust, Duration connectTimeout) {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{trust}, new SecureRandom());
            return HttpClient.newBuilder().sslContext(context).connectTimeout(connectTimeout).build();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("TLS is unavailable", e);
        }
    }

    /** A client that records the fingerprint of the last leaf certificate a server presented. */
    public static final class CapturingClient {
        private final HttpClient httpClient;
        private final AtomicReference<String> seen;

        private CapturingClient(HttpClient httpClient, AtomicReference<String> seen) {
            this.httpClient = httpClient;
            this.seen = seen;
        }

        public HttpClient httpClient() {
            return httpClient;
        }

        public Optional<String> lastFingerprint() {
            return Optional.ofNullable(seen.get());
        }
    }

    private static final class PinMismatch extends CertificateException {
        PinMismatch() {
            super("The certificate is not the pinned one");
        }
    }

    private abstract static class ServerOnly extends X509ExtendedTrustManager {
        abstract void verify(X509Certificate[] chain) throws CertificateException;

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            verify(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            verify(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            verify(chain);
        }

        // Outbound connections never present a client-certificate check here; refuse rather than accept.
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            throw new CertificateException("Client certificates are not accepted");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            throw new CertificateException("Client certificates are not accepted");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("Client certificates are not accepted");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }

    private static final class Pinned extends ServerOnly {
        private final String pin;

        Pinned(String pin) {
            this.pin = pin;
        }

        @Override
        void verify(X509Certificate[] chain) throws CertificateException {
            if (chain == null || chain.length == 0 || !pin.equals(fingerprintOf(chain[0]))) {
                throw new PinMismatch();
            }
        }
    }

    // Trust on first use while pairing; the caller pins what it recorded.
    @SuppressWarnings("java:S4830")
    private static final class Capturing extends ServerOnly {
        private final AtomicReference<String> seen = new AtomicReference<>();

        @Override
        void verify(X509Certificate[] chain) throws CertificateException {
            if (chain == null || chain.length == 0) {
                throw new CertificateException("The peer presented no certificate");
            }
            seen.set(fingerprintOf(chain[0]));
        }
    }
}
