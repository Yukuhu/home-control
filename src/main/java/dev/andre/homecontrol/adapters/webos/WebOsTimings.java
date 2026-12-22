package dev.andre.homecontrol.adapters.webos;

import java.time.Duration;

/**
 * The waits of a {@link WebOsSession}: the reconnect backoff, the grace after a Wake-on-LAN packet, how often a
 * connected TV is asked a cheap question, and how long the prompt of a TV that forgot the stored key may wait for the
 * household, as long as when pairing. Production builds them from {@link WebOsProperties}; tests pass milliseconds.
 */
record WebOsTimings(Duration reconnectInitialDelay, Duration reconnectMaxDelay, Duration wakeGrace,
                    Duration livenessInterval, Duration promptTimeout) {

    static WebOsTimings from(WebOsProperties properties) {
        return new WebOsTimings(properties.reconnectInitialDelay(),
                properties.reconnectMaxDelay(),
                properties.wakeGrace(),
                properties.livenessInterval(),
                properties.pairingTimeout());
    }
}
