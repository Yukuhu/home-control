package dev.andre.homecontrol.core;

/**
 * The device was reached but refused the action or never answered. HTTP 502; the message is user-facing. The cause,
 * when there is one, is the failure underneath, for the log to name by its kind: its words may be a device's own and
 * quote a key, so nothing logs or shows them.
 */
public class ActionFailedException extends RuntimeException {
    public ActionFailedException(String message) {
        super(message);
    }

    public ActionFailedException(String message, Throwable cause) {
        super(message, cause);
    }
}
