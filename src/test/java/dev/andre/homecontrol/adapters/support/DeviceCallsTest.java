package dev.andre.homecontrol.adapters.support;

import dev.andre.homecontrol.adapters.net.DeviceRefusedException;
import dev.andre.homecontrol.adapters.net.DeviceTimeoutException;
import dev.andre.homecontrol.core.ActionFailedException;
import dev.andre.homecontrol.core.DeviceOfflineException;
import org.junit.jupiter.api.Test;

import java.net.ConnectException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DeviceCallsTest {

    @Test
    void aTimeoutIsAFailedAction() {
        DeviceTimeoutException timeout = new DeviceTimeoutException("no answer within 1000 ms");

        assertThatThrownBy(() -> DeviceCalls.run("Kitchen TV", "set the volume", () -> {
            throw timeout;
        })).isInstanceOf(ActionFailedException.class)
                .hasMessage("Kitchen TV did not answer in time when asked to set the volume")
                .cause().isSameAs(timeout);
    }

    @Test
    void aRefusalIsAFailedActionWithTheDevicesReason() {
        DeviceRefusedException refusal = new DeviceRefusedException("returnValue false");

        assertThatThrownBy(() -> DeviceCalls.run("Kitchen TV", "set the volume", () -> {
            throw refusal;
        })).isInstanceOf(ActionFailedException.class)
                .hasMessage("Kitchen TV refused to set the volume: returnValue false")
                .cause().isSameAs(refusal);
    }

    /** The message stays the user's; the cause says what the log needs to know, such as a refused connection. */
    @Test
    void anyOtherIoFailureMeansTheDeviceIsOffline() {
        ConnectException refused = new ConnectException("Connection refused");

        assertThatThrownBy(() -> DeviceCalls.run("Kitchen TV", "set the volume", () -> {
            throw refused;
        })).isInstanceOf(DeviceOfflineException.class)
                .hasMessage("Kitchen TV could not be reached to set the volume")
                .cause().isSameAs(refused);
    }

    @Test
    void aResultPassesThrough() {
        assertThat(DeviceCalls.run("Kitchen TV", "read the volume", () -> 42)).isEqualTo(42);
    }

    @Test
    void aCallWithoutResultRuns() {
        AtomicBoolean ran = new AtomicBoolean();

        DeviceCalls.run("Kitchen TV", "mute", () -> ran.set(true));

        assertThat(ran).isTrue();
    }

    @Test
    void runtimeFailuresPassThroughUntouched() {
        IllegalStateException bug = new IllegalStateException("a bug");

        assertThatThrownBy(() -> DeviceCalls.run("Kitchen TV", "mute", () -> {
            throw bug;
        })).isSameAs(bug);
    }

    @Test
    void notConnectedNamesTheDevice() {
        assertThat(DeviceCalls.notConnected("Kitchen TV")).isInstanceOf(DeviceOfflineException.class)
                .hasMessage("Kitchen TV is not connected");
    }
}
