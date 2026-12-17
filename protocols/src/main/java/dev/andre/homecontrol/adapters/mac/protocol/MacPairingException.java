package dev.andre.homecontrol.adapters.mac.protocol;

/** Pairing, or a paired connection, was refused. Only pairing again (or waiting, for BUSY) can fix it. */
// A pairing refusal is a protocol refusal and is caught as one; four of the six parents are the JDK's, IOException up.
@SuppressWarnings("java:S110")
public class MacPairingException extends MacProtocolException {

    public enum Reason { DECLINED, TIMED_OUT, BUSY, UNPAIRED, CERTIFICATE_CHANGED }

    private final Reason reason;
    private final boolean byTheMac;

    /** A refusal the Mac sent. */
    public MacPairingException(Reason reason, String message) {
        this(reason, message, true);
    }

    /** {@code byTheMac} is false when Home Control concluded it itself, as when its own wait ran out. */
    public MacPairingException(Reason reason, String message, boolean byTheMac) {
        super(message);
        this.reason = reason;
        this.byTheMac = byTheMac;
    }

    public Reason reason() {
        return reason;
    }

    /** Whether the Mac sent this refusal, rather than Home Control concluding it. */
    public boolean byTheMac() {
        return byTheMac;
    }
}
