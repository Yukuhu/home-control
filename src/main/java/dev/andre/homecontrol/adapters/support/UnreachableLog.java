package dev.andre.homecontrol.adapters.support;

import dev.andre.homecontrol.adapters.net.DeviceText;
import dev.andre.homecontrol.core.Device;
import org.slf4j.Logger;

/**
 * Says why a session cannot reach its device: at INFO for the first failure after the device was connected, at DEBUG
 * for every retry after that and while it was never connected since the start. A device that went away leaves one
 * line that answers "why is it disconnected"; one that stays away, or is simply off, does not fill the log. The
 * cause's words pass through {@link DeviceText}, which drops URL queries, user info and keys.
 *
 * <p>Each session keeps one, writes through its own logger, so raising that adapter's level to DEBUG shows every
 * attempt, and calls it on its loop.
 */
public final class UnreachableLog {

    private final Logger log;
    private final String device;
    /** Connected since the last failure was said at INFO; nothing to say before the first connection. */
    private volatile boolean connectedSinceLastSaid;

    public UnreachableLog(Logger log, Device device) {
        this.log = log;
        this.device = DeviceText.quote(device.name()) + " (" + device.id() + ")";
    }

    /** The device is connected: the next failure is news again. */
    public void connected() {
        connectedSinceLastSaid = true;
    }

    /**
     * An attempt to reach the device, or to keep talking to it, failed with {@code cause}. Only the close of a session
     * interrupts its loop: a failure that came of it says nothing about the device, and nothing is retried.
     */
    public void failed(Exception cause) {
        if (Thread.currentThread().isInterrupted()) {
            return;
        }
        if (connectedSinceLastSaid) {
            connectedSinceLastSaid = false;
            if (log.isInfoEnabled()) {
                log.info("Cannot reach {} since it was connected: {}; retrying, and each further failure is logged"
                        + " at DEBUG", device, reason(cause));
            }
        } else if (log.isDebugEnabled()) {
            log.debug("Cannot reach {}: {}", device, reason(cause));
        }
    }

    /** The cause's kind and, unless it has none (the JDK's HTTP client reports a refused connection so), its words. */
    private static String reason(Exception cause) {
        String words = DeviceText.quote(cause.getMessage());
        return cause.getClass().getSimpleName() + (words.isEmpty() ? "" : ": " + words);
    }
}
