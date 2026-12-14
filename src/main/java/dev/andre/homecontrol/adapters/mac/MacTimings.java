package dev.andre.homecontrol.adapters.mac;

import java.time.Duration;

/**
 * The waits of a {@link MacSession}: the reconnect backoff, how often a connected Mac is pinged, and how long Jellyfin
 * may take to approve one of the Mac's codes. Production builds them from {@link MacProperties} and the fixed
 * {@link MacJellyfin#APPROVAL_TIME}; tests pass milliseconds.
 */
record MacTimings(Duration reconnectInitialDelay, Duration reconnectMaxDelay, Duration livenessInterval,
                  Duration approvalTime) {

    /** With the approval time production uses, {@link MacJellyfin#APPROVAL_TIME}. */
    MacTimings(Duration reconnectInitialDelay, Duration reconnectMaxDelay, Duration livenessInterval) {
        this(reconnectInitialDelay, reconnectMaxDelay, livenessInterval, MacJellyfin.APPROVAL_TIME);
    }

    static MacTimings from(MacProperties properties) {
        return new MacTimings(properties.reconnectInitialDelay(), properties.reconnectMaxDelay(),
                properties.livenessInterval(), MacJellyfin.APPROVAL_TIME);
    }
}
