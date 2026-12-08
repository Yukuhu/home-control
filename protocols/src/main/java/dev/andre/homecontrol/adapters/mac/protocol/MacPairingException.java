package dev.andre.homecontrol.adapters.mac.protocol;

/** Pairing, or a paired connection, was refused. Only pairing again (or waiting, for BUSY) can fix it. */
// A pairing refusal is a protocol refusal and is caught as one; four of the six parents are the JDK's, IOException up.
@SuppressWarnings("java:S110")
public class MacPairingException extends MacProtocolException {

    public enum Reason { DECLINED, TIMED_OUT, BUSY, UNPAIRED, CERTIFICATE_CHANGED }

    private final Reason reason;

    public MacPairingException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
