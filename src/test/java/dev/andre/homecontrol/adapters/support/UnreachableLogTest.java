package dev.andre.homecontrol.adapters.support;

import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A device that went away says why once at INFO; one that stays away does not fill the log. */
@ExtendWith(OutputCaptureExtension.class)
class UnreachableLogTest {

    private static final Device TV = new Device("tizen-192-168-1-30", "Bedroom TV", DeviceKind.TIZEN,
            "192.168.1.30", Map.of(), Instant.EPOCH);

    private final UnreachableLog unreachable =
            new UnreachableLog(LoggerFactory.getLogger(UnreachableLogTest.class), TV);

    private static long infoLines(CapturedOutput output) {
        return output.getOut().lines().filter(line -> line.contains(" INFO ") && line.contains("Bedroom TV")).count();
    }

    @Test
    void theFirstFailureAfterAConnectionSaysWhyAtInfo(CapturedOutput output) {
        unreachable.connected();

        unreachable.failed(new ConnectException("Connection refused"));

        assertThat(output.getOut()).contains("Cannot reach Bedroom TV (tizen-192-168-1-30) since it was connected: "
                + "ConnectException: Connection refused; retrying, and each further failure is logged at DEBUG");
    }

    @Test
    void theRetriesThatFailAfterItStayQuiet(CapturedOutput output) {
        unreachable.connected();

        unreachable.failed(new ConnectException("Connection refused"));
        unreachable.failed(new NoRouteToHostException("No route to host"));
        unreachable.failed(new ConnectException("Connection refused"));

        assertThat(infoLines(output)).isEqualTo(1);
        assertThat(output.getOut()).doesNotContain("No route to host");
    }

    @Test
    void eachNewConnectionThatIsLostSaysSoAgain(CapturedOutput output) {
        unreachable.connected();
        unreachable.failed(new ConnectException("Connection refused"));
        unreachable.connected();

        unreachable.failed(new NoRouteToHostException("No route to host"));

        assertThat(infoLines(output)).isEqualTo(2);
        assertThat(output.getOut()).contains("NoRouteToHostException: No route to host");
    }

    /** A device that was never connected since the start, such as a TV that is off, is no news. */
    @Test
    void aDeviceThatWasNeverConnectedStaysQuiet(CapturedOutput output) {
        unreachable.failed(new ConnectException("Connection refused"));

        assertThat(infoLines(output)).isZero();
    }

    /**
     * Closing a session, at shutdown or for a device that was forgotten, interrupts whatever it is asking the device:
     * the device did not go away, and nothing is retried.
     */
    @Test
    void aSessionInterruptedByItsOwnCloseSaysNothing(CapturedOutput output) {
        unreachable.connected();

        Thread.currentThread().interrupt();
        try {
            unreachable.failed(new InterruptedIOException("Interrupted while calling GetTransportInfo"));
        } finally {
            assertThat(Thread.interrupted()).as("the interrupt is left to the loop").isTrue();
        }

        assertThat(output.getOut()).doesNotContain("Bedroom TV");
    }

    /** The JDK's HTTP client throws a refused connection without a word; its kind is what there is to say. */
    @Test
    void aCauseWithoutWordsIsNamedByItsKind(CapturedOutput output) {
        unreachable.connected();

        unreachable.failed(new ConnectException());

        assertThat(output.getOut()).contains("since it was connected: ConnectException; retrying");
    }

    @Test
    void theCausesWordsAreCleanAndOnOneLine(CapturedOutput output) {
        unreachable.connected();

        unreachable.failed(new IOException("GET http://192.168.1.30:8001/api/v2/?token=CANARY-31\nfailed"));

        assertThat(output.getOut()).contains("IOException: GET http://192.168.1.30:8001/api/v2/?… failed;")
                .doesNotContain("CANARY");
    }
}
