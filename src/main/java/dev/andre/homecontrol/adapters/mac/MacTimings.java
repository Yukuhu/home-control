package dev.andre.homecontrol.adapters.mac;

import java.time.Duration;

/**
 * The waits of a {@link MacSession}: the reconnect backoff and how often a connected Mac is pinged. Production builds
 * them from {@link MacProperties}; tests pass milliseconds.
 */
record MacTimings(Duration reconnectInitialDelay, Duration reconnectMaxDelay, Duration livenessInterval) {

    static MacTimings from(MacProperties properties) {
        return new MacTimings(properties.reconnectInitialDelay(), properties.reconnectMaxDelay(),
                properties.livenessInterval());
    }
}
