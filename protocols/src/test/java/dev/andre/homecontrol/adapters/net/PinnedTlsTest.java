package dev.andre.homecontrol.adapters.net;

import dev.andre.homecontrol.testsupport.TestTls;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.URI;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PinnedTlsTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    private final BlockingQueue<String> texts = new LinkedBlockingQueue<>();
    private final TextWebSocket.Listener listener = new TextWebSocket.Listener() {
        @Override
        public void onText(String text) {
            texts.add(text);
        }

        @Override
        public void onClosed(String reason) {
            // Only received texts matter here.
        }
    };

    @Test
    void theFingerprintIsSha256OfTheDerInUppercaseHex() throws Exception {
        X509Certificate certificate = TestTls.certificate("mac-a.invalid");
        String expected = HexFormat.of().withUpperCase()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));

        assertThat(PinnedTls.fingerprintOf(certificate)).isEqualTo(expected).hasSize(64).matches("[0-9A-F]{64}");
    }

    @Test
    void aPinnedClientConnectsToThePinnedCertificateWhateverItsHostName() throws Exception {
        String pin = PinnedTls.fingerprintOf(TestTls.certificate("mac-a.invalid"));
        try (FakeWebSocketServer server = FakeWebSocketServer.tls(FakeWebSocketServer.Connection::send, "mac-a.invalid");
             TextWebSocket socket = TextWebSocket.connect(PinnedTls.pinnedClient(pin, TIMEOUT),
                     URI.create(server.url("/")), TIMEOUT, listener)) {
            socket.send("pinned");

            assertThat(texts.poll(5, TimeUnit.SECONDS)).isEqualTo("pinned");
        }
    }

    @Test
    void aPinnedClientRefusesAnotherCertificateAndSaysWhy() throws Exception {
        String pin = PinnedTls.fingerprintOf(TestTls.certificate("mac-a.invalid"));
        try (FakeWebSocketServer server = FakeWebSocketServer.tls(FakeWebSocketServer.Connection::send, "mac-b.invalid")) {
            assertThatThrownBy(() -> TextWebSocket.connect(PinnedTls.pinnedClient(pin, TIMEOUT),
                    URI.create(server.url("/")), TIMEOUT, listener))
                    .isInstanceOf(IOException.class)
                    .satisfies(e -> assertThat(PinnedTls.isCertificateMismatch(e)).isTrue());
        }
    }

    /** One hex digit off, at the start, in the middle or at the end, is another certificate. */
    @ParameterizedTest
    @ValueSource(ints = {0, 31, 63})
    void aPinOneDigitOffIsRefused(int digit) throws Exception {
        String pin = PinnedTls.fingerprintOf(TestTls.certificate("mac-a.invalid"));
        char[] near = pin.toCharArray();
        near[digit] = near[digit] == '0' ? '1' : '0';
        String nearMiss = new String(near);
        try (FakeWebSocketServer server = FakeWebSocketServer.tls(FakeWebSocketServer.Connection::send, "mac-a.invalid")) {
            assertThatThrownBy(() -> TextWebSocket.connect(PinnedTls.pinnedClient(nearMiss, TIMEOUT),
                    URI.create(server.url("/")), TIMEOUT, listener))
                    .isInstanceOf(IOException.class)
                    .satisfies(e -> assertThat(PinnedTls.isCertificateMismatch(e)).isTrue());
        }
    }

    /** The pin is the only trust: a self-signed certificate past or before its dates still matches it. */
    @ParameterizedTest
    @EnumSource(value = TestTls.Validity.class, names = {"EXPIRED", "NOT_YET_VALID"})
    void aPinnedClientDoesNotCheckTheValidityDates(TestTls.Validity validity) throws Exception {
        String pin = PinnedTls.fingerprintOf(TestTls.certificate("mac-dates.invalid", validity));
        try (FakeWebSocketServer server = FakeWebSocketServer.tls(FakeWebSocketServer.Connection::send,
                TestTls.serverContext("mac-dates.invalid", validity));
             TextWebSocket socket = TextWebSocket.connect(PinnedTls.pinnedClient(pin, TIMEOUT),
                     URI.create(server.url("/")), TIMEOUT, listener)) {
            socket.send("pinned");

            assertThat(texts.poll(5, TimeUnit.SECONDS)).isEqualTo("pinned");
        }
    }

    @Test
    void anUnreachableHostIsNoCertificateMismatch() throws Exception {
        String pin = PinnedTls.fingerprintOf(TestTls.certificate("mac-a.invalid"));
        URI nobody = URI.create("wss://127.0.0.1:" + FakeWebSocketServer.closedPort() + "/");

        assertThatThrownBy(() -> TextWebSocket.connect(PinnedTls.pinnedClient(pin, TIMEOUT), nobody, TIMEOUT, listener))
                .isInstanceOf(IOException.class)
                .satisfies(e -> assertThat(PinnedTls.isCertificateMismatch(e)).isFalse());
    }

    @Test
    void aCapturingClientRecordsTheFingerprintItSaw() throws Exception {
        PinnedTls.CapturingClient capturing = PinnedTls.capturingClient(TIMEOUT);
        assertThat(capturing.lastFingerprint()).isEmpty();

        try (FakeWebSocketServer server = FakeWebSocketServer.tls(FakeWebSocketServer.Connection::send, "mac-b.invalid");
             var _ = TextWebSocket.connect(capturing.httpClient(),
                     URI.create(server.url("/")), TIMEOUT, listener)) {
            assertThat(capturing.lastFingerprint())
                    .contains(PinnedTls.fingerprintOf(TestTls.certificate("mac-b.invalid")));
        }
    }

    @Test
    void aPinThatIsNotA64CharacterUppercaseHexIsRefused() {
        String lowercase = "a".repeat(64);
        String pin = PinnedTls.fingerprintOf(TestTls.certificate("mac-a.invalid"));
        String shortByOne = pin.substring(1);
        String longByOne = pin + "0";
        String ownLowercase = pin.toLowerCase(Locale.ROOT);
        assertThatThrownBy(() -> PinnedTls.pinnedClient(shortByOne, TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PinnedTls.pinnedClient(longByOne, TIMEOUT)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PinnedTls.pinnedClient(ownLowercase, TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PinnedTls.pinnedClient("abc", TIMEOUT)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PinnedTls.pinnedClient(lowercase, TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PinnedTls.pinnedClient(null, TIMEOUT)).isInstanceOf(IllegalArgumentException.class);
    }
}
