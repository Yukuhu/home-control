package dev.andre.homecontrol.core;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

class FailureTextTest {

    @Test
    void namesTheKindTheCausesKindAndTheMessage() {
        DeviceOfflineException offline = new DeviceOfflineException("Living Room TV could not be reached to press home",
                new ConnectException("Connection refused"));

        assertThat(FailureText.of(offline))
                .isEqualTo("DeviceOfflineException (ConnectException): "
                        + "Living Room TV could not be reached to press home");
    }

    @Test
    void leavesTheCausesOwnMessageOut() {
        ActionFailedException failed = new ActionFailedException("Kitchen refused to play a stream",
                new IOException("500 for http://jellyfin.local/Audio/1/stream?api_key=0123456789abcdef"));

        assertThat(FailureText.of(failed))
                .isEqualTo("ActionFailedException (IOException): Kitchen refused to play a stream");
    }

    @Test
    void aFailureWithoutCauseIsItsKindAndMessage() {
        assertThat(FailureText.of(new UnsupportedActionException("Kitchen cannot switch inputs")))
                .isEqualTo("UnsupportedActionException: Kitchen cannot switch inputs");
    }

    /** A device's name or words could carry a line break; the log line cannot. */
    @Test
    void theMessageStaysOnOneLine() {
        ActionFailedException failed = new ActionFailedException("Kitchen\nINFO forged line\r\u2028refused");

        assertThat(FailureText.of(failed)).isEqualTo("ActionFailedException: Kitchen INFO forged line  refused");
        assertThat(FailureText.oneLine(" a\tb\u0000c ")).isEqualTo("a b c");
    }

    @Test
    void aFailureWithoutAMessageIsItsKind() {
        assertThat(FailureText.of(new ActionFailedException(null))).isEqualTo("ActionFailedException");
        assertThat(FailureText.of(new ActionFailedException(" \n"))).isEqualTo("ActionFailedException");
        assertThat(FailureText.oneLine(null)).isEmpty();
    }

    /** What went wrong first is often further down: an adapter wraps the socket's failure, a source the adapter's. */
    @Test
    void namesEachKindOfCauseOnce() {
        ActionFailedException failed = new ActionFailedException("Workflow: Cast receiver could not start playback",
                new ActionFailedException("TV did not answer in time",
                        new IOException("no answer", new SocketTimeoutException("Read timed out"))));

        assertThat(FailureText.of(failed)).isEqualTo("ActionFailedException (IOException, SocketTimeoutException):"
                + " Workflow: Cast receiver could not start playback");
    }

    @Test
    void aCauseThatIsItsOwnCauseEnds() {
        IOException first = new IOException("first");
        IllegalStateException second = new IllegalStateException("second", first);
        first.initCause(second);

        assertThat(FailureText.of(first)).isEqualTo("IOException (IllegalStateException): first");
    }

    /** A message can repeat what a browser sent, such as an input's id: a long one does not fill the log. */
    @Test
    void aLongTextIsCut() {
        String cut = FailureText.oneLine("x".repeat(5_000));

        assertThat(cut).hasSize(FailureText.MAX_CHARS).endsWith("x…");
        assertThat(FailureText.oneLine("x".repeat(FailureText.MAX_CHARS))).hasSize(FailureText.MAX_CHARS).endsWith("x");
    }

    /** Half of a character outside the basic plane is no character. */
    @Test
    void aCutDoesNotSplitACharacter() {
        String text = "x".repeat(FailureText.MAX_CHARS - 2) + "\uD83D\uDCFA" + "x".repeat(10);

        assertThat(FailureText.oneLine(text)).isEqualTo("x".repeat(FailureText.MAX_CHARS - 2) + "…");
    }

    /** A fault's message is not written for anyone and may quote a key; where it was thrown finds it. */
    @Test
    void aFaultIsItsKindAndTheApplicationsPlaceButNeverItsMessage() {
        IllegalStateException fault = new IllegalStateException("http://nas.local/stream?api_key=CANARY-8a7b",
                new IOException("CANARY-8a7b"));
        fault.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("java.net.URI", "create", "URI.java", 906),
                new StackTraceElement("dev.andre.homecontrol.sources.jellyfin.JellyfinStreams", "staticStream",
                        "JellyfinStreams.java", 41),
                new StackTraceElement("dev.andre.homecontrol.playback.PlaybackService", "execute",
                        "PlaybackService.java", 171)});

        assertThat(FailureText.fault(fault)).isEqualTo("IllegalStateException (IOException) at"
                + " dev.andre.homecontrol.sources.jellyfin.JellyfinStreams.staticStream:41");
    }

    @Test
    void aFaultThrownOutsideTheApplicationIsItsKind() {
        IllegalStateException fault = new IllegalStateException("CANARY-8a7b");
        fault.setStackTrace(new StackTraceElement[0]);

        assertThat(FailureText.fault(fault)).isEqualTo("IllegalStateException");
    }
}
