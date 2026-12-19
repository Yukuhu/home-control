package dev.andre.homecontrol.core;

import java.util.Map;

/**
 * An adapter proved that a registered device answers at {@code host} now: Android TV completed a TLS handshake there,
 * pinned to the certificate its pairing stored. {@code from} is the address the device was registered at when the
 * proof began, and {@code provedWith} the settings of its {@code adapterId} entry the proof was made with (Android
 * TV's certificate fingerprint). Enrollment moves the device to {@code host}, lays {@code settings} over that entry
 * and reconnects it, unless meanwhile the device was forgotten, registered elsewhere or paired again with other
 * settings, or {@code host} is where its registered host name points. Only an adapter that dials the device's own
 * address publishes it.
 */
public record DeviceMovedEvent(String deviceId, String adapterId, String from, String host,
                               Map<String, String> settings, Map<String, String> provedWith) {

    public DeviceMovedEvent {
        settings = settings == null ? Map.of() : Map.copyOf(settings);
        provedWith = provedWith == null ? Map.of() : Map.copyOf(provedWith);
    }
}
