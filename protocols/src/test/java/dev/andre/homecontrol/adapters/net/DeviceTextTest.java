package dev.andre.homecontrol.adapters.net;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class DeviceTextTest {

    @Test
    void hidesQueriesOfUrls() {
        assertThat(DeviceText.redact("Failed to open http://192.168.1.20:8096/Audio/x/stream.flac?static=true&ApiKey=secret."))
                .isEqualTo("Failed to open http://192.168.1.20:8096/Audio/x/stream.flac?…");
        assertThat(DeviceText.redact("https://h/a.mp3?token=abc def")).isEqualTo("https://h/a.mp3?… def");
        assertThat(DeviceText.redact("see http://a/x?k=1 and http://b/y?k=2"))
                .isEqualTo("see http://a/x?… and http://b/y?…");
    }

    /** Sonos plays an endless MP3 stream, a Jellyfin stream without a container among them, by its radio scheme. */
    @Test
    void hidesQueriesOfUrlsOfAnyScheme() {
        assertThat(DeviceText.redact("Illegal MIME-type x-rincon-mp3radio://jf:8096/Audio/abc/stream"
                + "?static=true&mediaSourceId=abc&ApiKey=secret"))
                .isEqualTo("Illegal MIME-type x-rincon-mp3radio://jf:8096/Audio/abc/stream?…");
        assertThat(DeviceText.redact("see MMS://h/live?sid=1 and 1http://h/a?b=2"))
                .isEqualTo("see MMS://h/live?… and 1http://h/a?…");
    }

    @Test
    void hidesPercentEncodedKeys() {
        String encoded = "Cannot open http%3A%2F%2Fjf%3A8096%2FAudio%2Fabc%2Fstream%3Fstatic%3Dtrue%26ApiKey%3D";

        assertThat(DeviceText.redact(encoded + "secret%2B1")).isEqualTo(encoded + "…");
        assertThat(DeviceText.redact("url=x%3Fapi_key%3dsecret&y=1")).isEqualTo("url=x%3Fapi_key%3d…&y=1");
    }

    /** Any run of letters may start a scheme: each is read once, or a chatty device would hold up its caller. */
    @Test
    void readsALongWordOnce() {
        String words = "a".repeat(200_000) + " x://h";

        assertThat(assertTimeoutPreemptively(Duration.ofSeconds(10), () -> DeviceText.redact(words)))
                .isEqualTo(words);
    }

    @Test
    void hidesLooseKeys() {
        String redacted = DeviceText.redact("api_key=abc&x=1 ApiKey=def token=ghi");
        assertThat(redacted).doesNotContain("abc").doesNotContain("def").doesNotContain("ghi")
                .contains("api_key=…").contains("ApiKey=…").contains("token=…");
    }

    @Test
    void hidesUrlUserinfo() {
        assertThat(DeviceText.redact("failed to open http://user:pass@nas/stream.flac"))
                .isEqualTo("failed to open http://…@nas/stream.flac");
        assertThat(DeviceText.redact("see http://a:b@host/x?k=1"))
                .isEqualTo("see http://…@host/x?…");
    }

    @Test
    void leavesOtherTextAlone() {
        assertThat(DeviceText.redact("[ao] Failed to initialize audio output"))
                .isEqualTo("[ao] Failed to initialize audio output");
        assertThat(DeviceText.redact(null)).isNull();
    }

    @Test
    void aQuoteIsRedactedAndOnOneLine() {
        assertThat(DeviceText.quote(" Cannot open\nhttp://jf/Videos/1/stream?ApiKey=secret\tnow\u2028later\r\n"))
                .isEqualTo("Cannot open http://jf/Videos/1/stream?… now later");
        assertThat(DeviceText.quote(null)).isEmpty();
    }

    @Test
    void aLongQuoteIsCutWithAnEllipsis() {
        String quoted = DeviceText.quote("x".repeat(DeviceText.MAX_CHARS + 50));

        assertThat(quoted).hasSize(DeviceText.MAX_CHARS).endsWith("x…");
        assertThat(DeviceText.quote("y".repeat(DeviceText.MAX_CHARS))).isEqualTo("y".repeat(DeviceText.MAX_CHARS));
    }

    @Test
    void aCutNeverSplitsASurrogatePair() {
        String text = "x".repeat(DeviceText.MAX_CHARS - 2) + "😀" + "tail";

        assertThat(DeviceText.quote(text)).isEqualTo("x".repeat(DeviceText.MAX_CHARS - 2) + "…");
    }

    @Test
    void theCutComesAfterTheRedaction() {
        String words = "x".repeat(150) + " http://jf/Videos/1/stream";

        assertThat(DeviceText.quote(words + "?ApiKey=" + "s".repeat(100))).isEqualTo(words + "?…");
    }
}
