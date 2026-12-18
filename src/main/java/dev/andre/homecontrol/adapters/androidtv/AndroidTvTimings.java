package dev.andre.homecontrol.adapters.androidtv;

import java.time.Duration;

/**
 * The waits of an {@link AndroidTvSession}: the idle time after which a connection is stale, the reconnect backoff,
 * how long ambiguous UNPAIRED verdicts must go on before the session believes them, and how long launched media counts
 * as playing ({@link InferredPlayback}). Production builds them from {@link AndroidTvProperties} and the defaults here;
 * tests pass milliseconds.
 */
record AndroidTvTimings(Duration staleTimeout, Duration reconnectInitialDelay, Duration reconnectMaxDelay,
                        Duration unpairedLatchAfter, Duration playbackAppGrace, Duration playbackExpiryMargin) {

    /** Longer than a Shield takes to boot after a power cut; see {@link AndroidTvSession}. */
    static final Duration UNPAIRED_LATCH_AFTER = Duration.ofMinutes(1);

    /** With the production latch and playback waits. */
    AndroidTvTimings(Duration staleTimeout, Duration reconnectInitialDelay, Duration reconnectMaxDelay) {
        this(staleTimeout, reconnectInitialDelay, reconnectMaxDelay, UNPAIRED_LATCH_AFTER, InferredPlayback.APP_GRACE,
                InferredPlayback.EXPIRY_MARGIN);
    }

    AndroidTvTimings withUnpairedLatchAfter(Duration wait) {
        return new AndroidTvTimings(staleTimeout, reconnectInitialDelay, reconnectMaxDelay, wait, playbackAppGrace,
                playbackExpiryMargin);
    }

    static AndroidTvTimings from(AndroidTvProperties properties) {
        return new AndroidTvTimings(properties.staleTimeout(), properties.reconnectInitialDelay(),
                properties.reconnectMaxDelay());
    }
}
