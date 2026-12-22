package dev.andre.homecontrol.adapters.androidtv;

import java.time.Duration;

/**
 * The waits of an {@link AndroidTvSession}: the idle time after which a connection is stale, the reconnect backoff,
 * how long ambiguous UNPAIRED verdicts must go on before the session believes them, how rarely it then tries the device
 * again, and how long launched media counts as playing ({@link InferredPlayback}). Production builds them from
 * {@link AndroidTvProperties} and the defaults here; tests pass milliseconds.
 */
record AndroidTvTimings(Duration staleTimeout, Duration reconnectInitialDelay, Duration reconnectMaxDelay,
                        Duration unpairedLatchAfter, Duration unpairedProbeInitialDelay, Duration unpairedProbeMaxDelay,
                        Duration playbackAppGrace, Duration playbackExpiryMargin) {

    /** Longer than a Shield takes to boot after a power cut; see {@link AndroidTvSession}. */
    static final Duration UNPAIRED_LATCH_AFTER = Duration.ofMinutes(1);
    /**
     * A TV that turned the key away for a minute usually takes it again soon. One that was reset never does, and is
     * asked once an hour in the end: a refused connection costs it nothing, and it shows nothing on its screen.
     */
    private static final Duration UNPAIRED_PROBE_INITIAL_DELAY = Duration.ofMinutes(2);
    private static final Duration UNPAIRED_PROBE_MAX_DELAY = Duration.ofHours(1);

    /** With the production latch, probe and playback waits. */
    AndroidTvTimings(Duration staleTimeout, Duration reconnectInitialDelay, Duration reconnectMaxDelay) {
        this(staleTimeout, reconnectInitialDelay, reconnectMaxDelay, UNPAIRED_LATCH_AFTER,
                UNPAIRED_PROBE_INITIAL_DELAY, UNPAIRED_PROBE_MAX_DELAY, InferredPlayback.APP_GRACE,
                InferredPlayback.EXPIRY_MARGIN);
    }

    AndroidTvTimings withUnpairedLatchAfter(Duration wait) {
        return new AndroidTvTimings(staleTimeout, reconnectInitialDelay, reconnectMaxDelay, wait,
                unpairedProbeInitialDelay, unpairedProbeMaxDelay, playbackAppGrace, playbackExpiryMargin);
    }

    AndroidTvTimings withUnpairedProbes(Duration initialDelay, Duration maxDelay) {
        return new AndroidTvTimings(staleTimeout, reconnectInitialDelay, reconnectMaxDelay, unpairedLatchAfter,
                initialDelay, maxDelay, playbackAppGrace, playbackExpiryMargin);
    }

    static AndroidTvTimings from(AndroidTvProperties properties) {
        return new AndroidTvTimings(properties.staleTimeout(), properties.reconnectInitialDelay(),
                properties.reconnectMaxDelay());
    }
}
