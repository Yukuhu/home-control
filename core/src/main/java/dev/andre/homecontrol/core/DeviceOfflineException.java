package dev.andre.homecontrol.core;

/**
 * The device could not be reached to carry the action out. HTTP 409; the message is user-facing. The cause, when there
 * is one, is the failure underneath, for the log to name by its kind: its words may be a device's own and quote a key,
 * so nothing logs or shows them.
 */
public class DeviceOfflineException extends RuntimeException {
    public DeviceOfflineException(String message) {
        super(message);
    }

    public DeviceOfflineException(String message, Throwable cause) {
        super(message, cause);
    }
}
