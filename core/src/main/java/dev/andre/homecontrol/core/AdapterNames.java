package dev.andre.homecontrol.core;

import java.util.Map;

/**
 * What a device's connections are called, by the id of the adapter they run through. An adapter that is switched off
 * is named too, because a device keeps its connection.
 */
public final class AdapterNames {

    private static final Map<String, String> NAMES = Map.of(
            "androidtv", "Android TV",
            "bluetooth", "Bluetooth",
            "cast", "Google Cast",
            "mac", "Mac Media Center",
            "sonos", "Sonos",
            "tizen", "Samsung Tizen",
            "upnp", "DLNA/UPnP",
            "webos", "LG webOS");

    private AdapterNames() {
    }

    /** The name, or the id itself for an adapter that has none here. */
    public static String of(String adapterId) {
        return NAMES.getOrDefault(adapterId, adapterId);
    }
}
