package dev.andre.homecontrol.adapters.mac.protocol;

import dev.andre.homecontrol.adapters.net.DeviceRefusedException;

/** The Mac answered, and refused or broke the protocol. The message never holds a key or a link. */
public class MacProtocolException extends DeviceRefusedException {
    public MacProtocolException(String message) {
        super(message);
    }
}
