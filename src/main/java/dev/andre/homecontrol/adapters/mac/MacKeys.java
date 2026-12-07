package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.core.KeyPress;
import dev.andre.homecontrol.core.RemoteKey;

/**
 * Remote keys and presses as protocol v1 names them. Every key is forwarded by its enum name: the Mac decides what a
 * key does, and ignores one it does not know.
 */
final class MacKeys {

    private MacKeys() {
    }

    static String wireName(RemoteKey key) {
        return key.name();
    }

    static String wirePress(KeyPress press) {
        return switch (press) {
            case SHORT -> "short";
            case START_LONG -> "startLong";
            case END_LONG -> "endLong";
        };
    }
}
