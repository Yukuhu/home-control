package dev.andre.homecontrol.core;

import java.io.IOException;

/**
 * Pairing by typing a code the device shows (Android TV). The web layer uses it without knowing any protocol; there
 * is no bean when the module is switched off.
 */
public interface CodePairing {

    boolean inProgress();

    /**
     * Starts a pairing attempt; the device shows a code. A new attempt replaces an unfinished one. A registered
     * device that is paired again keeps the name it has, unless it was reset and a {@code name} is given.
     *
     * @param name          what someone typed as the device's name; null or blank when nobody did
     * @param announcedName what the device calls itself on the network, for a new one without a typed name; null or
     *                      blank when it was not discovered, and then its host stands in
     */
    void begin(String host, String name, String announcedName) throws IOException;

    CodePairingOutcome submit(String code);
}
